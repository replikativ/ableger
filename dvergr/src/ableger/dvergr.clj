(ns ableger.dvergr
  "The programs of a Dvergr room's shell in a machine.

   The machine belongs to the world of the room, like its files: what a command starts is
   there for the next one, and a fork of the room, such as a Run or an attempt of a search,
   goes on with a copy of its own.

   `server &` leaves a program running. The command `machine`, where a host allows it, runs any
   program of this computer in the machine: `machine ps`, `machine kill 17`, `machine cat /tmp/x`.

   What the machines of a room and its forks hold in memory is a capacity of the room,
   `:programs`, next to the heap that its Clojure code keeps (dvergr.room.capacity). The
   kernel holds the limit. What they take on disk is another, `:program-files`.

   `save!` keeps the programs of a world for a later process, and `load!` lets another world go
   on with them."
  (:require [clojure.java.io :as io]
            [dvergr.agent.process :as process]
            [dvergr.intake.jail :as jail]
            [dvergr.room.capacity :as capacity]
            [dvergr.substrate.paths :as paths]
            [ableger.effects :as effects]
            [ableger.gvisor :as gvisor]
            [ableger.shell :as shell]
            [org.replikativ.spindel.core :as spindel]
            [replikativ.logging :as log])
  (:import [java.io ByteArrayOutputStream File InputStream OutputStream]
           [java.security MessageDigest]
           [java.util HexFormat]
           [java.util.concurrent Executors ExecutorService RejectedExecutionException ThreadFactory TimeUnit]))

(def ^:private place [:ableger/session])

(def ^:private packages-at "/installed")

(defn- packages ^File [] (doto (io/file (str (paths/path "packages"))) .mkdirs))

(defn- with-packages
  "`base` with what is installed for any room. A program can enter the directories that it is
   told, and cannot list the others: their names are digests of what a project asks for."
  [base]
  (assoc-in base [:mounts (str (doto (packages) (.setReadable false false) (.setReadable true true) (.setExecutable true false)))] packages-at))

(defn- links [installed]
  (update-vals installed
               #(let [path (.normalize (.toPath (io/file %))) store (.toPath (packages))]
                  (when-not (.startsWith path store)
                    (throw (ex-info "These packages are not where the machine finds them" {:type ::packages :directory %})))
                  (str packages-at "/" (.relativize store path)))))

