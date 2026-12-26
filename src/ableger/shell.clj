(ns ableger.shell
  "A shell's programs in a machine that stays between commands.

   A session is a value: the machine as the last command left it, and what is known of the
   files in it. `run` answers with the next session and leaves the one it was given as it
   was. So a server that one command started is there for the next one, and whoever forks
   a workspace forks its running programs by keeping the session."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [ableger.effects :as effects])
  (:import [java.io File]
           [java.nio.file Files LinkOption OpenOption Path StandardOpenOption]
           [java.nio.file.attribute PosixFilePermission]
           [java.util Base64]))

(def ^:private no-follow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- encode [^bytes bs] (.encodeToString (Base64/getEncoder) bs))
(defn- decode ^bytes [^String s] (.decode (Base64/getDecoder) s))

(defn base!
  "A root for machines in `directory`: the programs of this host, read-only, and nothing
   else of it. {:rootfs :mounts}, for `open`."
  [directory guest]
  (let [root (io/file directory)]
    (doseq [d ["usr" "etc" "proc" "dev" "tmp" "guest" "home"]] (.mkdirs (io/file root d)))
    (doseq [d ["bin" "sbin" "lib" "lib64"] :let [link (.toPath (io/file root d))]
            :when (and (.exists (io/file "/usr" d)) (not (Files/isSymbolicLink link)))]
      (Files/createSymbolicLink link (.toPath (io/file "usr" d)) (make-array java.nio.file.attribute.FileAttribute 0)))
    ;; a project is at any path, and belongs to the user of the machine
    (doseq [^File d [root (io/file root "home")]]
      (.setReadable d true false) (.setExecutable d true false) (.setWritable d true false))
    {:rootfs (str root) :mounts {"/usr" "/usr" "/etc" "/etc" (str guest) "/guest"}}))

(defn open
  "A session with nothing in it. `host` is a `ableger.effects` host, `opts` go to
   `ableger.gvisor/boot!`: at least a `:rootfs` with Python and `:mounts` that have `resources/ableger/guest`
   of this library at /guest."
  [host opts]
  {:k (:k (effects/start host (merge {:command ["python3" "-S" "/guest/shell.py"]
                                      :env {"PYTHONDONTWRITEBYTECODE" 1 "HOME" "/tmp"} :ms 60000} opts)))
   :files {}})

(defn frozen
  "What to keep of `session` for a later process: {:machine :data}, see `ableger.gvisor/save!`."
  [{:keys [k files]}]
  {:machine (effects/machine k) :data {:files (update-vals files (comp vec keys))}})

(defn thaw
  "The session that `frozen` gave, on a machine that nothing else uses."
  [host {:keys [machine data]}]
  ;; the files have other times and places now, so they are compared by content
  {:k (effects/from-machine host machine) :files (update-vals (:files data) #(zipmap % (repeat nil)))})

(defn- signature [^Path path]
  (let [{:strs [size ctime ino isRegularFile]}
        (Files/readAttributes path "unix:size,ctime,ino,isRegularFile" ^"[Ljava.nio.file.LinkOption;" no-follow)]
    (when isRegularFile [size (str ctime) ino])))

(defn- executable? [^Path path]
  (contains? (Files/getPosixFilePermissions path no-follow) PosixFilePermission/OWNER_EXECUTE))

(defn- files-under
  "{path signature} of the regular files under `root`, without following links."
  [^File root skip]
  (let [base (.toPath root)]
    (letfn [(walk [^File dir at acc]
              (reduce (fn [acc ^File f]
                        (let [p (.toPath f) name (.getName f)]
                          (cond (Files/isSymbolicLink p) acc
                                (.isDirectory f) (if (skip name) acc (walk f (str at "/" name) acc))
                                :else (if-let [s (signature p)] (assoc acc (str at "/" name) s) acc))))
                      acc (.listFiles dir)))]
      (walk (.toFile base) "" {}))))

(defn- inside
  "The place of a path that the machine named, under `root` and below real directories only."
  ^Path [^File root path]
  (let [names (str/split (subs path 1) #"/")]
    (when-not (and (str/starts-with? path "/") (every? #(not (#{"" "." ".."} %)) names))
      (throw (ex-info "The machine named a file outside of the project" {:type ::path :path path})))
    (reduce (fn [^Path dir ^String name]
              (when-not (Files/isDirectory dir no-follow)
                (Files/deleteIfExists dir)
                (Files/createDirectory dir (make-array java.nio.file.attribute.FileAttribute 0)))
              (.resolve dir name))
            (.toPath root) names)))

(def ^:private write-options
  (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/TRUNCATE_EXISTING StandardOpenOption/WRITE
                          LinkOption/NOFOLLOW_LINKS]))

(defn- write! [root path content run?]
  (let [p (inside root path)]
    (Files/write p (decode content) ^"[Ljava.nio.file.OpenOption;" write-options)
    (.setExecutable (.toFile p) run?)))

(defn run
  "Run `argv` in the machine of `session`, after the files of the directory `:root` on this
   host, which are at `:at` there, and bring back what it changes among them. `:dir` and
   `:env` are the program's, `:in` its input as bytes, `:ms` how long it may take. `:skip`
   names directories that stay in the machine. `:links` are directories {path target} for the
   program, where `target` is one in the machine that it can only read: what the program writes
   beside the content stays in the machine. With `:background?` a program that is still running after half
   a second is left so, and `:background` says which `:process` it is and the `:log` with its output. {:exit :out :err :left :session}, output as
   bytes. `:gate` is a Unix socket that the machine sees, `:socket`, and a `:port` of it that leads there. `:exit` is 124 for a program that took too long. When this throws, `session` is
   still good."
  [{:keys [k files] :as session} {:keys [root at dir env in ms skip links background? seed gate] :or {ms 600000 skip #{}}} argv]
  (let [root (io/file root) here (files-under root skip)
        there (get files at)
        ;; a fork has the same files in another directory: their bytes are compared there
        put (into {} (for [[p s] here :when (not= s (get there p))
                           :let [path (.toPath (io/file root (subs p 1)))]]
                       [p [(encode (Files/readAllBytes path)) (executable? path)]]))
        {:keys [op args k]} (effects/resume k {:at at :dir dir :env (into {} env) :argv (vec argv) :ms ms :skip (vec skip)
                                               :in (encode (or in (byte-array 0))) :put put :most (* 64 1024 1024)
                                               :gone (vec (remove here (keys there))) :links (or links {}) :background (boolean background?)
                                               :gate (when gate [(:socket gate) (:port gate)])}
                                            {:ms (+ ms 60000) :limit (* 128 1024 1024) :seed (or seed (rand-int Integer/MAX_VALUE))})
        {:strs [exit out err cut changed gone left background]} (first args)]
    (when-not (= "command" op) (throw (ex-info "The machine's shell ended" {:type ::ended})))
    (doseq [[p [content run?]] changed] (write! root p content run?))
    (doseq [p gone] (Files/deleteIfExists (inside root p)))
    {:exit exit :out (decode out) :err (decode err) :cut? cut :left left
     :background (when background {:process (get background "process") :log (get background "log")})
     :session (assoc session :k k :files (assoc files at (files-under root skip)))}))
