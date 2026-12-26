(ns ableger.archive
  "Saved machines in a konserve store: a directory, S3, or any other of its backends.

   A saved machine (`ableger.gvisor/save!`) is on the disk of one server. Its copy in an archive
   outlives that disk, and another server with the same gVisor and the same programs can go on
   from it.

   The files of a machine never change. They are stored in pieces under their digests, so
   machines that share memory share it here too, and only what is new is sent or fetched:

     [:piece digest]   at most 4 MB of a file, compressed
     [:file digest]    {:size :pieces [digest …]}
     [:machine name]   {:files {path digest} :about :data}, what is saved as `name`

   One process writes to an archive at a time."
  (:require [ableger.gvisor :as gvisor]
            [clojure.java.io :as io]
            [konserve.binary :as binary]
            [konserve.core :as k]
            [konserve.gc :as gc])
  (:import [java.io File]
           [java.nio.channels FileChannel]
           [java.nio ByteBuffer]
           [java.nio.file Files LinkOption OpenOption StandardOpenOption]
           [java.security MessageDigest]
           [java.util HexFormat Date]
           [java.util.concurrent Callable ExecutorService Executors Future]
           [java.util.concurrent.locks ReentrantReadWriteLock]
           [org.replikativ.zstd ZstdJavaCompressor ZstdJavaDecompressor]))

(def ^:private piece-size (* 4 1024 1024))
(def ^:private now {:sync? true})

(defn- digest [& parts]
  (let [d (MessageDigest/getInstance "SHA-256")]
    (doseq [^bytes p parts] (.update d p))
    (.formatHex (HexFormat/of) (.digest d))))

(defn open
  "An archive in the konserve `store`. `:parallel` transfers at a time (8)."
  ([store] (open store nil))
  ([store {:keys [parallel] :or {parallel 8}}]
   {:store store :known (atom {}) :lock (ReentrantReadWriteLock.)
    :counts (atom {:pieces 0 :bytes 0 :stored 0 :fetched 0})
    :threads (Executors/newFixedThreadPool parallel)}))

(defn close! [{:keys [^ExecutorService threads]}] (.shutdown threads) nil)

(defn counts
  "What this archive moved: new `:pieces`, their `:bytes`, what was `:stored` of these after
   compression, and the pieces `:fetched`."
  [archive] @(:counts archive))

(defn- each!
  "`f` of each of `xs`, some at a time. All have ended when this returns or throws."
  [{:keys [^ExecutorService threads]} f xs]
  (let [rs (mapv (fn [^Future r] (try [(.get r)] (catch java.util.concurrent.ExecutionException e (ex-cause e))))
                 (.invokeAll threads ^java.util.Collection (mapv (fn [x] ^Callable (fn [] (f x))) xs)))]
    (when-let [e (first (remove vector? rs))] (throw e))
    (mapv first rs)))

(defn- sealed [store key ^bytes bs] (if (k/encrypted? store) (k/seal store key bs now) bs))
(defn- unsealed [store key ^bytes bs] (if (k/encrypted? store) (k/unseal store key bs now) bs))

(defn- compress ^bytes [^bytes bs]
  (let [c (ZstdJavaCompressor.) out (byte-array (.maxCompressedLength c (alength bs)))
        n (.compress c bs 0 (alength bs) out 0 (alength out))]
    (java.util.Arrays/copyOf out n)))

(defn- decompress ^bytes [^bytes bs size]
  (let [out (byte-array size) n (.decompress (ZstdJavaDecompressor.) bs 0 (alength bs) out 0 size)]
    (when (not= n size) (throw (ex-info "A piece of a machine has another size" {:type ::damaged})))
    out))

(defn- channel ^FileChannel [^File f & options] (FileChannel/open (.toPath f) (into-array OpenOption options)))

(defn- read-piece ^bytes [^FileChannel c at size]
  (let [b (ByteBuffer/allocate size)]
    (loop [] (when (and (.hasRemaining b) (not (neg? (.read c b (+ at (.position b)))))) (recur)))
    (when (.hasRemaining b) (throw (ex-info "A file of a machine is shorter than it was" {:type ::damaged})))
    (.array b)))

(defn- pieces-of [size] (mapv (fn [at] [at (int (min piece-size (- size at)))]) (range 0 size piece-size)))

(defn- identity-of
  "What tells this file from any other one, now and earlier: it never changes once it is there."
  [^File f]
  (let [{:strs [dev ino size lastModifiedTime]} (Files/readAttributes (.toPath f) "unix:dev,ino,size,lastModifiedTime" ^"[Ljava.nio.file.LinkOption;" (make-array LinkOption 0))]
    [dev ino size (str lastModifiedTime)]))

