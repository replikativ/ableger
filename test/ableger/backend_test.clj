(ns ableger.backend-test
  (:require [ableger.backend :as b]
            [ableger.effects :as e]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]))

(defn- kind [f]
  (try (f) :ok (catch clojure.lang.ExceptionInfo x (:type (ex-data x)))))

;; One question per stream read. No runsc process and no global redefinitions.
(defn- fixture [name]
  (let [events (atom []) failure (atom nil)
        record! (fn [op x] (swap! events conj [op x]))
        live (fn [id start?]
               (let [lines (atom (cond-> (list "[\"return\",1]\n") start? (conj (str "[\"ask\",\"" name "\"]\n"))))]
                 {:id id :in (ByteArrayOutputStream.)
                  :out (proxy [ByteArrayInputStream] [(byte-array 0)]
                         (read [buf]
                           (if-let [s (first (first (swap-vals! lines next)))]
                             (let [bytes (.getBytes s "UTF-8")]
                               (System/arraycopy bytes 0 buf 0 (alength bytes))
                               (alength bytes))
                             -1)))}))
        backend (reify b/Backend
                  (start! [_ opts] (record! :start opts) (live opts true))
                  (restore! [_ image]
                    (record! :restore image)
                    (live image false))
                  (freeze! [_ v]
                    (record! :freeze (:id v))
                    (when-let [x @failure] (throw x))
                    (:id v))
                  (discard! [_ image] (record! :discard image))
                  (end! [_ v] (record! :end (:id v)))
                  (resource-error [_ _] nil))]
    {:host (e/open-host backend {:max-live 1}) :events events :failure failure}))