(defn- lock!
  "Commands of one world take turns."
  [world]
  (:lock (get-in (spindel/update-in-world! world place #(or % {:lock (Object.)})) place)))

(defn- stopped [turn] (and turn (process/aborted? turn)))

(defn- say! [sink ^bytes bs]
  (when (instance? OutputStream sink) (.write ^OutputStream sink bs) (.flush ^OutputStream sink)))

(defn- input ^bytes [in]
  (if (instance? InputStream in)
    (let [out (ByteArrayOutputStream.)] (io/copy in out) (.toByteArray out))
    (byte-array 0)))

(def ^:private no-longer
  "The programs that were still running here ended when the server was restarted, because they no longer fit it. Start them again if you need them.")

(defn- failure
  "What `f` answers, `:ended` when its machine took too much memory, or `:lost` when that has no
   room to start or was ended before. A `thawed?` one may not start on this server any more."
  [f thawed?]
  (try (f) (catch Throwable e
             (let [e (if (instance? java.util.concurrent.ExecutionException e) (or (ex-cause e) e) e)]
               (case (:type (ex-data e))
                 ::gvisor/memory :ended
                 (::gvisor/no-room ::effects/lost) :lost
                 ::gvisor/runtime (if thawed? :lost (throw e))
                 (throw e))))))

(defn- run!*
  [world open full? {:keys [binds installed dir env in out err timeout-ms background?]} argv]
  (let [machine? (= "machine" (first argv))
        argv (cond (not machine?) argv
                   (next argv) (vec (rest argv))
                   :else ["sh" "-c" "echo 'Usage: machine <command>, for example machine ps' >&2; exit 2"])
        [[root at]] binds turn process/*current-process* given (input in)
        lock (lock! world)
        tell (fn [& text] (say! err (.getBytes (str (apply str text) "\n") "UTF-8")))
        ;; a room without programs has no machine: the first command opens the session
        attempt (fn [session argv]
                  (let [work (future (shell/run (or session (open)) {:root root :at at :dir dir :env env :in given
                                                                     :ms (or timeout-ms jail/default-timeout-ms) :skip jail/build-directories :links (links installed) :background? background?}
                                                argv))]
                    (loop []
                      (or (failure #(deref work 100 nil) (:thawed? session))
                          (if (stopped turn) (do (future-cancel work) ::stopped) (recur))))))]
    (locking lock
      (try
        (let [before (:session (spindel/get-in-world world place))
              r (if (and before (not machine?) (full?)) ::full
                    (if (and before (nil? (:k before))) :lost (attempt before argv)))
              ;; what ran before may itself no longer fit, when the limit was lowered: then no command would
              thawed? (:thawed? before)
              lost? (and before (or (= :lost r) (and (= :ended r) (#{:ended :lost} (attempt before ["true"])))))
              r (if lost?
                  (do (tell (if (and thawed? (not= :ended r)) no-longer
                              "The programs that were still running here were ended, because the room is at its memory limit."))
                      (spindel/update-in-world! world place dissoc :session)
                      (attempt nil argv))
                  r)]
          ;; what a command did that was stopped is not in the world: the session before it stays
          (case r
            ::stopped 130
            ::full
            (do (tell "The programs of this room are at their limit on disk. End some with machine kill, or delete files that they wrote outside of the project with machine rm. Proposals and attempts that are open keep copies too.") 122)
            (:ended :lost)
            (do (tell "Ended: the programs of this room may not hold more memory." (when (and before (not lost?)) " What ran before this command goes on.")) 137)
            (do (spindel/update-in-world! world place assoc :session (dissoc (:session r) :thawed?))
                ;; the next command starts from here, and a fork of the room too
                (effects/freeze-soon! (:k (:session r)))
                (say! out (:out r)) (say! err (:err r))
                (when-let [{:keys [process log]} (:background r)]
                  (tell "Runs in the background as process " process ". Its output: machine cat " log ". To end it: machine kill " process))
                (:exit r))))
        (finally (run! #(capacity/measured! % world) [:programs :program-files]))))))

(defn runner
  "The `:run` of jail settings for `world`. `host` is a `ableger.effects` host, `base` the
   answer of `ableger.shell/base!`."
  [{:keys [rt] :as host} base world]
  (let [account (when (:cgroup rt) (capacity/account world))]
    (partial run!* world
             #(shell/open host (cond-> (with-packages base) account (assoc :account account)))
             #(boolean (and account (gvisor/disk-full? rt account) (do (System/gc) (Thread/sleep 300) (gvisor/disk-full? rt account)))))))

(defn provide-capacity!
  "Let rooms hold `:programs`, the memory of their machines, and `:program-files`, what their frozen
   machines take on disk. The runtime of `host` needs a
   `:cgroup`, and its `:account-memory` is for rooms without a limit of their own."
  [{:keys [rt]}]
  (capacity/provide! :programs
                     {:usage #(when (gvisor/account? rt %) (gvisor/usage rt %))
                      :set-limit! #(gvisor/limit! rt %1 %2)
                      :close! #(gvisor/close-account! rt %)
                      :name "Memory of programs"
                      :advice "At the limit, programs that need more are ended. End those you no longer need."})
  (capacity/provide! :program-files
                     {:usage #(let [u (gvisor/disk rt %)] (when (pos? (:held u)) u))
                      :set-limit! #(gvisor/limit-disk! rt %1 %2)
                      :close! #(gvisor/limit-disk! rt % nil)
                      :name "Programs on disk"
                      :advice "At the limit no other program starts. End those you no longer need, and drop attempts."}))

(defn register!
  "Let every room run `commands` in a machine of its own. `jail/unregister!` ends that."
  [host base commands]
  (jail/register! ::ableger (fn [{:keys [world]}] {:commands commands :run (runner host base world)})))

(defn session
  "What the programs of `world` stand at now, a value, or nil when none ran. It outlives the
   world."
  [world]
  (:session (spindel/get-in-world world place)))

(defn continue!
  "Let the programs of `world` go on from `session`, for a world that starts at the files that
   belong to it."
  [world session]
  (spindel/update-in-world! world place (constantly {:lock (Object.) :session session}))
  nil)

(defn end!
  "End what the programs of the room of `world` left running, in its forks too."
  [{:keys [rt]} world]
  (gvisor/close-account! rt (capacity/account world))
  nil)

(defn- guest!
  "The programs of this library that run in machines, in a directory of this host."
  [directory]
  (let [programs (into (sorted-map) (map (juxt identity #(slurp (io/resource (str "ableger/guest/" %))))) ["machine.py" "shell.py"])
        version (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes (pr-str programs) "UTF-8")) 0 8)
        place (io/file directory version)]
    ;; saved machines go on only with the files that they had, so these are written once
    (doseq [[name text] programs :let [f (io/file place name)] :when (not (.exists f))]
      (spit (doto f io/make-parents) text))
    (str place)))

;; Saving. One thread saves; of a name that is saved again before its turn only the last counts.

(defn- saver [{:keys [rt]} archive]
  {:rt rt :archive archive :pending (atom {}) :saved (atom 0)
   :thread (Executors/newSingleThreadExecutor (reify ThreadFactory (newThread [_ r] (doto (Thread. ^Runnable r "machine-saver") (.setDaemon true)))))})

(defn- save-one! [{:keys [rt archive pending saved]} name]
  (when-let [session (get @pending name)]
    (try
      (if (= ::forget session)
        (do (gvisor/forget! rt name) (when archive ((:forget! archive) name)))
        (let [{:keys [machine data]} (shell/frozen session)]
          (gvisor/save! rt name machine data)
          (java.lang.ref.Reference/reachabilityFence (:k session))
          (when archive ((:put! archive) name))))
      (when (and archive (zero? (mod (swap! saved inc) 100))) ((:collect! archive)))
      (catch Throwable t
        (log/warn ::save "The programs of a room could not be saved" {:name name :error (ex-message t)})))
    ;; what came meanwhile has a turn of its own
    (swap! pending #(if (identical? session (get % name)) (dissoc % name) %))))

(defn- soon! [{:keys [^ExecutorService thread pending] :as saver} name what]
  (swap! pending assoc name what)
  (try (.execute thread #(save-one! saver name)) (catch RejectedExecutionException _))
  nil)

(defn- save!
  "Keep what the programs of `world` stand at now as `name`, in the background, or forget that name when
   none run."
  [saver world name]
  (soon! saver name (or (session world) ::forget)))

(defn- load!
  "Let the programs of `world` go on from what was saved as `name`. Whether there was anything. When it
   cannot go on here, the next command says so."
  [{:keys [host]} {:keys [rt archive pending]} world name]
  (let [waits (get @pending name)
        thawed (try
                 (if waits
                   (when-not (= ::forget waits) waits)
                   (when-let [s (let [here #(gvisor/load! rt name {:account (capacity/account world)})]
                                  (or (here) (when (and archive ((:fetch! archive) name)) (here))))]
                     (assoc (shell/thaw host s) :thawed? true)))
                 (catch Exception e
                   (log/warn ::load "Saved programs cannot go on" {:name name :error (ex-message e)})
                   {:thawed? true}))]
    (when thawed (continue! world thawed) true)))

(defn- open-archive
  "Functions on an archive in the konserve store of `config`."
  [rt {:keys [backend] :as config}]
  ;; the others are libraries of their own, such as konserve-s3
  (when-not (#{:file :memory} backend) (require (symbol (str "konserve-" (name backend) ".core"))))
  (let [f (fn [s] (requiring-resolve (symbol "ableger.archive" s)))
        connect (requiring-resolve 'konserve.core/connect-store) create (requiring-resolve 'konserve.core/create-store)
        exists? (requiring-resolve 'konserve.core/store-exists?) now {:sync? true}
        archive ((f "open") ((if (exists? config now) connect create) config now))]
    {:put! #((f "put!") archive rt %) :fetch! #((f "fetch!") archive rt %) :forget! #((f "forget!") archive %)
     :collect! #((f "collect!") archive) :close! #((f "close!") archive)}))

(defn open!
  "Let a server keep the programs of its rooms. `:runsc`, `:store` and `:cgroup` are needed, and all
   options are those of `gvisor/open-runtime`. A room gets 1 GB of memory, 10 GB on disk and two
   processors by itself. `:archive`, the configuration of a konserve store, gets a copy of what is
   saved (`ableger.archive`). Answers with

     :run        for a world, the `:run` of its jail settings
     :session    what its programs stand at now
     :continue!  let those of a world go on from a session
     :save!      keep those of a world under a name, for a later process
     :load!      let a world go on from what was saved, whether there was anything
     :forget!    give up what was saved as a name
     :end!       end the programs of its room
     :memory     bytes that a room without a limit of its own may hold
     :disk       and bytes on disk
     :close!     end all, without arguments. What is saved stays"
  [{:keys [store cgroup runsc archive] :as opts}]
  (when-not (and store cgroup runsc)
    (throw (ex-info "Programs of rooms need :runsc, :store and :cgroup" {:type ::options})))
  (let [rt (gvisor/open-runtime (-> (merge {:account-memory (* 1024 1048576) :account-disk (* 10 1024 1048576) :account-cpus 2} opts)
                                    (update :flags #(into ["--ignore-cgroups"] %))))
        ;; nobody can name the machines of an earlier process
        _ (run! #(gvisor/discard! rt %) (gvisor/machines rt))
        host (effects/open-host rt)
        base (shell/base! (io/file store "root") (guest! (io/file store "guest")))
        archive (when archive (open-archive rt archive))
        saver (saver host archive)]
    (provide-capacity! host)
    {:run (partial runner host base) :session session :continue! continue! :end! (partial end! host)
     :save! (partial save! saver) :load! (partial load! {:host host} saver) :forget! #(soon! saver % ::forget)
     :memory (:account-memory rt) :disk (:account-disk rt)
     :close! (fn []
               (doto ^ExecutorService (:thread saver) .shutdown (.awaitTermination 120 TimeUnit/SECONDS))
               (when archive ((:close! archive)))
               (run! #(capacity/provide! % nil) [:programs :program-files])
               (effects/close-host! host) (gvisor/close-runtime! rt))}))