(defn- put-file!
  "The digest of `f`, which is in the archive then."
  [{:keys [store known counts] :as archive} ^File f]
  (let [who (identity-of f)]
    (or (let [d (get @known who)] (when (and d (k/exists? store [:file d] now)) d))
        (let [size (.length f)
              pieces (with-open [c (channel f StandardOpenOption/READ)]
                       (each! archive
                              (fn [[at n]]
                                (let [bs (read-piece c at n) d (digest bs) key [:piece d]]
                                  (when-not (k/exists? store key now)
                                    (let [^bytes out (sealed store key (compress bs))]
                                      (k/bassoc store key out (assoc now :raw? true))
                                      (swap! counts #(-> % (update :pieces inc) (update :bytes + n) (update :stored + (alength out))))))
                                  d))
                              (pieces-of size)))
              d (digest (.getBytes (pr-str size pieces) "UTF-8"))]
          (when-not (k/exists? store [:file d] now)
            (k/assoc store [:file d] {:size size :pieces pieces} now))
          (swap! known assoc who d)
          d))))

(defn put!
  "Copy what the runtime `rt` has saved as `name` into the archive, in place of what has this
   name there. Nil when nothing is saved."
  [{:keys [store ^ReentrantReadWriteLock lock] :as archive} rt name]
  ;; a copy of its own, so that a later `save!` does not take the files away
  (when-let [{:keys [machine data]} (gvisor/load! rt name)]
    (.lock (.readLock lock))
    (try
      (let [files (into {} (map (fn [[path f]] [path (put-file! archive f)])) (gvisor/files rt machine))]
        (k/assoc store [:machine name] {:files files :about (gvisor/about rt machine) :data data} now)
        true)
      (finally (.unlock (.readLock lock)) (gvisor/discard! rt machine)))))

(defn- get-file! [{:keys [store known counts] :as archive} d ^File to]
  (let [{:keys [size pieces]} (or (k/get store [:file d] nil now) (throw (ex-info "The archive lacks a file of this machine" {:type ::damaged :file d})))]
    (with-open [c (channel to StandardOpenOption/CREATE_NEW StandardOpenOption/WRITE)]
      (each! archive
             (fn [[[at n] d]]
               (let [key [:piece d]
                     bs (or (k/bget store key (binary/to-bytes now) (assoc now :raw? true)) (throw (ex-info "The archive lacks a piece of this machine" {:type ::damaged :piece d})))
                     bs (decompress (unsealed store key bs) n) b (ByteBuffer/wrap bs)]
                 (when-not (= d (digest bs)) (throw (ex-info "A piece of this machine is damaged" {:type ::damaged :piece d})))
                 (while (.hasRemaining b) (.write c b (+ at (.position b))))
                 (swap! counts update :fetched inc)))
             (map vector (pieces-of size) pieces)))
    (swap! known assoc (identity-of to) d)))

(defn fetch!
  "Save on the disk of `rt` what the archive has as `name`, so that `ableger.gvisor/load!` finds it.
   Files that this process put or fetched before and that are still there are not sent again. Nil when there is none."
  [{:keys [store known] :as archive} rt name]
  (when-let [{:keys [files about data]} (k/get store [:machine name] nil now)]
    (let [here (into {} (keep (fn [^File f] (when-let [d (get @known (identity-of f))] [d f]))) (gvisor/all-files rt))]
      (gvisor/import! rt name about data
                      (fn [make]
                        (doseq [[path d] files]
                          (if-let [f (here d)] (gvisor/link! f (make path)) (get-file! archive d (make path)))))))
    true))

(defn names [{:keys [store]}]
  (into #{} (keep (fn [{:keys [key]}] (when (and (vector? key) (= :machine (first key))) (second key)))) (k/keys store now)))

(defn forget! [{:keys [store]} name] (k/dissoc store [:machine name] now) nil)

(defn collect!
  "Remove the pieces that no saved machine needs any more. Returns how many keys went."
  [{:keys [store known ^ReentrantReadWriteLock lock] :as archive}]
  (.lock (.writeLock lock))
  (try
    (let [machines (map #(vector :machine %) (names archive))
          files (into #{} (mapcat #(map (partial vector :file) (vals (:files (k/get store % nil now))))) machines)
          pieces (into #{} (mapcat #(map (partial vector :piece) (:pieces (k/get store % nil now)))) files)]
      (swap! known #(into {} (filter (fn [[_ d]] (files [:file d]))) %))
      ;; nothing is written meanwhile, so all else may go
      (count (gc/sweep! store (into (into files pieces) machines) (Date. (+ 1000 (System/currentTimeMillis))) 1000 now)))
    (finally (.unlock (.writeLock lock)))))
