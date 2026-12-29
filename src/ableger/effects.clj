(ns ableger.effects
  "Programs in machines whose effects are answered outside.

   A program asks and waits. `start` and `resume` run it to its next question:
   {:op :args :k}, where `:k` is everything the program will still do. A continuation can be
   resumed any number of times, each time in a machine of its own.

   A continuation is a sandbox that waits, a frozen machine, or both. A sandbox that waits
   is the fast form: resuming it costs a message. Resuming a continuation freezes it first,
   because somebody may resume it again. `{:once? true}` says that nobody will: the sandbox
   runs on and nothing is frozen.

   Continuations nobody can reach any more give back their sandbox and their files. At most
   `:max-live` sandboxes run; beyond that, waiting ones are frozen and ended, and continue
   from there."
  (:require [clojure.data.json :as json]
            [ableger.gvisor :as gvisor])
  (:import [java.io ByteArrayOutputStream InputStream OutputStream]
           [java.lang.ref Cleaner Reference]
           [java.util LinkedHashMap]
           [java.util.concurrent Executors ExecutorService ScheduledExecutorService Semaphore ThreadFactory TimeUnit]))

(deftype Continuation [host state])

(def ^:private ^Cleaner cleaner (Cleaner/create))

(defn- daemon ^ThreadFactory [name]
  (reify ThreadFactory (newThread [_ r] (doto (Thread. ^Runnable r ^String name) (.setDaemon true)))))

(defn open-host
  "Runs programs on the gVisor runtime `rt`. `:max-live` sandboxes at most (64), `:parallel`
   of them started or frozen at once (the number of processors)."
  ([rt] (open-host rt nil))
  ([rt {:keys [max-live parallel] :or {max-live 64 parallel (.availableProcessors (Runtime/getRuntime))}}]
   {:rt rt :max-live max-live
    :slots (Semaphore. max-live true) :starts (Semaphore. parallel true)
    :short (Object.)
    :waiting (LinkedHashMap.)                ; states with a sandbox that waits, longest waiting first
    :counts (atom {:messages 0 :freezes 0 :copies 0 :evictions 0})
    :threads (Executors/newCachedThreadPool (daemon "machine"))
    :clock (Executors/newSingleThreadScheduledExecutor (daemon "machine-clock"))}))

(defn counts "What this host has done so far." [host] @(:counts host))

(defn- count! [host k] (swap! (:counts host) update k inc))

(defn close-host! [{:keys [^ExecutorService threads ^ExecutorService clock]}]
  (.shutdownNow threads) (.shutdownNow clock) nil)

(defn- few-at-once [{:keys [^Semaphore starts]} f]
  (.acquire starts) (try (f) (finally (.release starts))))

;; A state is an atom {:live sandbox, :machine frozen}. Its monitor orders freezing, taking and ending.

(defn- waits! [{:keys [^LinkedHashMap waiting]} state] (locking waiting (.put waiting state true)))
(defn- waits-no-more! [{:keys [^LinkedHashMap waiting]} state] (locking waiting (.remove waiting state)))

(defn- end! [{:keys [rt ^Semaphore slots]} live]
  (try (gvisor/end! rt live) (finally (.release slots))))

(defn- lost [] (ex-info "The program was ended while it waited" {:type ::lost}))

