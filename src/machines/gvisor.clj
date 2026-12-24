(ns machines.gvisor
  "Frozen machines as values, on unmodified gVisor.

   A frozen machine is a directory with the memory, processes and files of a sandbox
   at one moment. It never changes. `step` restores it into a sandbox of its own, runs
   one command, freezes the result as a new machine and removes the sandbox. So no
   sandbox runs between steps, a failed step leaves nothing behind, and a step can be
   repeated from the same machine.

   Machines have no network. What a command sends to the outside is its output."
  (:refer-clojure :exclude [bases])
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]
           [java.nio.file CopyOption Files LinkOption StandardCopyOption]
           [java.util.concurrent TimeUnit]))

(defn- delete-tree! [^File f]
  (when (Files/isDirectory (.toPath f) (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
    (run! delete-tree! (.listFiles f)))
  (Files/deleteIfExists (.toPath f)))

(defn- read-limited [^java.io.InputStream in limit]
  (let [out (java.io.ByteArrayOutputStream.) buffer (byte-array 65536)]
    (loop [cut? false]
      (let [n (.read in buffer)]
        (if (neg? n)
          {:text (.toString out "UTF-8") :cut? cut?}
          (let [room (- limit (.size out))]
            (when (pos? room) (.write out buffer 0 (min n room)))
            (recur (or cut? (< room n)))))))))

(defn- run-process
  "Run argv. {:exit :out :err :cut?}, or :timeout? true once `ms` have passed. Output goes
   to files, because a sandbox may keep the pipes of the command that started it."
  [argv {:keys [ms limit in] :or {ms 60000 limit 1000000}}]
  (let [out (File/createTempFile "machine" ".out") err (File/createTempFile "machine" ".err")]
    (try
      (let [p (-> (ProcessBuilder. ^java.util.List (mapv str argv)) (.redirectOutput out) (.redirectError err) .start)
            _ (try (with-open [o (.getOutputStream p)] (when in (io/copy in o))) (catch java.io.IOException _))
            done? (.waitFor p ms TimeUnit/MILLISECONDS)]
        (when-not done? (.destroyForcibly p) (.waitFor p))
        (let [read (fn [f] (with-open [s (io/input-stream f)] (read-limited s limit)))
              o (read out) e (read err)]
          {:exit (.exitValue p) :out (:text o) :err (:text e) :cut? (or (:cut? o) (:cut? e)) :timeout? (not done?)}))
      (finally (.delete out) (.delete err)))))

(defn- runsc [{:keys [runsc state flags]} & args]
  (into (into [runsc "--root" (str state) "--network=none" "--overlay2=root:memory" "--directfs=false"
               "--host-uds=none"] flags) args))

(defn- runsc! [rt what opts & args]
  (let [r (run-process (apply runsc rt args) opts)]
    (when (or (:timeout? r) (not (zero? (:exit r))))
      (throw (ex-info (str "gVisor could not " what ": " (str/trim (subs (:err r) (max 0 (- (count (:err r)) 600)))))
                      {:type ::runtime :what what :timeout? (:timeout? r)})))
    r))

(defn- remove-sandbox! [rt id]
  (run-process (runsc rt "delete" "-force" id) {:ms 30000}))

(defn- sandboxes [rt]
  (->> (:out (runsc! rt "list sandboxes" {} "list" "-quiet")) str/split-lines (remove str/blank?)))

(defn open-runtime
  "A runtime that keeps its machines under `:store`. `:runsc` is the path of the program,
   `:flags` go to every call of it. `:incremental?` saves only memory that a step used; it
   needs a gVisor with `restore -on-demand` and `checkpoint -incremental`. What an earlier process left unfinished is removed.
   One runtime per store at a time."
  [{:keys [store] :as opts}]
  (let [store (io/file store) machines (io/file store "machines") work (io/file store "work") state (io/file store "state")]
    (run! #(.mkdirs ^File %) [machines work state])
    (let [channel (.getChannel (java.io.RandomAccessFile. (io/file store "lock") "rw"))
          lock (try (.tryLock channel) (catch java.nio.channels.OverlappingFileLockException _ nil))]
      (when-not lock (.close channel) (throw (ex-info "Another runtime uses this store" {:type ::in-use :store (str store)})))
      (let [rt (assoc opts :machines machines :work work :state state :channel channel)
            version (first (str/split-lines (:out (run-process [(:runsc opts) "--version"] {}))))]
        (run! #(remove-sandbox! rt %) (sandboxes rt))
        (run! delete-tree! (.listFiles work))
        (assoc rt :version version)))))

(defn close-runtime! [rt]
  (run! #(remove-sandbox! rt %) (sandboxes rt))
  (.close ^java.nio.channels.FileChannel (:channel rt)))

(defn- bundle-spec [{:keys [rootfs command env mounts cwd uid gid] :or {cwd "/" uid 65534 gid 65534}}]
  {:ociVersion "1.0.0"
   :process {:user {:uid uid :gid gid} :args command :cwd cwd :noNewPrivileges true
             :env (into ["PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"] (map (fn [[k v]] (str k "=" v))) env)
             :capabilities (zipmap [:bounding :effective :permitted :inheritable :ambient] (repeat []))}
   :root {:path (str rootfs) :readonly false}
   :hostname "machine"
   :mounts (into [{:destination "/proc" :type "proc" :source "proc"}
                  {:destination "/dev" :type "tmpfs" :source "tmpfs"}
                  {:destination "/tmp" :type "tmpfs" :source "tmpfs" :options ["mode=1777"]}]
                 (map (fn [[host guest]] {:destination guest :type "bind" :source host :options ["rbind" "ro"]})) mounts)
   :linux {:namespaces (mapv #(hash-map :type %) ["pid" "network" "ipc" "uts" "mount"])}})

(defn- machine-dir ^File [rt {:keys [id]}] (io/file (:machines rt) id))

(defn- sizes [^File dir] (into {} (map (fn [^File f] [(.getName f) (.length f)])) (.listFiles (io/file dir "image"))))

(def ^:private max-bases
  "A machine that would need more files of earlier ones is saved in full."
  32)

(defn- link! [^File from ^File to]
  (Files/createLink (.toPath to) (.toPath from)))

(defn- bases [^File dir] (take-while #(.exists ^File %) (map #(io/file dir "image" (str "base_" % ".img")) (range))))

(defn- link-bases!
  "Give the machine in `part` the files of `parent` that its memory refers to. They are
   links, so either machine can be discarded."
  [parent part]
  (let [files (vec (bases parent))]
    (doseq [^File f files] (link! f (io/file part "image" (.getName f))))
    (link! (io/file parent "image" "pages.img") (io/file part "image" (str "base_" (count files) ".img")))))

(defn- freeze!
  "Freeze the sandbox `id` as a machine, which ends it unless `:running?`. The machine
   exists once its directory has its name, so an interrupted freeze leaves none."
  [rt id ^File bundle about {:keys [ms ^File parent running?] :or {ms 120000}}]
  (let [incremental? (and (:incremental? rt) parent (< (count (bases parent)) max-bases))
        part (io/file (:work rt) (str id ".part")) new (str (random-uuid))]
    (.mkdirs part)
    (try
      (apply runsc! rt "freeze the machine" {:ms ms}
             (concat ["checkpoint"] (when incremental? ["-incremental"]) (when running? ["-leave-running"])
                     ["-image-path" (io/file part "image") id]))
      (when incremental? (link-bases! parent part))
      (io/copy (io/file bundle "config.json") (io/file part "config.json"))
      (spit (io/file part "machine.edn") (pr-str (assoc about :id new :version (:version rt) :files (sizes part))))
      (when-not running? (run-process ["sync" "-f" (str part)] {}))
      (Files/move (.toPath part) (.toPath (io/file (:machines rt) new)) (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))
      {:id new}
      (finally (delete-tree! part)))))

(defn- exec [rt id {:keys [command in ms limit env]}]
  (run-process (apply runsc rt "exec" (concat (mapcat (fn [[k v]] ["-env" (str k "=" v)]) env) [id] command))
               {:ms (or ms 60000) :in in :limit (or limit 1000000)}))

(defn- with-sandbox [rt f]
  (let [id (str "s" (random-uuid)) bundle (io/file (:work rt) id)]
    (.mkdirs bundle)
    (try (f id bundle)
         (finally (remove-sandbox! rt id) (delete-tree! bundle)))))

(defn boot!
  "Start `:command` from the files of `:rootfs` and freeze it once `:ready`, a command,
   succeeds. `:mounts` are read-only {host guest}; they must stay as they are for as long as
   the machine or one made from it is used. `:reseed` is the command that gives the programs
   in it a new seed; it gets SEED in its environment."
  [rt {:keys [ready reseed ms] :or {ms 120000} :as opts}]
  (with-sandbox rt
    (fn [id bundle]
      (spit (io/file bundle "config.json") (json/write-str (bundle-spec opts)))
      (runsc! rt "start the machine" {:ms ms} "run" "-detach" "-bundle" bundle id)
      (let [until (+ (System/currentTimeMillis) ms)]
        (while (and ready (not (zero? (:exit (exec rt id {:command ready :ms 10000})))))
          (when (< until (System/currentTimeMillis))
            (throw (ex-info "The machine did not become ready" {:type ::not-ready})))
          (Thread/sleep 100)))
      (freeze! rt id bundle {:reseed reseed} {}))))

(defn about [rt machine]
  (let [f (io/file (machine-dir rt machine) "machine.edn")]
    (when (.exists f) (read-string (slurp f)))))

(defn- check! [rt machine]
  (let [{:keys [version files] :as a} (about rt machine)]
    (when-not a (throw (ex-info "There is no such machine" {:type ::unknown :machine machine})))
    (when-not (= version (:version rt))
      (throw (ex-info "This machine was frozen by another version of gVisor" {:type ::version :frozen version :now (:version rt)})))
    (when-not (= files (sizes (machine-dir rt machine)))
      (throw (ex-info "The files of this machine are damaged" {:type ::damaged :machine machine})))
    a))

(defn step
  "Run `:command` in a copy of the frozen `machine`: {:exit :out :err :cut? :machine}, where
   `:machine` is what the command left, frozen. A command that fails is a result like any
   other. One that takes longer than `:ms`, or a runtime that fails, throws; `machine` stays
   as it is in any case.

   `:seed` is required, because copies of one machine otherwise all draw the same random
   numbers: an integer, or `:same` to continue them."
  [rt machine {:keys [seed keep?] :or {keep? true} :as opts}]
  (when-not (or (= :same seed) (integer? seed))
    (throw (ex-info "A step needs a :seed, an integer or :same" {:type ::seed})))
  (let [{:keys [reseed]} (check! rt machine) dir (machine-dir rt machine)]
    (when (and (integer? seed) (not reseed))
      (throw (ex-info "This machine has no way to take a new seed" {:type ::seed})))
    (with-sandbox rt
      (fn [id bundle]
        (io/copy (io/file dir "config.json") (io/file bundle "config.json"))
        (apply runsc! rt "continue the machine" {:ms 120000}
               (concat ["restore" "-detach"] (when (:incremental? rt) ["-on-demand"])
                       ["-bundle" bundle "-image-path" (io/file dir "image") id]))
        (when (integer? seed)
          (let [r (exec rt id {:command reseed :env {"SEED" seed}})]
            (when-not (zero? (:exit r)) (throw (ex-info "The machine did not take its seed" {:type ::seed :err (:err r)})))))
        (let [r (exec rt id opts)]
          (when (:timeout? r) (throw (ex-info "The command took too long" {:type ::timeout :out (:out r)})))
          (cond-> (dissoc r :timeout?)
            keep? (assoc :machine (freeze! rt id bundle {:reseed reseed :parent (:id machine)} {:parent dir}))))))))

(defn machines [rt] (into #{} (map (fn [^File f] {:id (.getName f)})) (.listFiles ^File (:machines rt))))

(defn discard!
  "Remove a machine. Machines made from it stay."
  [rt machine]
  (let [dir (machine-dir rt machine) gone (io/file (:work rt) (str (:id machine) ".gone"))]
    (when (.exists dir)
      (Files/move (.toPath dir) (.toPath gone) (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))
      (delete-tree! gone))
    nil))


;; Live sandboxes: what `machines.effects` keeps between the effects of a program.

(defn- with-channel
  "Call `(f in out)` with two named pipes in `bundle` for the stdin and stdout of a sandbox.
   {:in :out}, our ends. `:out` ends when the sandbox does."
  [^File bundle f]
  (let [in (io/file bundle "in") out (io/file bundle "out")
        {:keys [exit err]} (run-process ["mkfifo" (str in) (str out)] {})]
    (when-not (zero? exit) (throw (ex-info (str "No pipes: " err) {:type ::runtime})))
    ;; opened for both directions first, so that no single end blocks
    (with-open [_ (java.io.RandomAccessFile. in "rw") _ (java.io.RandomAccessFile. out "rw")]
      (let [ours {:in (java.io.FileOutputStream. in) :out (java.io.FileInputStream. out)}]
        (try (f in out) ours
             (catch Throwable e (run! #(.close ^java.io.Closeable %) (vals ours)) (throw e)))))))

(defn end!
  "End a live sandbox."
  [rt {:keys [id bundle in out]}]
  (remove-sandbox! rt id)
  (doseq [^java.io.Closeable c [in out]] (try (.close c) (catch java.io.IOException _)))
  (delete-tree! bundle))

(defn- live! [rt what bundle-config about parent args]
  (let [id (str "s" (random-uuid)) bundle (io/file (:work rt) id) log (io/file bundle "log")]
    (.mkdirs bundle)
    (try
      (spit (io/file bundle "config.json") bundle-config)
      ;; links to the memory it starts from: `parent` may be discarded before this is frozen
      (when parent
        (.mkdirs (io/file bundle "parent" "image"))
        (doseq [^File f (cons (io/file parent "image" "pages.img") (bases parent))]
          (link! f (io/file bundle "parent" "image" (.getName f)))))
      (let [channel (with-channel bundle
                      (fn [in out]
                        (let [argv (apply runsc (update rt :flags #(into ["--log" (str log)] %)) (concat args ["-detach" "-bundle" bundle id]))
                              p (-> (ProcessBuilder. ^java.util.List (mapv str argv)) (.redirectInput ^File in) (.redirectOutput ^File out)
                                    (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD) .start)]
                          (when-not (.waitFor p 120000 TimeUnit/MILLISECONDS) (.destroyForcibly p) (.waitFor p))
                          (when-not (zero? (.exitValue p))
                            (throw (ex-info (str "gVisor could not " what ": " (when (.exists log) (str/trim (slurp log)))) {:type ::runtime :what what}))))))]
        (merge channel {:id id :bundle bundle :about about :parent (when parent (io/file bundle "parent"))}))
      (catch Throwable e (remove-sandbox! rt id) (delete-tree! bundle) (throw e)))))

(defn start-live!
  "Start `:command`, see `boot!`, and keep the sandbox running. We hold its stdin and stdout."
  [rt opts]
  (live! rt "start the machine" (json/write-str (bundle-spec opts)) {:reseed (:reseed opts)} nil ["run"]))

(defn continue-live!
  "A running copy of the frozen `machine`."
  [rt machine]
  (let [{:keys [reseed]} (check! rt machine) dir (machine-dir rt machine)]
    (live! rt "continue the machine" (slurp (io/file dir "config.json")) {:reseed reseed :parent (:id machine)}
           (when (:incremental? rt) dir)
           (concat ["restore" "-image-path" (io/file dir "image")] (when (:incremental? rt) ["-on-demand"])))))

(defn freeze-live!
  "The live sandbox as a machine. The sandbox runs on."
  [rt {:keys [id bundle about parent]}]
  (freeze! rt id bundle about {:parent parent :running? true}))
