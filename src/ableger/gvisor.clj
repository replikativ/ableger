(ns ableger.gvisor
  "Frozen machines as values, on unmodified gVisor.

   A frozen machine is a directory with the memory, processes and files of a sandbox
   at one moment. It never changes. `step` restores it into a sandbox of its own, runs
   one command, freezes the result as a new machine and removes the sandbox. So no
   sandbox runs between steps, a failed step leaves nothing behind, and a step can be
   repeated from the same machine.

   Machines have no network. What a command sends to the outside is its output, and what it says to
   the Unix sockets that it was given, where a runtime has `:sockets?`.

   With a `:cgroup`, sandboxes belong to accounts. The sandboxes of an account share its
   memory limit. When they reach it, the one that holds most is ended as a whole, and what
   it was copied from stays.

   `save!` keeps a machine under a name for a later process; `load!` gives it back."
  (:refer-clojure :exclude [bases])
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]
           [java.nio.channels FileChannel]
           [java.nio.file CopyOption Files FileVisitResult LinkOption OpenOption SimpleFileVisitor StandardCopyOption StandardOpenOption]
           [java.nio.file.attribute BasicFileAttributes PosixFilePermissions]
           [java.security MessageDigest]
           [java.util HexFormat]
           [java.util.concurrent TimeUnit]))

(defn- delete-tree! [^File f]
  (when (Files/isDirectory (.toPath f) (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
    (run! delete-tree! (.listFiles f)))
  (Files/deleteIfExists (.toPath f)))

(defn- rename! [^File from ^File to]
  (Files/move (.toPath from) (.toPath to) (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE])))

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
   to files, because a sandbox may keep the pipes of the command that started it. `:check` is called
   every second and at the end with the bytes of output so far, and throws when there is enough."
  [argv {:keys [ms limit in check] :or {ms 60000 limit 1000000}}]
  (let [out (File/createTempFile "machine" ".out") err (File/createTempFile "machine" ".err")]
    (try
      (let [p (-> (ProcessBuilder. ^java.util.List (mapv str argv)) (.redirectOutput out) (.redirectError err) .start)
            _ (try (with-open [o (.getOutputStream p)] (when in (io/copy in o))) (catch java.io.IOException _))
            done? (try
                    (if-not check
                      (.waitFor p ms TimeUnit/MILLISECONDS)
                      (loop [left (long ms)]
                        (let [done? (.waitFor p (min left 1000) TimeUnit/MILLISECONDS)]
                          ;; also at the end: much is written in a second
                          (check (+ (.length out) (.length err)))
                          (cond done? true (< 1000 left) (recur (- left 1000)) :else false))))
                    (catch Throwable t (.destroyForcibly p) (throw t)))]
        (when-not done? (.destroyForcibly p) (.waitFor p))
        (let [read (fn [f] (with-open [s (io/input-stream f)] (read-limited s limit)))
              o (read out) e (read err)]
          {:exit (.exitValue p) :out (:text o) :err (:text e) :cut? (or (:cut? o) (:cut? e)) :timeout? (not done?)}))
      (finally (.delete out) (.delete err)))))

(defn- runsc [{:keys [runsc state flags sockets]} & args]
  (into (into [runsc "--root" (str state) "--network=none" "--overlay2=root:memory" "--directfs=false"
               (if sockets "--host-uds=open" "--host-uds=none")] flags) args))

(defn- check-run [what r]
  (when (or (:timeout? r) (not (zero? (:exit r))))
    (throw (ex-info (str "gVisor could not " what ": " (str/trim (subs (:err r) (max 0 (- (count (:err r)) 600)))))
                    {:type ::runtime :what what :timeout? (:timeout? r)})))
  r)

(defn- runsc! [rt what opts & args]
  (check-run what (run-process (apply runsc rt args) opts)))

;; Accounts: a control group for each under the `:cgroup` of the runtime, and in it one for
;; each sandbox. The limit is the outer one's, so it holds for all of them together.
;; The kernel keeps it, but may end several sandboxes where one is enough: it goes on to the
;; next before the memory of the first is free. So it slows them down shortly before the limit
;; (`memory.high`), and there `relieve!` ends one after the other.

