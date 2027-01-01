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

   Machines have no network. A room for which the host has a policy gets a gate
   (dvergr.intake.network), which holds for all its forks, and for what still runs too.

   `save!` keeps the programs of a world for a later process, and `load!` lets another world go
   on with them."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [dvergr.agent.process :as process]
            [dvergr.intake.jail :as jail]
            [dvergr.intake.network :as network]
            [dvergr.room.capacity :as capacity]
            [dvergr.substrate.paths :as paths]
            [ableger.effects :as effects]
            [ableger.gvisor :as gvisor]
            [ableger.shell :as shell]
            [org.replikativ.spindel.core :as spindel]
            [replikativ.logging :as log])
  (:import [java.io ByteArrayOutputStream File InputStream OutputStream]
           [java.nio.file Files LinkOption]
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

(defn- with-settings
  "`env` with the variables of `base` that it does not have, and the places of programs of both."
  [env {there :env}]
  (cond-> (merge there env)
    (get there "PATH") (assoc "PATH" (str/join ":" (distinct (mapcat #(some-> (get % "PATH") (str/split #":")) [env there]))))))

(defn- lock!
  "Commands of one world take turns. A fork inherits the session but gets
   its own lock on first use. World ids are unique within a fork family."
  [world]
  (let [id (spindel/world-id world)
        state (spindel/update-in-world! world place
                                        (fn [entry]
                                          (if (= id (:world-id entry))
                                            entry
                                            (assoc entry :world-id id :lock (Object.)))))]
    (:lock (get-in state place))))

(defn- stopped [turn] (and turn (process/aborted? turn)))

(defn- say! [sink ^bytes bs]
  (when (instance? OutputStream sink) (.write ^OutputStream sink bs) (.flush ^OutputStream sink)))

(defn- input ^bytes [in]
  (if (instance? InputStream in)
    (let [out (ByteArrayOutputStream.)] (io/copy in out) (.toByteArray out))
    (byte-array 0)))

(def ^:private no-longer
  "The programs that were still running here ended when the server was restarted, because they no longer fit it. Start them again if you need them.")

(def ^:private no-disk
  "There is no room on the server's disk for this command. An admin of the server has to make some, or the owner of the room ends its programs.")

(def ^:private pool-busy "All machine slots are busy. Try again later. This command did not start.")

(defn- failure
  "What `f` answers, `:ended` when its machine took too much memory, `:died` when that ended by itself, or `:lost` when that has no
   room to start or was ended before. A `thawed?` one may not start on this server any more."
  [f thawed?]
  (try (f) (catch Throwable e
             (let [e (if (instance? java.util.concurrent.ExecutionException e) (or (ex-cause e) e) e)]
               (case (:type (ex-data e))
                 ::gvisor/memory :ended
                 ::effects/ended :died
                 ::gvisor/too-much :too-much
                 ::gvisor/no-disk :no-disk
                 ::gvisor/pool-busy :pool-busy
                 (::gvisor/no-room ::effects/lost) :lost
                 ::gvisor/runtime (if thawed? :lost (throw e))
                 (throw e))))))

(defn- ended
  "How often somebody ended the programs of the room of `world`. What stood before is not to come back,
   also where it is frozen."
  [{:keys [ends]} world]
  (get (some-> ends deref) (capacity/account world) 0))

(defn- run!*
  [host world open full? gate {:keys [binds installed dir env in out err timeout-ms background?]} argv]
  (let [machine? (= "machine" (first argv))
        argv (cond (not machine?) argv
                   (next argv) (vec (rest argv))
                   :else ["sh" "-c" "echo 'Usage: machine <command>, for example machine ps' >&2; exit 2"])
        [[root at]] binds turn process/*current-process* given (input in)
        lock (lock! world)
        gate (gate)
        tell (fn [& text] (say! err (.getBytes (str (apply str text) "\n") "UTF-8")))
        ;; a room without programs has no machine: the first command opens the session
        attempt (fn [session argv]
                  (let [work (future (shell/run (or session (open)) {:root root :at at :dir dir :in given :gate gate
                                                                     :env (if gate (merge network/environment env) env)
                                                                     :ms (or timeout-ms jail/default-timeout-ms) :skip jail/build-directories :links (links installed) :background? background?}
                                                argv))]
                    (loop []
                      (or (failure #(deref work 100 nil) (:thawed? session))
                          (if (stopped turn) (do (future-cancel work) ::stopped) (recur))))))]
    (locking lock
      (try
        (let [before (:session (spindel/get-in-world world place))
              now (ended host world)
              gone? (and before (not= now (:ended before)))
              r (cond gone? :lost
                      (and before (not machine?) (full?)) ::full
                      (and before (nil? (:k before))) :lost
                      :else (attempt before argv))
              ;; what ran before may itself no longer fit, when the limit was lowered: then no command would
              thawed? (:thawed? before)
              lost? (and before (or (= :lost r) (and (= :ended r) (#{:ended :lost} (attempt before ["true"])))))
              r (if lost?
                  (do (tell (if (and thawed? (not gone?) (not= :ended r)) no-longer
                                "The programs that were still running here were ended: the room was at a limit, somebody ended its programs or changed what they are, or their machine failed."))
                      (spindel/update-in-world! world place dissoc :session)
                      (attempt nil argv))
                  r)]
          ;; what a command did that was stopped is not in the world: the session before it stays
          (case r
            ::stopped 130
            :pool-busy (do (tell pool-busy) 75)
            :no-disk (do (tell no-disk) 122)
            ::full
            (do (tell "The programs of this room are at their limit on disk. End some with machine kill, or delete files that they wrote outside of the project with machine rm. Proposals and attempts that are open keep copies too.") 122)
            :died
            (do (tell "The machine of this workspace stopped during the command." (when before " What ran before it goes on from where it stood.")) 137)
            (:ended :lost)
            (do (tell "Ended: the programs of this room may not hold more memory." (when (and before (not lost?)) " What ran before this command goes on.")) 137)
            (do (spindel/update-in-world! world place assoc :session (assoc (dissoc (:session r) :thawed?) :account (capacity/account world) :ended now))
                ;; the next command starts from here, and a fork of the room too
                (effects/freeze-soon! (:k (:session r)))
                (say! out (:out r)) (say! err (:err r))
                (when-let [{:keys [process log]} (:background r)]
                  (tell "Runs in the background as process " process ". Its output: machine cat " log ". To end it: machine kill " process))
                (:exit r))))
        (finally (run! #(capacity/measured! % world) [:programs :program-files]))))))

(defn- gate!
  "The gate of `account`, opened when its `policy` first allows anything, for `shell/run`, or nil while it
   allows nothing."
  [{:keys [rt]} gates traffic account policy]
  ;; the newest function answers, also one that allows less, and for connections that were made before
  (when-let [known (get @gates account)] (reset! (:policy known) policy))
  (when (seq (policy))
    (let [socket (io/file (gvisor/socket-dir rt account) "proxy")]
      (locking gates
        (when-not (get @gates account)
          (let [current (atom policy)]
            (swap! gates assoc account {:policy current :close! (network/open! {:socket socket :policy #((deref current))
                                                                                :passed (fn [direction n] (swap! traffic update-in [account direction] (fnil + 0) n))})}))))
      {:socket (str gvisor/sockets-at "/proxy") :port network/port})))

(defn- close-gate! [gates account]
  (locking gates
    (when-let [{:keys [close!]} (get @gates account)]
      (swap! gates dissoc account)
      (close!))))

(defn- once!
  "The `:once` of jail settings for `world`."
  [{:keys [rt]} base world]
  (fn [{:keys [binds reads env dir in out err timeout-ms]} argv]
    (let [turn process/*current-process* ended (promise) account (capacity/account world)
          ;; as much as its programs may take on disk
          most (gvisor/disk-limit rt account)
          owner (Files/getAttribute (.toPath (io/file (if-let [[[from]] (seq binds)] from (System/getProperty "java.io.tmpdir")))) "unix:uid" (make-array LinkOption 0))
          work (future (try (gvisor/once! rt {:rootfs (:rootfs base) :mounts (merge (:mounts base) reads) :writes (into {} binds) :env (with-settings env base) :cwd dir :uid owner :gid owner
                                              :command argv :in (input in) :ms (or timeout-ms jail/default-timeout-ms) :account account :most most})
                            (finally (deliver ended true))))]
      (loop []
        (let [r (failure #(deref work 100 nil) false)]
          ;; whoever asked removes what it wrote, so it has to be gone then
          (cond (stopped turn) (do (future-cancel work) (deref ended 60000 nil) 130)
                (= :too-much r) (do (say! err (.getBytes (str "Ended: this " (when most (str "takes more than the " (quot most 1048576) " MB on disk that this room may use, or ")) "prints too much.\n"))) 1)
                (nil? r) (recur)
                (= :pool-busy r) (do (say! err (.getBytes (str pool-busy "\n"))) 75)
                (= :no-disk r) (do (say! err (.getBytes (str no-disk "\n"))) 122)
                (keyword? r) (do (say! err (.getBytes "Ended: the programs of this room may not hold more memory.\n")) 137)
                :else (do (say! out (.getBytes ^String (:out r) "UTF-8")) (say! err (.getBytes ^String (:err r) "UTF-8"))
                          (if (:timeout? r) 124 (:exit r)))))))))

(defn runner
  "The `:run` of jail settings for `world`. `host` is a `ableger.effects` host, `base` the
   answer of `ableger.shell/base!`, `gate` a function that says where its network is."
  [{:keys [rt] :as host} base gate world]
  (let [account (when (:cgroup rt) (capacity/account world))]
    (fn [options argv]
      (run!* host world
             #(shell/open host (cond-> (with-packages (dissoc base :env)) account (assoc :account account)))
             #(boolean (and account (gvisor/disk-full? rt account) (do (System/gc) (Thread/sleep 300) (gvisor/disk-full? rt account))))
             gate (update options :env with-settings base) argv))))

(defn provide-capacity!
  "Let rooms hold `:programs`, the memory of their machines, and `:program-files`, what their frozen
   machines take on disk. The runtime of `host` needs a
   `:cgroup`, and its `:account-memory` is for rooms without a limit of their own. `closed` hears of the
   account of a room that is closed."
  [{:keys [rt]} closed]
  (capacity/provide! :programs
                     {:usage #(when (gvisor/account? rt %) (gvisor/usage rt %))
                      :set-limit! #(gvisor/limit! rt %1 %2)
                      :close! #(do (gvisor/close-account! rt %) (closed %))
                      :name "Memory of programs"
                      :advice "At the limit, programs that need more are ended. End those you no longer need."})
  (capacity/provide! :program-files
                     {:usage #(let [u (gvisor/disk rt %)] (when (pos? (:held u)) u))
                      :set-limit! #(gvisor/limit-disk! rt %1 %2)
                      :close! #(gvisor/limit-disk! rt % nil)
                      :name "Programs on disk"
                      :advice "At the limit no other program starts. End those you no longer need, and drop attempts."}))

(defn session
  "What the programs of `world` stand at now, a value, or nil when none ran. It outlives the
   world."
  [world]
  (:session (spindel/get-in-world world place)))

(defn- continue!
  "Let the programs of `world` go on from `session`, for a world that starts at the files that
   belong to it. Those of another room go on in a copy that has the limits and the network of this one."
  [{:keys [rt] :as host} world session]
  (let [account (capacity/account world)
        mine (if (or (nil? (:k session)) (= account (:account session)))
               session
               (let [{:keys [machine data]} (shell/frozen session) copy (gvisor/copy! rt machine account)]
                 (java.lang.ref.Reference/reachabilityFence (:k session))
                 (assoc (shell/thaw host {:machine copy :data data}) :account account :ended (ended host world))))]
    (locking (lock! world)
      (spindel/update-in-world! world place assoc :session mine)))
  nil)

(defn end!
  "End what the programs of the room of `world` left running, in its forks too."
  [{:keys [rt ends]} world]
  (swap! ends update (capacity/account world) (fnil inc 0))
  (gvisor/close-account! rt (capacity/account world))
  nil)

(defn- guest!
  "The programs of this library that run in machines, in a directory of this host."
  [directory]
  (let [programs (into (sorted-map) (map (juxt identity #(slurp (io/resource (str "ableger/guest/" %))))) ["machine.py" "shell.py" "gate.py"])
        version (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes (pr-str programs) "UTF-8")) 0 8)
        place (io/file directory version)]
    ;; saved machines go on only with the files that they had, so these are written once
    (doseq [[name text] programs :let [f (io/file place name)] :when (not (.exists f))]
      (spit (doto f io/make-parents) text))
    ;; programs run as another user than this server, which may keep its files to itself
    (doseq [^File f (into [(io/file directory) place] (map #(io/file place %)) (keys programs))]
      (.setReadable f true false)
      (when (.isDirectory f) (.setExecutable f true false)))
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
  [{:keys [host]} {:keys [rt archive pending ^ExecutorService thread] :as saver} world name]
  ;; what waits to be saved belongs to the account of another world: it is saved first, and copied from there
  (when (contains? @pending name) (.get (.submit thread ^Runnable #(save-one! saver name))))
  (let [thawed (try
                 (when-let [s (let [here #(gvisor/load! rt name {:account (capacity/account world)})]
                                (or (here) (when (and archive ((:fetch! archive) name)) (here))))]
                   (assoc (shell/thaw host s) :thawed? true :account (capacity/account world) :ended (ended host world)))
                 (catch Exception e
                   (log/warn ::load "Saved programs cannot go on" {:name name :error (ex-message e)})
                   {:thawed? true :account (capacity/account world) :ended (ended host world)}))]
    (when thawed (continue! host world thawed) true)))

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
   processors by itself, and 2 GB of the disk stay free. `:archive`, the configuration of a konserve store, gets a copy of what is
   saved (`ableger.archive`). Programs are those of this computer, or those of `:base`, options of `gvisor/boot!`
   such as a `:rootfs` with Python and programs of its own, and an `:env` for all of them. Answers with

     :settings   for a world, the `:run` and `:once` of its jail settings. With `:network`, a function that
                 answers a policy of `dvergr.intake.network`, its programs reach what that allows now. A `:base` of its own is for the machine that its next
                 first command starts: what runs goes on with the files that it has, until `:end!`
     :session    what its programs stand at now
     :continue!  let those of a world go on from a session
     :save!      keep those of a world under a name, for a later process
     :load!      let a world go on from what was saved, whether there was anything
     :forget!    give up what was saved as a name
     :end!       end the programs of its room
     :pool       sample account slots with no arguments, see gvisor/pool-status
     :spent      what the programs of each room used since this was opened, by account
                 (`dvergr.room.capacity/account`), without arguments: `gvisor/spent`, what they take
                 on disk now, `:disk`, and the bytes that they `:sent` to sites and `:received`
     :memory     bytes that a room without a limit of its own may hold
     :disk       and bytes on disk
     :close!     end all, without arguments. What is saved stays"
  [{:keys [store cgroup runsc archive base] :as opts}]
  (when-not (and store cgroup runsc)
    (throw (ex-info "Programs of rooms need :runsc, :store and :cgroup" {:type ::options})))
  (let [rt (gvisor/open-runtime (-> (merge {:sockets? true :account-memory (* 1024 1048576) :account-disk (* 10 1024 1048576) :disk-reserve (* 2 1024 1048576) :account-cpus 2} opts)
                                    (update :flags #(into ["--ignore-cgroups"] %))))
        ;; nobody can name the machines of an earlier process
        _ (run! #(gvisor/discard! rt %) (gvisor/machines rt))
        host (assoc (effects/open-host rt) :ends (atom {})) gates (atom {}) traffic (atom {})
        guest (guest! (io/file store "guest"))
        with-guest #(assoc-in % [:mounts guest] "/guest")
        base (if base (with-guest base) (shell/base! (io/file store "root") guest))
        archive (when archive (open-archive rt archive))
        saver (saver host archive)]
    (provide-capacity! host #(close-gate! gates %))
    {:settings (fn [world & [{:keys [network] own :base}]]
                 (let [base (if own (with-guest own) base)]
                   {:run (runner host base #(gate! host gates traffic (capacity/account world) (or network (constantly nil))) world)
                    :once (once! host base world)}))
     :session session :continue! (partial continue! host) :end! (partial end! host)
     :save! (partial save! saver) :load! (partial load! {:host host} saver) :forget! #(soon! saver % ::forget)
     :pool #(gvisor/pool-status rt)
     :spent #(merge-with merge (gvisor/spent rt) (update-vals (gvisor/disk-by-account rt) (partial hash-map :disk)) @traffic)
     :memory (:account-memory rt) :disk (:account-disk rt)
     :close! (fn []
               (doto ^ExecutorService (:thread saver) .shutdown (.awaitTermination 120 TimeUnit/SECONDS))
               (when archive ((:close! archive)))
               (run! #(capacity/provide! % nil) [:programs :program-files])
               (run! #(close-gate! gates %) (keys @gates))
               (try (effects/close-host! host) (finally (gvisor/close-runtime! rt))))}))
