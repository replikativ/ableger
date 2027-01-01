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
            [ableger.backend :as backend])
  (:import [java.io ByteArrayOutputStream InputStream OutputStream]
           [java.lang.ref Cleaner Reference]
           [java.util LinkedHashMap]
           [java.util.concurrent.locks ReentrantReadWriteLock]
           [java.util.concurrent ConcurrentHashMap Executors ExecutorService ScheduledExecutorService Semaphore ThreadFactory TimeUnit]))

(deftype Continuation [host state ^ReentrantReadWriteLock readers])

(def ^:private ^Cleaner cleaner (Cleaner/create))

(defn- daemon ^ThreadFactory [name]
  (reify ThreadFactory (newThread [_ r] (doto (Thread. ^Runnable r ^String name) (.setDaemon true)))))

(defn open-host
  "Runs programs on a gVisor runtime or an ableger.backend/Backend. `:max-live` sandboxes at most (64), `:parallel`
   of them started or frozen at once (the number of processors)."
  ([rt] (open-host rt nil))
  ([rt {:keys [max-live parallel] :or {max-live 64 parallel (.availableProcessors (Runtime/getRuntime))}}]
   (when-not (and (pos-int? max-live) (pos-int? parallel))
     (throw (IllegalArgumentException. "Host limits must be positive integers")))
   {:rt rt :backend (if (satisfies? backend/Backend rt) rt (backend/->GVisor rt))
    :states (ConcurrentHashMap/newKeySet)
    :gate (ReentrantReadWriteLock. true)
    :max-live max-live
    :slots (Semaphore. max-live true) :starts (Semaphore. parallel true)
    :short (Object.)
    :waiting (LinkedHashMap.)                ; states with a sandbox that waits, longest waiting first
    :counts (atom {:messages 0 :freezes 0 :copies 0 :evictions 0})
    :threads (Executors/newCachedThreadPool (daemon "machine"))
    :clock (Executors/newSingleThreadScheduledExecutor (daemon "machine-clock"))}))

(defn counts "What this host has done so far." [host] @(:counts host))

(defn- count! [host k] (swap! (:counts host) update k inc))

;; Readers include starts and resumes between taking a machine and registering
;; its next continuation. Close must leave the timer running until they finish.
(defn- while-open [{:keys [^ReentrantReadWriteLock gate ^ExecutorService threads]} f]
  (let [lock (.readLock gate)]
    (.lock lock)
    (try (when (.isShutdown threads) (throw (ex-info "Host is closed" {:type ::closed})))
         (f)
         (finally (.unlock lock)))))

(defn- few-at-once [{:keys [^Semaphore starts]} f]
  (.acquire starts) (try (f) (finally (.release starts))))

;; A state is an atom {:live sandbox, :machine frozen}. Its monitor orders freezing, taking and ending.

(defn- waits! [{:keys [^LinkedHashMap waiting]} state] (locking waiting (.put waiting state true)))
(defn- waits-no-more! [{:keys [^LinkedHashMap waiting]} state] (locking waiting (.remove waiting state)))

(defn- end! [{:keys [backend ^Semaphore slots]} live]
  (try (backend/end! backend live) (finally (.release slots))))

(defn- lost [] (ex-info "The program was ended while it waited" {:type ::lost}))