(defn- group ^File [{:keys [cgroup]} account]
  (when-not cgroup (throw (ex-info "This runtime has no :cgroup, so it cannot limit an account" {:type ::no-accounts})))
  (when-not (re-matches #"[A-Za-z0-9_-]{1,100}" (str account))
    (throw (ex-info "The name of an account has letters, digits, _ and -" {:type ::account :account account})))
  (io/file cgroup (str "a-" account)))

(defn- value [^File group file]
  (let [f (io/file group file)] (when (.exists f) (let [s (str/trim (slurp f))] (when-not (= "max" s) (parse-long s))))))

(def ^:private margin "How far below its limit an account is relieved, at most." (* 16 1024 1024))

(defn- write-limit! [g memory]
  (let [high (when memory (- memory (min margin (quot memory 16)))) end (+ (System/nanoTime) 5000000000)]
    (spit (io/file g "memory.swap.max") (if memory "0" "max"))
    (spit (io/file g "memory.high") (str (or high "max")))
    ;; a lower limit: leave `relieve!` some time to end only as many as it takes
    (while (and high (<= high (or (value g "memory.current") 0)) (< (System/nanoTime) end)) (Thread/sleep 10))
    (spit (io/file g "memory.max") (str (or memory "max")))))

(defn- relieve!
  "When the account with the control group `g` is about to be full, end the sandbox in it that holds most.
   While one that was ended is not gone, nothing else happens."
  [{:keys [groups ended]} ^File g]
  (let [full? #(when-let [high (value g "memory.high")]
                 (let [over (- (or (value g "memory.current") 0) high)] (when (<= 0 over) over)))
        leaving? (fn [[id ^File sandbox]]
                   (and (@ended id) (.exists sandbox) (str/includes? (slurp (io/file sandbox "cgroup.events")) "populated 1")))]
    (when-let [over (full?)]
      (let [mine (filter #(= g (.getParentFile ^File (val %))) @groups)]
        (when-not (some leaving? mine)
          ;; files that the kernel only keeps for speed can go first; it refuses when there are not enough
          (try (spit (io/file g "memory.reclaim") (str (+ over 1048576))) (catch java.io.IOException _))
          (when (full?)
            (when-let [[id sandbox] (->> mine (remove #(@ended (key %))) (sort-by #(- (or (value (val %) "memory.current") 0))) first)]
              (swap! ended conj id)
              (spit (io/file sandbox "cgroup.kill") "1"))))))))

(defn- account-of [^File g] (subs (.getName g) 2))

(defn- held-by [^File g]
  (let [stat (io/file g "memory.stat")
        spare (or (when (.exists stat) (some-> (re-find #"(?m)^inactive_file (\d+)" (slurp stat)) second parse-long)) 0)]
    (max 0 (- (or (value g "memory.current") 0) spare))))

(defn- watch-accounts!
  "Relieve full accounts for as long as the runtime is open, and add up what all of them hold."
  [{:keys [groups spent ^FileChannel channel] :as rt}]
  (doto (Thread. ^Runnable (fn []
                             (loop [last (System/nanoTime)]
                               (when (.isOpen channel)
                                 (let [now (System/nanoTime) seconds (/ (- now last) 1e9) add? (<= 0.5 seconds)]
                                   (doseq [^File g (distinct (map #(.getParentFile ^File %) (vals @groups)))]
                                     ;; groups come and go meanwhile
                                     (try (relieve! rt g)
                                          (when add?
                                            (let [held (held-by g)]
                                              (swap! spent update-in [(account-of g) :byte-seconds] (fnil + 0.0) (* held seconds))))
                                          (catch java.io.IOException _)))
                                   (Thread/sleep 50)
                                   (recur (if add? now last))))))
                 "ableger-accounts")
    (.setDaemon true) .start))

(defn- partition-pool [{:keys [account-slots account-memory account-cpus cgroup] :as opts}]
  (if-not (contains? opts :account-slots)
    opts
    (let [bytes (when cgroup (value (io/file cgroup) "memory.max"))
          pages (when (and bytes (pos-int? account-slots)) (quot (quot bytes 65536) account-slots))]
      ;; Round down even on machines with 64 KiB pages.
      (when-not (and pages (pos? pages))
        (throw (ex-info "Account slots need a positive count and a finite memory.max" {:type ::pool})))
      (let [ceiling (* pages 65536)
            cpu (io/file cgroup "cpu.max")
            [quota period] (when (.exists cpu) (map parse-long (str/split (str/trim (slurp cpu)) #"\s+")))
            share (when quota (/ quota period account-slots))]
        (when (and share (< share 1/100))
          (throw (ex-info "Each slot needs at least 10 millicpus" {:type ::pool})))
        (cond-> (assoc opts :account-ceiling ceiling :account-memory (min ceiling (or account-memory ceiling)))
          share (assoc :account-cpus (min share (or account-cpus share))))))))

(defn- open-group! ^File [{:keys [account-memory account-cpus groups] :as rt} account]
  (let [g (group rt account)]
    (locking groups
      (when (.mkdirs g)
        (try
          (when account-cpus (spit (io/file g "cpu.max") (str (long (* 100000 account-cpus)) " 100000")))
          (spit (io/file g "cgroup.subtree_control") "+memory")
          (write-limit! g account-memory)
          (catch Throwable e (.delete g) (throw e)))))
    g))

(defn account? [rt account] (.exists (group rt account)))

(defn limit!
  "Let the sandboxes of `account` hold at most `memory` bytes together, nil for the runtime's
   `:account-memory`. It holds at once for those that run. When they already hold more, those
   that hold most are ended, one after the other."
  [{:keys [account-memory] :as rt} account memory]
  (let [limit (or memory account-memory)]
    (write-limit! (open-group! rt account) (if-let [cap (:account-ceiling rt)] (min cap limit) limit)))
  nil)

(defn- cpu-of
  "Microseconds of processor time that the sandboxes under `g` had since it exists, also those that ended."
  [^File g]
  (let [f (io/file g "cpu.stat")]
    (or (when (.exists f) (some-> (re-find #"(?m)^usage_usec (\d+)" (slurp f)) second parse-long)) 0)))

(defn spent
  "What each account used since the runtime was opened, by name. Both only grow, also when an account is
   closed and opened again:

     :cpu-us        microseconds of processor time
     :byte-seconds  memory that its sandboxes held, times how long, measured about twice a second"
  [{:keys [cgroup] :as rt}]
  ;; not while an account closes, which moves its time from the kernel's count to ours
  (locking (:spent rt)
    (let [open (into {} (for [^File g (.listFiles (io/file cgroup)) :when (str/starts-with? (.getName g) "a-")]
                          [(account-of g) {:cpu-us (try (cpu-of g) (catch java.io.IOException _ 0))}]))]
      (update-vals (merge-with (partial merge-with +) open @(:spent rt))
                   #(-> (merge {:cpu-us 0 :byte-seconds 0} %) (update :byte-seconds long))))))

(defn usage
  "What the sandboxes of `account` hold now, in bytes: {:held :limit}, no `:limit` when there is none.
   Files that the kernel keeps only for speed, and drops when memory is needed, do not count."
  [rt account]
  (let [g (group rt account) limit (value g "memory.max")]
    (cond-> {:held (held-by g)} limit (assoc :limit limit))))

(defn- remove-group! [^File g]
  (when (.exists g)
    (spit (io/file g "cgroup.kill") "1")
    ;; the kernel refuses while a killed process is not gone
    (loop [n 0] (when-not (or (.delete g) (not (.exists g)) (< 500 n)) (Thread/sleep 10) (recur (inc n))))))

(defn close-account!
  "End the sandboxes of `account` and forget its limit."
  [rt account]
  (let [g (group rt account)]
    (run! remove-group! (filter #(.isDirectory ^File %) (.listFiles g)))
    (when (.exists g)
      (locking (:spent rt)
        (let [cpu (cpu-of g)]
          (remove-group! g)
          (swap! (:spent rt) update-in [(str account) :cpu-us] (fnil + 0) cpu))))))

(defn- full
  "The error of a sandbox that its account had no memory for: before it stood, or `running?`."
  [rt account running?]
  (ex-info (if running? "The machine was ended: its account may not hold more memory" "The account has no memory left for a machine")
           (merge {:type (if running? ::memory ::no-room) :account account} (usage rt account))))

(defn- resident-accounts [groups]
  ;; close-account! can delete a child before its owner collects the exit.
  (set (for [^File child (vals groups) :when (.exists child)]
         (.getParentFile child))))

(defn pool-status
  "Occupancy and refused admissions since open, or nil for an unpartitioned pool.
   A sample observes the same child groups as admission, without holding its lock."
  [{:keys [account-slots groups pool-refusals]}]
  (when account-slots
    {:slots account-slots :occupied (count (resident-accounts @groups))
     :refusals @pool-refusals}))

(defn- join-group
  "`argv`, to start in a control group of its own that belongs to `account`."
  [{:keys [groups] :as rt} id account argv]
  (when (and (:account-slots rt) (not account))
    (throw (ex-info "This pool requires an account" {:type ::account})))
  (if-not account
    argv
    (let [parent (open-group! rt account)
          g (io/file parent id)]
      ;; Claim before launch. Forks share the same parent and its kernel limits.
      (locking groups
        (when-let [slots (:account-slots rt)]
          (let [live (resident-accounts @groups)
                limit (value parent "memory.max")]
            (when-not (and limit (<= limit (:account-ceiling rt)))
              (throw (ex-info "Missing account memory limit" {:type ::pool})))
            (when (and (not (contains? live parent)) (>= (count live) slots))
              (swap! (:pool-refusals rt) inc)
              (throw (ex-info "All account slots are occupied" {:type ::pool-busy})))))
        (when-not (.mkdir g) (throw (full rt account false)))
        (swap! groups assoc id g))
      (spit (io/file g "memory.oom.group") "1")
      (into ["sh" "-c" "echo $$ > \"$0\" && exec \"$@\"" (str (io/file g "cgroup.procs"))] argv))))

(defn killed?
  "Whether the sandbox `id` was ended because its account was full, or closed."
  [{:keys [groups ended]} id]
  (when-let [^File g (get @groups id)]
    (let [f (io/file g "memory.events")]
      (or (contains? @ended id) (not (.exists g)) (boolean (and (.exists f) (re-find #"(?m)^oom_kill [1-9]" (slurp f))))))))

(defn running?
  "Whether the sandbox `id` is still there. One can end by itself, for example when the computer ends it."
  [rt id]
  (let [{:keys [exit out]} (run-process (runsc rt "state" id) {:ms 30000})]
    (and (= 0 exit) (= "running" (get (json/read-str out) "status")))))

(defn- remove-sandbox! [{:keys [groups ended] :as rt} id]
  (run-process (runsc rt "delete" "-force" id) {:ms 30000})
  (when-let [g (and groups (get @groups id))]
    (remove-group! g)
    (when-not (.exists ^File g) (swap! groups dissoc id))
    (swap! ended disj id)))

(defn- sandboxes [rt]
  (->> (:out (runsc! rt "list sandboxes" {} "list" "-quiet")) str/split-lines (remove str/blank?)))

(defn- finish-saving!
  "A crash between the two renames of `save!` leaves the new machine beside its place."
  [^File saved]
  (doseq [^File f (.listFiles saved) :when (str/ends-with? (.getName f) ".new")]
    (let [place (io/file saved (str/replace (.getName f) #"\.new$" ""))]
      (delete-tree! place) (rename! f place))))

(defn open-runtime
  "A runtime that keeps its machines under `:store`. `:runsc` is the path of the program,
   `:flags` go to every call of it. `:incremental?` saves only memory that a step used; it
   needs a gVisor with `restore -on-demand` and `checkpoint -incremental -rebase`. `:cgroup` is a directory of
   the kernel's control groups (version 2) that belongs to this runtime alone and has the memory controller;
   it allows accounts, see `limit!`. `:account-memory` is the limit of an account that got none,
   in bytes; without it there is none. `:account-cpus` is how many processors the sandboxes of an account
   may use together, which needs the cpu controller. `:account-disk` is what the machines of an account may take
   on disk, see `disk`. `:disk-reserve` is how many bytes stay free on the disk of the store, whoever asks. With `:sockets?`, machines find sockets of the host, see `socket-dir`. What an earlier process left unfinished is removed.
   Optional :account-slots bounds concurrently resident accounts. Each account gets at most
   one equal share of memory.max and, if finite, cpu.max, even after limit!. A new account
   gets ::pool-busy until another releases its last sandbox. One runtime per store at a time."
  [{:keys [store cgroup] :as opts}]
  (let [opts (partition-pool opts)
        store (io/file store) machines (io/file store "machines") saved (io/file store "saved") work (io/file store "work") state (io/file store "state")
        sockets (when (:sockets? opts) (io/file store "net"))]
    (run! #(.mkdirs ^File %) (cond-> [machines saved work state] sockets (conj sockets)))
    (when sockets (Files/setPosixFilePermissions (.toPath sockets) (PosixFilePermissions/fromString "rwx------")))
    (let [channel (.getChannel (java.io.RandomAccessFile. (io/file store "lock") "rw"))
          lock (try (.tryLock channel) (catch java.nio.channels.OverlappingFileLockException _ nil))]
      (when-not lock (.close channel) (throw (ex-info "Another runtime uses this store" {:type ::in-use :store (str store)})))
      (let [rt (assoc opts :machines machines :saved saved :work work :state state :sockets sockets :channel channel :groups (atom {}) :pool-refusals (atom 0) :ended (atom #{}) :spent (atom {}) :disk-limits (atom {}) :reserved (atom {}))
            version (first (str/split-lines (:out (run-process [(:runsc opts) "--version"] {}))))]
        (run! #(remove-sandbox! rt %) (sandboxes rt))
        (run! delete-tree! (concat (.listFiles work) (when sockets (.listFiles sockets))))
        (finish-saving! saved)
        (when cgroup
          (doseq [^File g (.listFiles (io/file cgroup)) :when (str/starts-with? (.getName g) "a-")]
            (close-account! rt (subs (.getName g) 2)))
          ;; what an earlier process used is not this one's
          (reset! (:spent rt) {})
          (spit (io/file cgroup "cgroup.subtree_control") (if (:account-cpus opts) "+memory +cpu" "+memory"))
          (watch-accounts! rt))
        (assoc rt :version version)))))

(defn close-runtime! [rt]
  (run! #(remove-sandbox! rt %) (sandboxes rt))
  (.close ^java.nio.channels.FileChannel (:channel rt)))

(defn- bind [options [host guest]] {:destination guest :type "bind" :source (str host) :options (into ["rbind"] options)})

(defn- bundle-spec [{:keys [rootfs command env mounts writes cwd uid gid] :or {cwd "/" uid 65534 gid 65534}}]
  {:ociVersion "1.0.0"
   :process {:user {:uid uid :gid gid} :args command :cwd cwd :noNewPrivileges true
             :env (into ["PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"] (map (fn [[k v]] (str k "=" v))) env)
             :capabilities (zipmap [:bounding :effective :permitted :inheritable :ambient] (repeat []))}
   :root {:path (str rootfs) :readonly false}
   :hostname "machine"
   :mounts (into [{:destination "/proc" :type "proc" :source "proc"}
                  {:destination "/dev" :type "tmpfs" :source "tmpfs"}
                  {:destination "/tmp" :type "tmpfs" :source "tmpfs" :options ["mode=1777"]}]
                 (concat (map #(bind ["ro"] %) mounts) (map #(bind ["rw"] %) writes)))
   :linux {:namespaces (mapv #(hash-map :type %) ["pid" "network" "ipc" "uts" "mount"])}})

(defn- mount-points!
  "Make the directories of `spec` that something is mounted at. gVisor makes those that are missing too, in the root
   itself, but as this process makes files: other machines with that root may then not enter them. Answers `spec`."
  [{:keys [mounts root] :as spec}]
  (when-not (= "/" (:path root))
    (doseq [{:keys [type source destination]} mounts
            :when (or (not= "bind" type) (.isDirectory (io/file source)))]
      ;; below real directories of the root only: a link in it may lead anywhere on this host
      (reduce (fn [^File above name]
                (let [d (io/file above name)]
                  (cond (Files/isSymbolicLink (.toPath d)) (reduced nil)
                        (.isDirectory d) d
                        (.mkdir d) (doto d (.setReadable true false) (.setExecutable true false))
                        (.isDirectory d) d
                        :else (reduced nil))))
              (io/file (:path root)) (remove str/blank? (str/split destination #"/")))))
  spec)

(def sockets-at "Where machines find their sockets." "/network")

(defn socket-dir
  "The directory with the Unix sockets that machines see at `sockets-at` and can connect to. Whoever listens
   there decides what they reach. `name` is an account, or what `boot!`, `step` or `start-live!` got as `:network`,
   for sockets that not all machines of the account shall see. It does not belong to the machine: one that goes on
   for another account or with another `:network` finds the sockets of that. A connection ends in every copy
   of a machine, and the sandbox that was frozen while it ran on keeps its own."
  ^File [{:keys [sockets]} name]
  (when-not sockets (throw (ex-info "This runtime has no :sockets?" {:type ::no-sockets})))
  ;; the path of a socket has 107 bytes at most
  (let [name (subs (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes (str name) "UTF-8"))) 0 16)]
    (doto (io/file sockets name) .mkdirs (.setReadable true false) (.setExecutable true false))))

(defn- for-account
  "`spec` for a sandbox of `account`: programs in it see the limit as the size of the machine, and the sockets of
   `network`, or of the account."
  [{:keys [sockets] :as rt} account network spec]
  (when (and network (not sockets)) (throw (ex-info "This runtime has no :sockets?" {:type ::no-sockets})))
  (let [limit (when account (value (open-group! rt account) "memory.max")) network (or network account)]
    (cond-> (mount-points! spec)
      limit (assoc-in [:linux :resources :memory :limit] limit)
      (and sockets network) (update :mounts #(conj (filterv (comp not #{sockets-at} :destination) %)
                                                   (bind ["ro"] [(socket-dir rt network) sockets-at]))))))

(defn- machine-dir ^File [rt {:keys [id]}] (io/file (:machines rt) id))

(defn- sizes [^File dir] (into {} (map (fn [^File f] [(.getName f) (.length f)])) (.listFiles (io/file dir "image"))))

(def ^:private max-bases
  "A machine that would need more files of earlier ones is saved in full."
  32)

(defn link!
  "Let `to` be the file `from`, which never changes."
  [^File from ^File to]
  (Files/createLink (.toPath to) (.toPath from)))

(defn- bases [^File dir] (take-while #(.exists ^File %) (map #(io/file dir "image" (str "base_" % ".img")) (range))))

(defn- link-bases!
  "Give the machine in `part` the files of `parent` that its memory refers to. They are
   links, so either machine can be discarded."
  [parent part]
  (let [files (vec (bases parent))]
    (doseq [^File f files] (link! f (io/file part "image" (.getName f))))
    (link! (io/file parent "image" "pages.img") (io/file part "image" (str "base_" (count files) ".img")))))

;; Disk: what the files of an account's machines take, each counted once however many machines share it.

(defn- image-files [^File dir] (.listFiles (io/file dir "image")))

(defn- files-of
  "[account files] of every place that keeps files of a machine, of an account that is `wanted?`."
  [{:keys [^File machines ^File saved ^File work groups]} wanted?]
  (concat
   (for [^File dir (concat (.listFiles machines) (.listFiles saved))
         :let [a (try (read-string (slurp (io/file dir "machine.edn"))) (catch java.io.IOException _))] :when (and a (wanted? (:account a)))]
     [(:account a) (image-files dir)])
   ;; the machine that a sandbox continues from may be discarded already
   (for [[id ^File g] @groups :let [account (subs (.getName (.getParentFile g)) 2)] :when (wanted? account)]
     [account (image-files (io/file work id "parent"))])))

(defn- file-size
  "[identity bytes], nil when it is gone by now."
  [^File f]
  (try (let [{:strs [dev ino size]} (Files/readAttributes (.toPath f) "unix:dev,ino,size" ^"[Ljava.nio.file.LinkOption;" (make-array LinkOption 0))]
         [[dev ino] size])
       (catch java.io.IOException _)))

(defn- held-on-disk [rt account]
  (reduce + (vals (into {} (comp (mapcat peek) (keep file-size)) (files-of rt #{account})))))

(defn disk-by-account
  "Bytes that the machines of each account take on disk, by name."
  [rt]
  (update-vals (dissoc (group-by first (files-of rt some?)) nil)
               #(reduce + (vals (into {} (comp (mapcat peek) (keep file-size)) %)))))

(defn limit-disk!
  "Let the machines of `account` take at most `bytes` on disk, nil for the runtime's `:account-disk`."
  [{:keys [disk-limits]} account bytes]
  (swap! disk-limits #(if bytes (assoc % account bytes) (dissoc % account)))
  nil)

(defn disk-limit "In bytes, nil for none." [{:keys [disk-limits account-disk]} account] (get @disk-limits account account-disk))

(defn disk
  "What the machines of `account` take on disk now, in bytes: {:held :limit}. Whoever starts work
   should start no more at the limit. A freeze may pass it by as much as the account may hold in memory, so that what
   runs can be tidied up or put aside, and never by more: then it throws `::no-disk`. From the
   limit on machines are saved in full, which lets go of the memory of earlier ones."
  [rt account]
  (let [limit (disk-limit rt account)]
    (cond-> {:held (held-on-disk rt account)} limit (assoc :limit limit))))

(defn disk-full? [rt account]
  (boolean (when-let [limit (and account (disk-limit rt account))]
             (<= limit (:held (disk rt account))))))

(defn- free [directory] (.getUsableSpace (io/file directory)))

(defn- reserve!
  "Whether `bytes` more for `account` fit, which are then reserved as `id`."
  [{:keys [reserved store disk-reserve] :as rt} id account bytes]
  (locking reserved
    (let [now (vals @reserved) sum #(reduce + 0 (map :bytes %))
          limit (when account (disk-limit rt account))
          most (when limit (when-let [memory (value (group rt account) "memory.max")] (+ limit memory)))]
      (when (and (or (nil? most) (<= (+ (held-on-disk rt account) (sum (filter #(= account (:account %)) now)) bytes) most))
                 (or (nil? disk-reserve) (<= (+ disk-reserve (sum now) bytes) (free store))))
        (swap! reserved assoc id {:account account :bytes bytes})
        true))))

(defn- no-disk [account] (ex-info "There is no room on the disk for this machine" {:type ::no-disk :account account}))

(def ^:private beside-memory "What a machine has on disk beside the memory of its programs, at most." (* 32 1024 1024))

(defn- with-room
  "Call `(f incremental?)`, which freezes the sandbox `id` that continues from the machine in `parent`,
   with room on the disk for all that it can write."
  [{:keys [groups reserved] :as rt} id account ^File parent f]
  (let [part (+ beside-memory (if-let [g (get @groups id)] (held-by g) 0))
        ;; memory that it did not touch yet is only in the files of its parent
        ways (cond-> [[false (+ part (if (and parent (:incremental? rt)) (reduce + (map #(.length ^File %) (image-files parent))) 0))]]
               (and (:incremental? rt) parent (< (count (bases parent)) max-bases)) (conj [true part]))
        ways (if (disk-full? rt account) ways (rseq ways))
        fits #(some (fn [[incremental? bytes]] (when (reserve! rt id account bytes) [incremental?])) ways)
        ;; machines that nobody can reach any more go when the collector finds that out
        [incremental?] (or (fits) (do (System/gc) (Thread/sleep 300) (fits)) (throw (no-disk account)))]
    (try (f incremental?) (finally (swap! reserved dissoc id)))))

(defn- freeze!
  "Freeze the sandbox `id` as a machine, which ends it unless `:running?`. The machine
   exists once its directory has its name, so an interrupted freeze leaves none. See `with-room`."
  [rt id ^File bundle about {:keys [ms ^File parent running? incremental?] :or {ms 120000}}]
  (let [part (io/file (:work rt) (str id ".part")) new (str (random-uuid))]
    (.mkdirs part)
    (try
      (apply runsc! rt "freeze the machine" {:ms ms}
             (concat ["checkpoint"] (when incremental? ["-incremental"]) (when running? ["-leave-running"])
                     (when (and running? (:incremental? rt)) ["-rebase"])
                     ["-image-path" (io/file part "image") id]))
      (when incremental? (link-bases! parent part))
      (io/copy (io/file bundle "config.json") (io/file part "config.json"))
      (spit (io/file part "machine.edn") (pr-str (assoc about :id new :version (:version rt) :files (sizes part))))
      (when-not running? (run-process ["sync" "-f" (str part)] {}))
      (rename! part (io/file (:machines rt) new))
      {:id new}
      (finally (delete-tree! part)))))

(defn- link-parent!
  "Links in `bundle` to the memory of the machine in `dir`, for a sandbox that continues from it:
   the machine may be discarded before the sandbox is frozen."
  [^File bundle dir]
  (.mkdirs (io/file bundle "parent" "image"))
  (doseq [^File f (cons (io/file dir "image" "pages.img") (bases dir))]
    (link! f (io/file bundle "parent" "image" (.getName f)))))

(defn- exec [rt id {:keys [command in ms limit env]}]
  (run-process (apply runsc rt "exec" (concat (mapcat (fn [[k v]] ["-env" (str k "=" v)]) env) [id] command))
               {:ms (or ms 60000) :in in :limit (or limit 1000000)}))

(defn- begin! [rt what id account args]
  (let [r (run-process (join-group rt id account (apply runsc rt args)) {:ms 120000})]
    (when (killed? rt id) (throw (full rt account false)))
    (check-run what r)))

(defn- config-of
  "The configuration of a copy of the machine in `dir`. The limit of its account may have changed."
  [rt dir account network]
  (json/write-str (for-account rt account network (json/read-str (slurp (io/file dir "config.json")) :key-fn keyword))))

(defn- with-sandbox [rt f]
  (let [id (str "s" (random-uuid)) bundle (io/file (:work rt) id)]
    (.mkdirs bundle)
    (try (f id bundle)
         (finally (remove-sandbox! rt id) (delete-tree! bundle)))))

(defn- with-random-seed [rt {:keys [random-seed]}]
  (cond-> rt random-seed (update :flags #(conj (vec %) (str "--random-seed=" random-seed)))))

(defn boot!
  "Start `:command` from the files of `:rootfs` and freeze it once `:ready`, a command,
   succeeds. `:mounts` are read-only {host guest}; they must stay as they are for as long as
   the machine or one made from it is used. `:reseed` is the command that gives the programs
   in it a new seed; it gets SEED in its environment. `:account` pays with memory for the
   sandboxes of this machine and of all that are made from it. `:network` names the sockets that it sees until it
   is frozen, see `socket-dir`; without it they are those of the account.

   `:setup` are commands that you trust, {:command :capabilities}: they run once as root with these
   rights, for example to mount something, before `:ready` is asked. No other program in the machine gets rights.

   With `:random-seed`, a string, all random numbers that programs get from the kernel follow from it, for
   experiments that can be repeated: keys and tokens are no secrets then. It needs our gVisor. Copies draw the
   same numbers until something is written to their /dev/urandom."
  [rt {:keys [ready reseed ms account network setup] :or {ms 120000} :as opts}]
  (with-sandbox rt
    (fn [id bundle]
      (spit (io/file bundle "config.json") (json/write-str (for-account rt account network (bundle-spec opts))))
      (begin! (with-random-seed rt opts) "start the machine" id account ["run" "-detach" "-bundle" bundle id])
      (doseq [{:keys [command capabilities]} setup]
        (let [r (run-process (apply runsc rt "exec" "-user" "0:0" (concat (mapcat #(vector "-cap" %) capabilities) [id] command)) {:ms ms})]
          (when (killed? rt id) (throw (full rt account false)))
          (check-run "set up the machine" r)))
      (let [until (+ (System/currentTimeMillis) ms)]
        (while (and ready (not (zero? (:exit (exec rt id {:command ready :ms 10000})))))
          (when (killed? rt id) (throw (full rt account false)))
          (when (< until (System/currentTimeMillis))
            (throw (ex-info "The machine did not become ready" {:type ::not-ready})))
          (Thread/sleep 100)))
      (with-room rt id account nil (fn [_] (freeze! rt id bundle {:reseed reseed :account account} {}))))))

(defn- tree-size
  "Bytes of the files below `directory`, without following links. What goes meanwhile does not count."
  [directory]
  (let [size (volatile! 0)]
    (Files/walkFileTree (.toPath (io/file directory))
                        (proxy [SimpleFileVisitor] []
                          (visitFile [_ ^BasicFileAttributes a] (vswap! size + (.size a)) FileVisitResult/CONTINUE)
                          (visitFileFailed [_ _] FileVisitResult/CONTINUE)
                          (postVisitDirectory [_ _] FileVisitResult/CONTINUE)))
    @size))

(defn once!
  "Run `:command` in a sandbox that nothing is kept of: {:exit :out :err :cut?}. The options are those of `boot!`
   and `step`; besides, `:writes` are {host guest} that it can write, `:most` bytes at about the most, and
   `:timeout?` says that it took longer than `:ms`. When this returns or throws, the sandbox is gone. It pays with the memory of `:account`, and finds none of its sockets: `:mounts` can have others."
  [rt {:keys [account ms in limit most writes] :or {limit 1000000} :as opts}]
  (with-sandbox rt
    (fn [id bundle]
      (spit (io/file bundle "config.json") (json/write-str (for-account (dissoc rt :sockets) account nil (bundle-spec opts))))
      ;; nothing is frozen and nobody else writes there, so it can use the files of this host directly
      (let [fast (update rt :flags #(into (vec %) ["--directfs=true" "--file-access-mounts=exclusive"]))
            r (run-process (join-group rt id account (apply runsc fast ["run" "-bundle" bundle id])) {:ms (or ms 60000) :in in :limit limit
                                                                                                      :check (fn [output]
                                                                                                               (when (or (< (* 100 limit) output) (and most (< most (reduce + (map tree-size (keys writes))))))
                                                                                                                 (throw (ex-info "The program wrote too much" {:type ::too-much})))
                                                                                                               (when-let [reserve (:disk-reserve rt)]
                                                                                                                 (when (some #(< (free %) reserve) (cons bundle (keys writes))) (throw (no-disk account)))))})]
        (when (killed? rt id) (throw (full rt account false)))
        r))))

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
   numbers: an integer, or `:same` to continue them. `:network` names the sockets that the copy sees, see
   `socket-dir`; it holds for this step only."
  [rt machine {:keys [seed keep? network] :or {keep? true} :as opts}]
  (when-not (or (= :same seed) (integer? seed))
    (throw (ex-info "A step needs a :seed, an integer or :same" {:type ::seed})))
  (let [{:keys [reseed account]} (check! rt machine) dir (machine-dir rt machine)]
    (when (and (integer? seed) (not reseed))
      (throw (ex-info "This machine has no way to take a new seed" {:type ::seed})))
    (with-sandbox rt
      (fn [id bundle]
        (spit (io/file bundle "config.json") (config-of rt dir account network))
        (begin! rt "continue the machine" id account
                (concat ["restore" "-detach"] (when (:incremental? rt) ["-on-demand"])
                        ["-bundle" bundle "-image-path" (io/file dir "image") id]))
        (when (integer? seed)
          (let [r (exec rt id {:command reseed :env {"SEED" seed}})]
            (when-not (zero? (:exit r)) (throw (ex-info "The machine did not take its seed" {:type ::seed :err (:err r)})))))
        (let [r (exec rt id opts)]
          (when (killed? rt id) (throw (full rt account true)))
          (when (:timeout? r) (throw (ex-info "The command took too long" {:type ::timeout :out (:out r)})))
          (cond-> (dissoc r :timeout?)
            keep? (assoc :machine (with-room rt id account dir
                                    #(freeze! rt id bundle {:reseed reseed :account account :parent (:id machine)} {:parent dir :incremental? %})))))))))

(defn machines [rt] (into #{} (map (fn [^File f] {:id (.getName f)})) (.listFiles ^File (:machines rt))))

(defn discard!
  "Remove a machine. Machines made from it stay."
  [rt machine]
  (let [dir (machine-dir rt machine) gone (io/file (:work rt) (str (:id machine) ".gone"))]
    (when (.exists dir)
      (rename! dir gone)
      (delete-tree! gone))
    nil))

;; Saved machines are directories of links to the same files, so saving copies nothing and the machine
;; that was saved can be discarded.

(defn- saved-dir ^File [rt name]
  (when-not (re-matches #"[A-Za-z0-9_-]{1,200}" (str name))
    (throw (ex-info "The name of a saved machine has letters, digits, _ and -" {:type ::name :name name})))
  (io/file (:saved rt) (str name)))

(defn files
  "{path file} of `machine`, all that a copy elsewhere needs beside `about`."
  [rt machine]
  (let [dir (machine-dir rt machine)]
    (into {"config.json" (io/file dir "config.json")} (map (fn [^File f] [(str "image/" (.getName f)) f])) (image-files dir))))

(defn all-files
  "The memory of all machines on this disk."
  [rt]
  (mapcat (comp seq second) (files-of rt (constantly true))))

(defn- link-machine! [^File from ^File to]
  (.mkdirs (io/file to "image"))
  (doseq [^File f (concat (filter #(.isFile ^File %) (.listFiles from)) (image-files from))]
    (link! f (io/file to (str (.relativize (.toPath from) (.toPath f)))))))

(defn- force! [^File f]
  (with-open [c (FileChannel/open (.toPath f) (into-array OpenOption [StandardOpenOption/READ]))] (.force c true)))

(defn- place!
  "Let the directory `part` be what is saved as `name`, on the disk when this returns."
  [{:keys [^File saved work] :as rt} name ^File part]
  (let [place (saved-dir rt name) new (io/file saved (str name ".new")) gone (io/file work (str (random-uuid) ".gone"))]
    (doseq [f (file-seq part)] (force! f))
    (try
      (locking saved
        (delete-tree! new)
        (rename! part new)
        (when (.exists place) (rename! place gone))
        (rename! new place)
        (force! saved))
      (finally (delete-tree! gone)))
    nil))

(defn save!
  "Keep `machine` as `name`, in place of what had this name, with `data` that can be read as EDN.
   When this returns it is on the disk, and a later runtime on this store can `load!` it."
  [rt name machine data]
  (check! rt machine)
  (let [part (io/file (:work rt) (str (random-uuid) ".saving"))]
    (try
      (link-machine! (machine-dir rt machine) part)
      (spit (io/file part "data.edn") (pr-str data))
      (place! rt name part)
      (finally (delete-tree! part)))))

(defn import!
  "Save as `name` a machine that comes from elsewhere, with what `about` said of it there. `write!` gets a
   function from each path of `files` to the place for that file."
  [rt name about data write!]
  (let [part (io/file (:work rt) (str (random-uuid) ".saving"))]
    (try
      (write! #(doto (io/file part %) io/make-parents))
      (spit (io/file part "machine.edn") (pr-str about))
      (spit (io/file part "data.edn") (pr-str data))
      (place! rt name part)
      (finally (delete-tree! part)))))

(defn saved
  "What is saved as `name`: {:machine about, :data what came with it}, or nil."
  [rt name]
  (let [dir (saved-dir rt name)]
    (locking (:saved rt)
      (when (.exists dir)
        {:machine (read-string (slurp (io/file dir "machine.edn"))) :data (read-string (slurp (io/file dir "data.edn")))}))))

(defn copy!
  "A machine of its own like `machine`, which belongs to `account`."
  [rt machine account]
  (let [about (check! rt machine) id (str (random-uuid)) part (io/file (:work rt) (str id ".copy"))]
    (try (link-machine! (machine-dir rt machine) part)
         (Files/delete (.toPath (io/file part "machine.edn")))
         (spit (io/file part "machine.edn") (pr-str (assoc about :id id :account account)))
         (rename! part (io/file (:machines rt) id))
         {:id id}
         (finally (delete-tree! part)))))

(defn load!
  "What is saved as `name`: {:machine :data}, or nil. The machine is one of its own each time,
   so whoever loads it can discard it, and belongs to `:account`, if given. It throws when the machine
   does not fit this runtime."
  [rt name & [{:keys [account]}]]
  (locking (:saved rt)
    (when-let [{:keys [machine data]} (saved rt name)]
      (let [id (str (random-uuid)) part (io/file (:work rt) (str id ".loading"))]
        (try (link-machine! (saved-dir rt name) part)
             (run! #(Files/delete (.toPath (io/file part %))) ["data.edn" "machine.edn"])
             (spit (io/file part "machine.edn") (pr-str (cond-> (assoc machine :id id) account (assoc :account account))))
             (rename! part (io/file (:machines rt) id))
             (finally (delete-tree! part)))
        (try (check! rt {:id id}) (catch Throwable e (discard! rt {:id id}) (throw e)))
        {:machine {:id id} :data data}))))

(defn saved-names [rt] (into #{} (map #(.getName ^File %)) (.listFiles ^File (:saved rt))))

(defn forget!
  "Give up what is saved as `name`."
  [rt name]
  (let [dir (saved-dir rt name) gone (io/file (:work rt) (str (random-uuid) ".gone"))]
    (locking (:saved rt) (when (.exists dir) (rename! dir gone)))
    (delete-tree! gone)
    nil))

;; Live sandboxes: what `ableger.effects` keeps between the effects of a program.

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
      (when parent (link-parent! bundle parent))
      (let [channel (with-channel bundle
                      (fn [in out]
                        (let [argv (join-group rt id (:account about)
                                               (apply runsc (update rt :flags #(into ["--log" (str log)] %)) (concat args ["-detach" "-bundle" bundle id])))
                              p (-> (ProcessBuilder. ^java.util.List (mapv str argv)) (.redirectInput ^File in) (.redirectOutput ^File out)
                                    (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD) .start)]
                          (when-not (.waitFor p 120000 TimeUnit/MILLISECONDS) (.destroyForcibly p) (.waitFor p))
                          (when (killed? rt id) (throw (full rt (:account about) false)))
                          (when-not (zero? (.exitValue p))
                            (throw (ex-info (str "gVisor could not " what ": " (when (.exists log) (str/trim (slurp log)))) {:type ::runtime :what what}))))))]
        (merge channel {:id id :bundle bundle :about about}))
      (catch Throwable e (remove-sandbox! rt id) (delete-tree! bundle) (throw e)))))

(defn start-live!
  "Start `:command`, see `boot!`, and keep the sandbox running. We hold its stdin and stdout."
  [rt {:keys [account network] :as opts}]
  (live! (with-random-seed rt opts) "start the machine" (json/write-str (for-account rt account network (bundle-spec opts))) (select-keys opts [:reseed :account]) nil ["run"]))

(defn continue-live!
  "A running copy of the frozen `machine`."
  [rt machine]
  (let [{:keys [reseed account]} (check! rt machine) dir (machine-dir rt machine)]
    (live! rt "continue the machine" (config-of rt dir account nil) {:reseed reseed :account account :parent (:id machine)}
           (when (:incremental? rt) dir)
           (concat ["restore" "-image-path" (io/file dir "image")] (when (:incremental? rt) ["-on-demand"])))))

(defn restore-stats
  "Cumulative on-demand restore counters for a live sandbox, or nil when
   runsc reports none. Calls runsc once. Compare snapshots around a phase
   of interest. View bytes include aliases and wait times can overlap."
  [rt {:keys [id]}]
  (when-not (and (string? id) (re-matches #"s[0-9a-f-]{36}" id))
    (throw (ex-info "Expected a live sandbox" {:type ::runtime})))
  (let [{:keys [out]} (runsc! rt "read restore counters" {} "events" "--stats" id)]
    (when-let [stats (get-in (json/read-str out) ["data" "restore"])]
      (into {} (for [k [:loaded-bytes :waits :wait-ns :views :view-bytes :revoked-views :revocation-failures]
                     :let [v (get stats (str/replace (name k) "-" "_"))]
                     :when (some? v)]
                 (do (when-not (and (integer? v) (<= 0 v))
                       (throw (ex-info "Invalid restore counter" {:type ::runtime :counter k})))
                     [k v]))))))

(defn freeze-live!
  "The live sandbox as a machine. The sandbox runs on, and the next machine shares the memory
   that does not change until then."
  [rt {:keys [id ^File bundle about in]}]
  (locking in
    (let [parent (io/file bundle "parent") before (io/file bundle "before")]
      (with-room rt id (:account about) (when (.exists parent) parent)
        (fn [incremental?]
          ;; if this fails, it is unknown what the sandbox continues from, and the next machine is saved in full
          (when (.exists parent) (.renameTo parent before))
          (try
            (let [machine (freeze! rt id bundle about {:parent (when (.exists before) before) :running? true :incremental? incremental?})]
              (when (:incremental? rt) (link-parent! bundle (machine-dir rt machine)))
              machine)
            (finally (delete-tree! before))))))))