(deftest independent-hosts
  (let [{a :host events :events} (fixture "A")
        {b :host} (fixture "B")
        k (:k (e/start a :first))
        other (e/start b :first)
        second-q (e/start a :second)]
    (try
      (is (= ["B"] (:args other)))
      (is (= ["A"] (:args second-q)))
      (is (= 1 (:evictions (e/counts a))))
      (is (= [1] (:args (e/resume k 1))))
      (is (= [1] (:args (e/resume k 2))))
      (is (= 2 (:copies (e/counts a))))
      (is (= :second (e/machine (:k second-q))))
      (e/close-host! a)
      (is (= ::e/closed (kind #(e/start a :late))))
      (is (= ::e/closed (kind #(e/resume k 3))))
      (e/discard! k)
      (is (= [1] (:args (e/resume (:k other) 1 {:once? true}))))
      (finally (e/close-host! a) (e/close-host! b)))
    (is (= {:start 2 :freeze 2 :restore 2 :discard 2 :end 4}
           (frequencies (map first @events))))))

(deftest close-releases-every-form-of-continuation
  (let [{:keys [host events]} (fixture "A")
        k (e/from-machine host :import)
        q (:k (e/start host :local))]
    (is (= :local (e/machine q)))
    (e/close-host! host)
    (is (= ::e/closed (kind #(e/machine k))))
    (is (= ::e/closed (kind #(e/machine q))))
    (is (= {[:start :local] 1 [:freeze :local] 1 [:end :local] 1
            [:discard :local] 1 [:discard :import] 1}
           (frequencies @events)))))

(deftest eviction-failures
  (doseq [reason [:lost :no-disk :other]]
    (testing (str reason)
      (let [{:keys [host failure]} (fixture "A")
            k (:k (e/start host :first))]
        (try
          (reset! failure (ex-info "freeze failed" {::b/reason reason :type ::failed}))
          (when (= reason :other)
            (is (= ::failed (kind #(e/start host :second))))
            (reset! failure nil))
          (is (= ["A"] (:args (e/start host :second))))
          (is (= (if (= reason :other) :ok ::e/lost) (kind #(e/resume k 1))))
          (finally (e/close-host! host)))))))

(deftest closing-during-a-start
  (let [entered (promise) proceed (promise) ended (promise)
        backend (reify b/Backend
                  (start! [_ _]
                    (deliver entered true)
                    @proceed
                    {:out (ByteArrayInputStream. (.getBytes "[\"ask\"]\n" "UTF-8"))})
                  (end! [_ _] (deliver ended true)))
        host (e/open-host backend)
        starting (future (e/start host {}))]
    (try
      (is (= true (deref entered 5000 :timeout)))
      (let [closing (future (e/close-host! host))]
        (deliver proceed true)
        (is (= "ask" (:op (deref starting 5000 :timeout))))
        (is (nil? (deref closing 5000 :timeout)))
        (is (realized? ended)))
      (finally (deliver proceed true) (e/close-host! host)))))

(deftest close-drains-a-timeout
  ;; A backend can unblock the reader before finishing its timeout cleanup.
  (let [unblocked (promise) finish (promise) stopped (promise)
        backend (reify b/Backend
                  (start! [_ _]
                    {:out (proxy [ByteArrayInputStream] [(byte-array 0)]
                            (read [_] @unblocked -1))})
                  (resource-error [_ _] nil)
                  (end! [_ _]
                    (deliver unblocked true)
                    @finish
                    (deliver stopped true)))
        host (e/open-host backend)
        op (future (kind #(e/start host {:ms 10})))]
    (try
      (is (= ::e/timeout (deref op 5000 :timeout)))
      (let [close (future (e/close-host! host) (realized? stopped))]
        (is (= :pending (deref close 100 :pending)))
        (deliver finish true)
        (is (= true (deref close 5000 :timeout))))
      (finally (deliver finish true) (e/close-host! host)))))

(deftest close-attempts-all-releases
  (let [released (atom #{})
        backend (reify b/Backend
                  (discard! [_ image]
                    (swap! released conj image)
                    (when (= image :broken) (throw (ex-info "failed" {:type ::failed})))))
        host (e/open-host backend)
        ks (mapv #(e/from-machine host %) [:first :broken :last])]
    (is (= ::failed (kind #(e/close-host! host))))
    (is (= #{:first :broken :last} @released))
    (is (every? #(= ::e/closed (kind (fn [] (e/machine %)))) ks))))

(deftest invalid-timeout-never-takes-a-slot
  (let [{:keys [host events]} (fixture "A")]
    (try
      (is (thrown? IllegalArgumentException (e/start host {:ms nil})))
      (is (empty? @events))
      (let [k (:k (e/start host :first))]
        (is (thrown? IllegalArgumentException (e/resume k 1 {:once? true :ms nil})))
        (is (= ["return" [1]] ((juxt :op :args) (e/resume k 1 {:once? true})))))
      (finally (e/close-host! host)))))

(deftest scheduling-failure-releases-machine
  (let [{:keys [host events]} (fixture "A")]
    (try
      (.shutdown (:clock host))
      (is (thrown? java.util.concurrent.RejectedExecutionException (e/start host :first)))
      (is (= [[:start :first] [:end :first]] @events))
      (is (= 1 (.availablePermits (:slots host))))
      (finally (e/close-host! host)))))

(deftest a-buffered-return-after-timeout-is-late
  (let [ended (promise)
        backend (reify b/Backend
                  (start! [_ _]
                    {:out (proxy [ByteArrayInputStream] [(byte-array 0)]
                            (read [buf]
                              (deref ended 5000 nil)
                              (let [line (.getBytes "[\"return\",1]\n" "UTF-8")]
                                (System/arraycopy line 0 buf 0 (alength line))
                                (alength line))))})
                  (end! [_ _] (deliver ended true)))
        host (e/open-host backend)]
    (try (is (= ::e/timeout (kind #(e/start host {:ms 10}))))
         (finally (e/close-host! host)))))

(deftest discard-waits-for-concurrent-restores
  (let [started (java.util.concurrent.CountDownLatch. 2)
        finish (promise) discarded (promise)
        backend (reify b/Backend
                  (restore! [_ _]
                    (.countDown started)
                    @finish
                    {:in (ByteArrayOutputStream.)
                     :out (ByteArrayInputStream. (.getBytes "[\"return\",1]\n" "UTF-8"))})
                  (discard! [_ _] (deliver discarded true))
                  (end! [_ _]))
        host (e/open-host backend {:parallel 2})
        k (e/from-machine host :shared)
        copies (mapv #(future (e/resume k %)) [1 2])]
    (try
      (is (.await started 5 java.util.concurrent.TimeUnit/SECONDS))
      (let [dropper (future (e/discard! k))]
        (is (= :pending (deref discarded 100 :pending)))
        (deliver finish true)
        (doseq [f copies] (is (= [1] (:args (deref f 5000 nil)))))
        (is (nil? (deref dropper 5000 :timeout)))
        (is (realized? discarded)))
      (finally (deliver finish true) (e/close-host! host)))))