(defn- frozen!
  "The machine of `state`, frozen now if it was not. Nil when it has none and no sandbox."
  [{:keys [backend] :as host} state]
  (or (:machine @state)
      (when-let [live (:live @state)]
        (when (backend/resource-error backend live)
          (throw (lost)))
        (let [machine (try (few-at-once host #(backend/freeze! backend live))
                           (catch clojure.lang.ExceptionInfo e
                             (throw (if (= :lost (::backend/reason (ex-data e))) (lost) e))))]
          (count! host :freezes)
          (swap! state assoc :machine machine)
          machine))))

(defn- drop! [{:keys [backend] :as host} state]
  (locking state
    (waits-no-more! host state)
    (let [[{:keys [live machine]}] (reset-vals! state nil)]
      (try (when live (end! host live))
           (finally
             (try (when machine (backend/discard! backend machine))
                  (finally (.remove ^java.util.Set (:states host) state))))))))

(defn close-host!
  "Wait for machine operations to finish and release all continuations, including
   frozen ones. Stop submitting jobs before closing. The runtime stays open."
  [{:keys [^ReentrantReadWriteLock gate ^ExecutorService threads ^ExecutorService clock states] :as host}]
  (let [lock (.writeLock gate)]
    (.lock lock)
    (try
      (.shutdown threads)
      (.shutdown clock)
      ;; A cleaner may already be dropping a state. Its monitor orders us
      ;; after that cleanup. Timers may still be inside end! after I/O woke up.
      (let [errors (mapv (fn [state] (try (drop! host state) nil (catch Exception e e))) (vec states))]
        (.awaitTermination clock Long/MAX_VALUE TimeUnit/NANOSECONDS)
        (when-let [error (some identity errors)] (throw error)))
      (finally (.unlock lock)))))

(defn- evict!
  "Freeze and end the sandbox that has waited longest. Whether there was one."
  [{:keys [^LinkedHashMap waiting] :as host}]
  (when-let [state (locking waiting
                     (when-let [state (first (.keySet waiting))] (.remove waiting state) state))]
    (locking state
      (when-let [live (:live @state)]
        ;; one that has no room on the disk is lost: somebody else needs the sandbox
        (try (frozen! host state)
             (catch Exception e
               (if (or (= ::lost (:type (ex-data e))) (= :no-disk (::backend/reason (ex-data e))))
                 (swap! state assoc :lost? true)
                 (do (waits! host state) (throw e)))))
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
  (let [k (Continuation. host state (ReentrantReadWriteLock.))]
    (.add ^java.util.Set (:states host) state)
    (.register cleaner k (fn [] (try (.execute threads #(drop! host state))
                                     (catch java.util.concurrent.RejectedExecutionException _))))
    k))

(defn from-machine
  "The continuation that `machine` was frozen from, see `machine`, for example in an earlier process.
   It owns the machine from now on."
  [host machine]
  (while-open host #(continuation host (atom {:machine machine}))))

(defn- check-timeout! [{:keys [ms] :or {ms 60000}}]
  (when-not (and (integer? ms) (<= 0 ms Long/MAX_VALUE))
    (throw (IllegalArgumentException. ":ms must be a nonnegative integer in milliseconds"))))

(defn- question!
  "Send `answer`, unless the program was just started, and wait for its next question."
  [{:keys [^ScheduledExecutorService clock backend] :as host} live answer {:keys [ms limit] :or {ms 60000 limit 1000000}}]
  ;; Exactly one of the deadline, the reader or a new continuation takes
  ;; ownership. A buffered reply arriving after the deadline cannot win.
  (let [owner (atom nil)
        finish! (fn [reason] (when (compare-and-set! owner nil reason) (end! host live) true))
        alarm (try (.schedule clock ^Runnable #(finish! :timeout) (long ms) TimeUnit/MILLISECONDS)
                   (catch Throwable e (finish! :ended) (throw e)))]
    (try
      (when answer
        (try (doto ^OutputStream (:in live) (.write (.getBytes (str (json/write-str answer) "\n") "UTF-8")) .flush)
             ;; it may have ended while it waited
             (catch java.io.IOException _
               (throw (or (backend/resource-error backend live) (ex-info "The program had ended before it got the answer" {:type ::gone}))))))
      (count! host :messages)
      (let [line (read-line! (:out live) limit)
            [op & args] (when line (json/read-str line))]
        (.cancel alarm false)
        (cond
          (nil? op) (throw (or (backend/resource-error backend live)
                               (ex-info "The program ended without an answer" {:type ::ended})))
          (= "error" op) (throw (ex-info (str "The program failed: " (first args)) {:type ::program :trace (first args)}))
          (= "return" op) (if (finish! :ended) {:op op :args (vec args)} (throw (ex-info "late" {})))
          (not (compare-and-set! owner nil :continued)) (throw (ex-info "late" {}))
          :else
          (let [state (atom {:live live})]
            (waits! host state)
            {:op op :args (vec args) :k (continuation host state)})))
      (catch Throwable e
        (.cancel alarm false)
        (finish! :ended)
        (throw (if (= :timeout @owner) (ex-info "The program took too long" {:type ::timeout :ms ms}) e))))))

(defn- with-slot [{:keys [^Semaphore slots] :as host} f]
  (slot! host)
  (try (few-at-once host f)
       (catch Throwable e (.release slots) (throw e))))

(defn start
  "Start a program with the backend's options and return its first question."
  [{:keys [backend] :as host} opts]
  (check-timeout! opts)
  (while-open host (fn [] (question! host (with-slot host #(backend/start! backend opts)) nil opts))))

(defn- take!
  "A sandbox that stands at the continuation."
  [{:keys [backend] :as host} state once?]
  (let [[live machine]
        (locking state
          (let [machine (if once? (:machine @state) (frozen! host state)) live (:live @state)]
            (when-not (or live machine)
              (throw (if (:lost? @state) (lost) (ex-info "This continuation was resumed with :once?, or discarded" {:type ::used}))))
            (when live
              (waits-no-more! host state)
              (swap! state dissoc :live)
              (when-not machine (.remove ^java.util.Set (:states host) state)))
            [live machine]))]
    (if live
      live
      (do (count! host :copies)
          (with-slot host #(backend/restore! backend machine))))))

(defn resume
  "Answer the question that `k` waits with: the next one, or {:op \"return\" :args [value]}.
   `:once?` promises that `k` is not resumed again. `:seed`, an integer or a string, is what the random
   numbers of the program depend on from here; copies need different ones. `:ms` and `:limit` bound the time and the size of the next question."
  ([k value] (resume k value nil))
  ([^Continuation k value {:keys [once? seed] :as opts}]
   (check-timeout! opts)
   (let [host (.-host k) state (.-state k)
         lock (.readLock (.-readers k))
         ask! #(question! host % (cond-> {:value value} seed (assoc :seed seed)) opts)]
     ;; Concurrent restores can share the snapshot. Explicit discard must
     ;; wait for all of them, including a retry after a failed write.
     (.lock lock)
     (try
       (while-open host
                   (fn []
                     (try (ask! (take! host state once?))
                          (catch clojure.lang.ExceptionInfo e
                            ;; A sandbox that died while waiting never saw the answer.
                            (if (= ::gone (:type (ex-data e)))
                              (if-let [machine (:machine @state)]
                                (ask! (with-slot host #(backend/restore! (:backend host) machine)))
                                (throw (lost)))
                              (throw e))))))
       (finally (.unlock lock) (Reference/reachabilityFence k))))))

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
    (or (try (while-open (.-host k) #(locking state (frozen! (.-host k) state))) (finally (Reference/reachabilityFence k)))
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
  (let [lock (.writeLock (.-readers k))]
    (.lock lock)
    (try (drop! (.-host k) (.-state k))
         (finally (.unlock lock)))))