(defn- frozen!
  "The machine of `state`, frozen now if it was not. Nil when it has none and no sandbox."
  [{:keys [rt] :as host} state]
  (or (:machine @state)
      (when-let [live (:live @state)]
        (when (gvisor/killed? rt (:id live))
          (throw (lost)))
        (let [machine (try (few-at-once host #(gvisor/freeze-live! rt live))
                           (catch clojure.lang.ExceptionInfo e
                             (throw (if (or (not= ::gvisor/runtime (:type (ex-data e))) (gvisor/running? rt (:id live))) e (lost)))))]
          (count! host :freezes)
          (swap! state assoc :machine machine)
          machine))))

(defn- drop! [{:keys [rt] :as host} state]
  (locking state
    (waits-no-more! host state)
    (let [[{:keys [live machine]}] (reset-vals! state nil)]
      (when live (end! host live))
      (when machine (gvisor/discard! rt machine)))))

(defn- evict!
  "Freeze and end the sandbox that has waited longest. Whether there was one."
  [{:keys [^LinkedHashMap waiting] :as host}]
  (when-let [state (locking waiting
                     (when-let [state (first (.keySet waiting))] (.remove waiting state) state))]
    (locking state
      (when-let [live (:live @state)]
        ;; one that has no room on the disk is lost: somebody else needs the sandbox
        (try (frozen! host state) (catch clojure.lang.ExceptionInfo e
                                    (if (#{::lost ::gvisor/no-disk} (:type (ex-data e))) (swap! state assoc :lost? true) (throw e))))
        (swap! state dissoc :live)
        (end! host live)
        (count! host :evictions)))
    true))

(defn- slot!
  "Wait for the right to run one more sandbox."
  [{:keys [^Semaphore slots short] :as host}]
  (when-not (.tryAcquire slots)
    (locking short                      ; one at a time makes room, the others get what it frees
      (when-not (.tryAcquire slots)
        ;; sandboxes are not memory the collector sees, so tell it that they are short
        (System/gc)
        (when-not (.tryAcquire slots 50 TimeUnit/MILLISECONDS)
          (loop []
            (let [evicted? (evict! host)]
              (when-not (.tryAcquire slots (if evicted? 0 100) TimeUnit/MILLISECONDS)
                (recur)))))))))

(defn- read-line! [^InputStream in limit]
  (let [out (ByteArrayOutputStream.) buffer (byte-array 8192)]
    ;; the program sends one line and waits, so a read never holds more than that line
    (loop []
      (let [n (.read in buffer)]
        (cond
          (neg? n) nil
          (< limit (+ (.size out) n)) (throw (ex-info "The program sent too much" {:type ::too-much :limit limit}))
          :else (do (.write out buffer 0 n)
                    (if (= 10 (aget buffer (dec n))) (.toString out "UTF-8") (recur))))))))

(defn- continuation [{:keys [^ExecutorService threads] :as host} state]
  (let [k (Continuation. host state)]
    (.register cleaner k (fn [] (try (.execute threads #(drop! host state))
                                     (catch java.util.concurrent.RejectedExecutionException _))))
    k))

(defn from-machine
  "The continuation that `machine` was frozen from, see `machine`, for example in an earlier process.
   It owns the machine from now on."
  [host machine]
  (continuation host (atom {:machine machine})))

(defn- question!
  "Send `answer`, unless the program was just started, and wait for its next question."
  [{:keys [^ScheduledExecutorService clock rt] :as host} live answer {:keys [ms limit] :or {ms 60000 limit 1000000}}]
  (let [late? (atom false) given? (atom false)
        end-it! #(when (compare-and-set! given? false true) (end! host live))
        full #(ex-info "The program was ended: its account may not hold more memory" {:type ::gvisor/memory})
        alarm (.schedule clock ^Runnable #(do (reset! late? true) (end-it!)) (long ms) TimeUnit/MILLISECONDS)]
    (try
      (when answer
        (try (doto ^OutputStream (:in live) (.write (.getBytes (str (json/write-str answer) "\n") "UTF-8")) .flush)
             ;; it may have ended while it waited
             (catch java.io.IOException _
               (throw (if (gvisor/killed? rt (:id live)) (full) (ex-info "The program had ended before it got the answer" {:type ::gone}))))))
      (count! host :messages)
      (let [line (read-line! (:out live) limit)
            [op & args] (when line (json/read-str line))]
        (.cancel alarm false)
        (cond
          (nil? op) (throw (if (gvisor/killed? rt (:id live))
                             (full)
                             (ex-info "The program ended without an answer" {:type ::ended})))
          (= "error" op) (throw (ex-info (str "The program failed: " (first args)) {:type ::program :trace (first args)}))
          (= "return" op) (do (end-it!) {:op op :args (vec args)})
          (not (compare-and-set! given? false true)) (throw (ex-info "late" {}))
          :else
          (let [state (atom {:live live})]
            (waits! host state)
            {:op op :args (vec args) :k (continuation host state)})))
      (catch Throwable e
        (.cancel alarm false)
        (end-it!)
        (throw (if @late? (ex-info "The program took too long" {:type ::timeout :ms ms}) e))))))

(defn- with-slot [{:keys [^Semaphore slots] :as host} f]
  (slot! host)
  (try (few-at-once host f)
       (catch Throwable e (.release slots) (throw e))))

(defn start
  "Start the program `:command`, see `ableger.gvisor/boot!`: its first question."
  [{:keys [rt] :as host} opts]
  (question! host (with-slot host #(gvisor/start-live! rt opts)) nil opts))

(defn- take!
  "A sandbox that stands at the continuation."
  [{:keys [rt] :as host} state once?]
  (let [[live machine]
        (locking state
          (let [machine (if once? (:machine @state) (frozen! host state)) live (:live @state)]
            (when-not (or live machine)
              (throw (if (:lost? @state) (lost) (ex-info "This continuation was resumed with :once?, or discarded" {:type ::used}))))
            (when live (waits-no-more! host state) (swap! state dissoc :live))
            [live machine]))]
    (if live
      live
      (do (count! host :copies)
          (with-slot host #(gvisor/continue-live! rt machine))))))

(defn resume
  "Answer the question that `k` waits with: the next one, or {:op \"return\" :args [value]}.
   `:once?` promises that `k` is not resumed again. `:seed`, an integer or a string, is what the random
   numbers of the program depend on from here; copies need different ones. `:ms` and `:limit` bound the time and the size of the next question."
  ([k value] (resume k value nil))
  ([^Continuation k value {:keys [once? seed] :as opts}]
   (let [host (.-host k) state (.-state k)
         ask! #(question! host % (cond-> {:value value} seed (assoc :seed seed)) opts)]
     (try
       (try (ask! (take! host state once?))
            (catch clojure.lang.ExceptionInfo e
              ;; its sandbox died while it waited. Nothing happened yet, so a copy can take the answer
              (if (= ::gone (:type (ex-data e)))
                (if-let [machine (:machine @state)]
                  (ask! (with-slot host #(gvisor/continue-live! (:rt host) machine)))
                  (throw (lost)))
                (throw e))))
       ;; until here its machine must not be collected
       (finally (Reference/reachabilityFence k))))))

(defn run-async
  "`(f)` on a thread of the host of `k`. Calls `(complete! result)` or `(complete! error true)`."
  [^Continuation k f complete!]
  (.execute ^ExecutorService (:threads (.-host k))
            (fn [] (let [[r failed?] (try [(f) false] (catch Throwable e [e true]))]
                     (if failed? (complete! r true) (complete! r)))))
  nil)

(defn resume-async
  "`resume` on a thread of the host, see `run-async`."
  [k value opts complete!]
  (run-async k #(resume k value opts) complete!))

(defn machine
  "The frozen machine of `k`, which lives as long as `k` can be reached."
  [^Continuation k]
  (let [state (.-state k)]
    (or (try (locking state (frozen! (.-host k) state)) (finally (Reference/reachabilityFence k)))
        (throw (ex-info "This continuation was resumed with :once?, or discarded" {:type ::used})))))

(defn freeze-soon!
  "Freeze `k` in the background, so that the next `resume` need not wait for it. For a `k` that is
   kept while nobody waits, such as between two commands. What fails here fails again for whoever
   resumes `k`."
  [^Continuation k]
  (let [host (.-host k) state (.-state k)]
    ;; not `k` itself, which may be collected before
    (try (.execute ^ExecutorService (:threads host) #(try (locking state (frozen! host state)) (catch Exception _)))
         (catch java.util.concurrent.RejectedExecutionException _))
    nil))

(defn discard!
  "Give back what `k` holds now, not when it is collected."
  [^Continuation k]
  (drop! (.-host k) (.-state k)))
