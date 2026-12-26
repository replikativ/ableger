(ns machines.dvergr
  "The programs of a Dvergr room's shell in a machine.

   The machine belongs to the world of the room, like its files: what a command starts is
   there for the next one, and a fork of the room, such as a Run or an attempt of a search,
   goes on with a copy of its own.

   `server &` leaves a program running. The command `machine`, where a host allows it, runs any
   program of this computer in the machine: `machine ps`, `machine kill 17`, `machine cat /tmp/x`.

   What the machines of a room and its forks hold in memory is a capacity of the room,
   `:programs`, next to the heap that its Clojure code keeps (dvergr.room.capacity). The
   kernel holds the limit."
  (:require [clojure.java.io :as io]
            [dvergr.agent.process :as process]
            [dvergr.intake.jail :as jail]
            [dvergr.room.capacity :as capacity]
            [dvergr.substrate.paths :as paths]
            [machines.effects :as effects]
            [machines.gvisor :as gvisor]
            [machines.shell :as shell]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.io ByteArrayOutputStream File InputStream OutputStream]))

(def ^:private place [:machines/session])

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

(defn- failure
  "What `f` answers, `:ended` when its machine took too much memory, or `:lost` when that has no
   room to start or was ended before."
  [f]
  (try (f) (catch Throwable e
             (let [e (if (instance? java.util.concurrent.ExecutionException e) (or (ex-cause e) e) e)]
               (case (:type (ex-data e))
                 ::gvisor/memory :ended
                 (::gvisor/no-room ::effects/lost) :lost
                 (throw e))))))

(defn- run!*
  [world open {:keys [binds installed dir env in out err timeout-ms background?]} argv]
  (let [argv (cond (not= "machine" (first argv)) argv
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
                      (or (failure #(deref work 100 nil))
                          (if (stopped turn) (do (future-cancel work) ::stopped) (recur))))))]
    (locking lock
      (try
        (let [before (:session (spindel/get-in-world world place))
              r (attempt before argv)
              ;; what ran before may itself no longer fit, when the limit was lowered: then no command would
              lost? (and before (or (= :lost r) (and (= :ended r) (#{:ended :lost} (attempt before ["true"])))))
              r (if lost?
                  (do (tell "The programs that were still running here were ended, because the room is at its memory limit.")
                      (spindel/update-in-world! world place dissoc :session)
                      (attempt nil argv))
                  r)]
          ;; what a command did that was stopped is not in the world: the session before it stays
          (case r
            ::stopped 130
            (:ended :lost)
            (do (tell "Ended: the programs of this room may not hold more memory." (when (and before (not lost?)) " What ran before this command goes on.")) 137)
            (do (spindel/update-in-world! world place assoc :session (:session r))
                ;; the next command starts from here, and a fork of the room too
                (effects/freeze-soon! (:k (:session r)))
                (say! out (:out r)) (say! err (:err r))
                (when-let [{:keys [process log]} (:background r)]
                  (tell "Runs in the background as process " process ". Its output: machine cat " log ". To end it: machine kill " process))
                (:exit r))))
        (finally (capacity/measured! :programs world))))))

(defn runner
  "The `:run` of jail settings for `world`. `host` is a `machines.effects` host, `base` the
   answer of `machines.shell/base!`."
  [{:keys [rt] :as host} base world]
  (let [account (when (:cgroup rt) (capacity/account world))]
    (partial run!* world #(shell/open host (cond-> (with-packages base) account (assoc :account account))))))

(defn provide-capacity!
  "Let rooms hold `:programs`, the memory of their machines. The runtime of `host` needs a
   `:cgroup`, and its `:account-memory` is for rooms without a limit of their own."
  [{:keys [rt]}]
  (capacity/provide! :programs
                     {:usage #(when (gvisor/account? rt %) (gvisor/usage rt %))
                      :set-limit! #(gvisor/limit! rt %1 %2)
                      :close! #(gvisor/close-account! rt %)
                      :name "Memory of programs"
                      :advice "At the limit, programs that need more are ended. End those you no longer need."}))

(defn register!
  "Let every room run `commands` in a machine of its own. `jail/unregister!` ends that."
  [host base commands]
  (jail/register! ::machines (fn [{:keys [world]}] {:commands commands :run (runner host base world)})))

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
  (doseq [name ["machine.py" "shell.py"]]
    (spit (doto (io/file directory name) io/make-parents) (slurp (io/resource (str "machines/guest/" name)))))
  (str directory))

(defn open!
  "Let a server keep the programs of its rooms. `:runsc`, `:store` and `:cgroup` are needed, and all
   options are those of `gvisor/open-runtime`. A room gets 1 GB of memory and two processors by
   itself. Answers with

     :run        for a world, the `:run` of its jail settings
     :session    what its programs stand at now
     :continue!  let those of a world go on from a session
     :end!       end the programs of its room
     :memory     bytes that a room without a limit of its own may hold
     :close!     end all, without arguments"
  [{:keys [store cgroup runsc] :as opts}]
  (when-not (and store cgroup runsc)
    (throw (ex-info "Programs of rooms need :runsc, :store and :cgroup" {:type ::options})))
  (let [rt (gvisor/open-runtime (-> (merge {:account-memory (* 1024 1048576) :account-cpus 2} opts)
                                    (update :flags #(into ["--ignore-cgroups"] %))))
        host (effects/open-host rt)
        base (shell/base! (io/file store "root") (guest! (io/file store "guest")))]
    (provide-capacity! host)
    {:run (partial runner host base) :session session :continue! continue! :end! (partial end! host)
     :memory (:account-memory rt)
     :close! (fn [] (capacity/provide! :programs nil) (effects/close-host! host) (gvisor/close-runtime! rt))}))
