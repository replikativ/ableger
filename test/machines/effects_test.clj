(ns machines.effects-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [machines.effects :as e]
            [machines.gvisor :as m])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:dynamic *rt* nil)
(use-fixtures :once
  (fn [f]
    (let [rt (m/open-runtime {:runsc (System/getenv "RUNSC") :flags ["--ignore-cgroups"]
                              :incremental? (some? (System/getenv "INCREMENTAL"))
                              :store (str (Files/createTempDirectory "machines" (into-array FileAttribute [])))})]
      (try (binding [*rt* rt] (f)) (finally (m/close-runtime! rt))))))

(def program {:rootfs "/" :command ["python3" "/test/asks.py"]
              :mounts {(str (System/getProperty "user.dir") "/resources/machines/guest") "/guest" (str (System/getProperty "user.dir") "/test/machines") "/test"}
              :env {"PYTHONDONTWRITEBYTECODE" 1}})

(defn- kind [f] (try (f) :nothing (catch clojure.lang.ExceptionInfo x (:type (ex-data x)))))

(deftest a-continuation-is-a-value
  (let [host (e/open-host *rt*) a (e/start host program)
        b (e/resume (:k a) 1) c (e/resume (:k a) 10)]
    (is (= ["ask" [0]] ((juxt :op :args) a)))
    (is (= [[1] [10]] [(:args b) (:args c)]))
    (is (= [[3] [12] [4]] [(:args (e/resume (:k b) 2)) (:args (e/resume (:k c) 2)) (:args (e/resume (:k b) 3))]))
    (is (= ["return" [{"total" 1 "seen" []}]] ((juxt :op :args) (e/resume (:k b) "stop"))))
    (testing "its frozen machine is a machine like any other"
      (is (zero? (:exit (m/step *rt* (e/machine (:k c)) {:seed :same :command ["true"]})))))
    (e/close-host! host)))

(deftest once-freezes-nothing
  (let [host (e/open-host *rt*)
        end (reduce (fn [q _] (e/resume (:k q) 1 {:once? true})) (e/start host program) (range 200))]
    (is (= [200] (:args end)))
    (is (= {:messages 201 :freezes 0 :copies 0 :evictions 0} (e/counts host)))
    (let [used (:k end)]
      (e/resume used 1 {:once? true})
      (is (= ::e/used (kind #(e/resume used 1)))))
    (e/close-host! host)))

(deftest freezing-ahead
  (let [host (e/open-host *rt*) a (e/start host program)]
    (e/freeze-soon! (:k a))
    (is (loop [n 200] (cond (= 1 (:freezes (e/counts host))) true (zero? n) false :else (do (Thread/sleep 50) (recur (dec n))))))
    (is (= [[1] [10]] [(:args (e/resume (:k a) 1)) (:args (e/resume (:k a) 10))]))
    (is (= 1 (:freezes (e/counts host))) "it was frozen once")
    (testing "one that is gone is nobody's problem"
      (e/discard! (:k a))
      (is (nil? (e/freeze-soon! (:k a)))))
    (e/close-host! host)))

(deftest copies-draw-their-own-numbers
  (let [host (e/open-host *rt*) a (e/start host program)
        draw #(get-in (e/resume (:k (e/resume (:k a) "random" {:seed %})) "stop") [:args 0 "seen"])]
    (is (= (draw 1) (draw 1)))
    (is (not= (draw 1) (draw 2)))
    (e/close-host! host)))

(deftest failures
  (let [host (e/open-host *rt*) a (e/start host program)]
    (is (= ::e/program (kind #(e/resume (:k a) "fail"))))
    (is (= ::e/timeout (kind #(e/resume (:k a) "sleep" {:ms 1000}))))
    (is (= ::e/too-much (kind #(e/resume (:k a) "grow"))))
    (is (= ::e/ended (kind #(e/start host (assoc program :command ["true"])))))
    (testing "and the continuation still stands"
      (is (= [5] (:args (e/resume (:k a) 5)))))
    (e/discard! (:k a))
    (is (= ::e/used (kind #(e/resume (:k a) 5))))
    (e/close-host! host)))

(deftest few-sandboxes-carry-many-continuations
  (let [host (e/open-host *rt* {:max-live 3}) a (e/start host program)
        all (doall (pmap #(e/resume (:k a) %) (range 12)))]
    (is (= (range 12) (map (comp first :args) all)))
    (is (= (range 100 112) (map (comp first :args) (pmap #(e/resume (:k %) 100) all))))
    (is (pos? (:evictions (e/counts host))))
    (e/close-host! host)))

(deftest nobody-can-reach-it
  (let [host (e/open-host *rt*) before (count (m/machines *rt*))]
    (dotimes [i 5] (let [q (e/start host program)] (e/resume (:k q) i)))
    (is (loop [n 100]
          (System/gc)
          (cond (and (>= before (count (m/machines *rt*))) (= 64 (.availablePermits ^java.util.concurrent.Semaphore (:slots host)))) true
                (zero? n) false
                :else (do (Thread/sleep 50) (recur (dec n))))))
    (e/close-host! host)))
