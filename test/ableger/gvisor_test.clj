(ns ableger.gvisor-test
  "The rules of machines, against a real gVisor. Needs RUNSC, and a Python in /."
  (:require [clojure.java.io :as io] [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [ableger.gvisor :as m]
            ableger.shell)
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]))

(def ^:dynamic *rt* nil)
(def ^:dynamic *root* nil)
(def ^:dynamic *store* nil)
(def here (str (.getParentFile (io/file (io/resource "ableger/guest.py")))))
(defn runtime [store] (m/open-runtime {:runsc (System/getenv "RUNSC") :store store :incremental? (some? (System/getenv "INCREMENTAL")) :cgroup (System/getenv "CGROUP") :flags ["--ignore-cgroups"]}))
(defn say [& words] (into ["python3" "/t/say.py"] (map str words)))
(use-fixtures :once
  (fn [f]
    (let [store (str (Files/createTempDirectory "machines" (make-array FileAttribute 0))) rt (runtime store)]
      (binding [*rt* rt *store* store
                *root* (m/boot! rt {:rootfs "/" :command ["python3" "/t/guest.py"] :mounts {here "/t"} :env {"MB" 32}
                                    :ready (say "total") :reseed (say "seed" "$SEED")})]
        (try (f) (finally (m/close-runtime! rt)))))))

(defn go [machine words & {:as opts}] (m/step *rt* machine (merge {:seed :same :command (apply say words)} opts)))
(defn out [r] (str/trim (:out r)))
(defn failure [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
(defn running [] (count (#'m/sandboxes *rt*)))

(deftest a-machine-never-changes
  (let [a (go *root* ["add" 1]) b (go *root* ["add" 10]) c (go (:machine a) ["add" 100])]
    (is (= ["1" "10" "101"] (map out [a b c])))
    (is (= ["0" "1"] (map #(out (go % ["total"])) [*root* (:machine a)])))
    (testing "files belong to it"
      (is (= ["seed" "add"] [(-> (m/step *rt* *root* {:seed 1 :command ["tail" "-1" "/tmp/log"]}) out)
                             (-> (m/step *rt* (:machine a) {:seed :same :command ["tail" "-1" "/tmp/log"]}) out)])))
    (is (zero? (running)) "nothing runs between steps")))

(deftest copies-need-a-seed
  (is (= ::m/seed (failure #(m/step *rt* *root* {:command (say "draw")}))))
  (let [draw #(out (go *root* ["draw"] :seed %))]
    (is (= (draw :same) (draw :same)))
    (is (= (draw 1) (draw 1)))
    (is (not= (draw 1) (draw 2)))))

(deftest failures-leave-nothing
  (let [before (m/machines *rt*)]
    (is (= ::m/timeout (failure #(m/step *rt* *root* {:seed :same :ms 500 :command ["sleep" "60"]}))))
    (is (= ::m/unknown (failure #(go {:id "nothing"} ["total"]))))
    (is (= before (m/machines *rt*)))
    (is (zero? (running))))
  (testing "a failing command is a result"
    (let [r (m/step *rt* *root* {:seed :same :command ["sh" "-c" "echo x > /tmp/f; exit 3"]})]
      (is (= 3 (:exit r)))
      (is (= "x" (out (m/step *rt* (:machine r) {:seed :same :command ["cat" "/tmp/f"]}))))))
  (testing "output is bounded"
    (is (= [1000 true] ((juxt (comp count :out) :cut?)
                        (m/step *rt* *root* {:seed :same :keep? false :limit 1000 :command ["seq" "100000"]}))))))

(deftest damaged-machines-are-refused
  (let [{:keys [machine]} (go *root* ["add" 1])
        f (io/file *store* "machines" (:id machine) "image" "pages.img")]
    (with-open [r (java.io.RandomAccessFile. f "rw")] (.setLength r 4096))
    (is (= ::m/damaged (failure #(go machine ["total"]))))))

(deftest at-the-same-time
  (let [rs (doall (pmap #(out (go *root* ["add" %])) (range 1 13)))]
    (is (= (map str (range 1 13)) rs))
    (is (zero? (running)))))

(deftest machines-can-be-discarded
  (let [a (:machine (go *root* ["add" 5])) b (:machine (go a ["add" 5]))]
    (m/discard! *rt* a) (m/discard! *rt* a)
    (is (= "10" (out (go b ["total"]))))
    (is (= ::m/unknown (failure #(go a ["total"]))))))

(deftest no-way-out
  (let [sh #(m/step *rt* *root* {:seed :same :keep? false :command ["sh" "-c" %]})]
    (is (not (zero? (:exit (sh "python3 -c 'import socket;socket.create_connection((\"1.1.1.1\",53),2)'")))))
    (is (not (zero? (:exit (sh "echo x > /t/x")))) "mounts are read-only")
    (is (= "65534" (out (sh "id -u"))))
    (is (not (zero? (:exit (sh "echo x > /etc/x")))))))

(deftest a-step-can-have-sockets-of-its-own
  (let [store (str (Files/createTempDirectory "sockets" (make-array FileAttribute 0)))
        rt (m/open-runtime {:runsc (System/getenv "RUNSC") :store store :sockets? true :cgroup (System/getenv "CGROUP") :flags ["--ignore-cgroups"]})
        listen (fn [name word]
                 (let [server (doto (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)
                                (.bind (java.net.UnixDomainSocketAddress/of (.toPath (io/file (m/socket-dir rt name) "s")))))]
                   (.setWritable (io/file (m/socket-dir rt name) "s") true false)
                   (.start (Thread/ofVirtual)
                           #(try (while true (with-open [c (.accept server)] (.write c (java.nio.ByteBuffer/wrap (.getBytes ^String word)))))
                                 (catch java.nio.channels.ClosedChannelException _)))
                   server))
        ask ["python3" "-c" "import socket; s=socket.socket(socket.AF_UNIX); s.connect('/network/s'); print(s.recv(9).decode())"]
        rights #(m/step rt % {:seed :same :keep? false :command ["sh" "-c" "grep CapEff /proc/self/status | cut -f2; cat /dev/made; id -u"]})]
    (try
      (with-open [_ (listen "room" "account") _ (listen "one" "first") _ (listen "two" "second")]
        (let [machine (m/boot! rt {:rootfs "/" :command ["sleep" "1000"] :account "room" :network "one"
                                   :setup [{:command ["sh" "-c" "grep CapEff /proc/self/status | cut -f2 > /dev/made; id -u >> /dev/made"] :capabilities ["CAP_SYS_ADMIN"]}]
                                   :ready ["test" "-S" "/network/s"]})
              step #(m/step rt %1 (merge {:seed :same :command ask} %2))
              r (step machine {:network "two"})]
          (is (= ["second" "account" "first"] (map out [r (step (:machine r) {}) (step machine {:network "one"})])))
          (is (= "0000000000000000\n0000000000200000\n0\n65534" (out (rights machine))) "only the setup has rights")
          (is (= {:account "room"} (select-keys (m/about rt (:machine r)) [:account])) "the account stays")
          (is (= ::m/runtime (failure #(m/boot! rt {:rootfs "/" :command ["sleep" "9"] :setup [{:command ["false"]}]}))))))
      (is (= ::m/no-sockets (failure #(m/step *rt* *root* {:seed :same :network "x" :command ["true"]}))))
      (finally (m/close-runtime! rt)))))

(deftest after-a-crash
  (let [store (str *store* "-crash")
        cmd ["java" "-cp" (System/getProperty "java.class.path") "clojure.main" "-e"
             (str "(require 'ableger.gvisor-test) (in-ns 'ableger.gvisor-test)"
                  "(let [rt (runtime " (pr-str store) ")]"
                  " (prn (m/boot! rt {:rootfs \"/\" :command [\"python3\" \"/t/guest.py\"] :mounts {here \"/t\"} :ready (say \"total\")}))"
                  " (flush) (m/step rt (first (m/machines rt)) {:seed :same :command [\"sleep\" \"600\"] :ms 600000}))")]
        p (-> (ProcessBuilder. ^java.util.List (assoc cmd 0 (str (System/getProperty "java.home") "/bin/java")))
              (.redirectErrorStream true) .start)
        machine (read-string (first (filter #(str/starts-with? % "{:id") (line-seq (io/reader (.getInputStream p))))))]
    (is (= ::m/in-use (failure #(runtime store))))
    (Thread/sleep 1500)
    (.waitFor (.destroyForcibly p))
    (let [left (count (#'m/sandboxes {:runsc (System/getenv "RUNSC") :state (io/file store "state") :flags ["--ignore-cgroups"]}))
          rt (runtime store)]
      (try
        (is (= 1 left) "the crash left a sandbox")
        (is (= [] (#'m/sandboxes rt)))
        (is (= #{machine} (m/machines rt)))
        (is (= "3" (out (m/step rt machine {:seed :same :command (say "add" 3)}))))
        (finally (m/close-runtime! rt))))))

(defn boot [account] (m/boot! *rt* {:rootfs "/" :command ["python3" "/t/guest.py"] :mounts {here "/t"} :env {"MB" 1} :ready (say "total") :account account}))
(def mb 1048576)
(defn python [machine code] (m/step *rt* machine {:seed :same :command ["python3" "-c" code]}))
(defn take-mb [n] (str "x=bytearray(b'1')*(" n "<<20); print(len(x)>>20)"))

(deftest an-account-has-a-limit
  (m/limit! *rt* "small" (* 256 mb))
  (let [small (boot "small") other (boot "other")]
    (is (= "100" (out (python small (take-mb 100)))))
    (testing "a machine that takes more is ended, and what it was copied from stays"
      (let [t (System/nanoTime)]
        (is (= ::m/memory (failure #(python small (take-mb 400)))))
        (is (< (- (System/nanoTime) t) 10e9) "soon, and not after crawling along"))
      (is (= "0" (out (go small ["total"]))))
      (is (= "400" (out (python other (take-mb 400)))) "others have their own"))
    (testing "programs see it"
      (is (= "256" (out (python small "print(int(open('/proc/meminfo').readline().split()[1])>>10)")))))
    (testing "it can change, also for machines that exist"
      (m/limit! *rt* "small" (* 600 mb))
      (is (= "400" (out (python small (take-mb 400)))))
      (is (= "600" (out (python small "print(int(open('/proc/meminfo').readline().split()[1])>>10)")))))
    (testing "copies share it"
      (m/limit! *rt* "small" (* 400 mb))
      (dotimes [_ 5]
        (let [lives (doall (repeatedly 3 #(m/continue-live! *rt* small)))
              hold #(#'m/exec *rt* (:id %) {:command ["python3" "-c" (str (take-mb 200) "; import time; time.sleep(3)")]})]
          (is (< 0 (:held (m/usage *rt* "small")) (* 400 mb)))
          (doall (pmap hold lives))
          (is (<= 1 (count (filter #(m/killed? *rt* (:id %)) lives)) 2) "somebody has to go, not everybody")
          (is (<= (:held (m/usage *rt* "small")) (* 400 mb)))
          (run! #(m/end! *rt* %) lives))))
    (testing "a lower limit ends only as many as it takes"
      (m/limit! *rt* "small" (* 600 mb))
      (let [lives (doall (repeatedly 2 #(m/continue-live! *rt* small)))
            hold #(#'m/exec *rt* (:id %) {:command ["python3" "-c" (str (take-mb 150) "; import time; time.sleep(8)")]})
            held (mapv #(future (hold %)) lives)]
        (loop [n 0] (when (and (< (:held (m/usage *rt* "small")) (* 340 mb)) (< n 500)) (Thread/sleep 10) (recur (inc n))))
        (m/limit! *rt* "small" (* 300 mb))
        (is (= 1 (count (filter #(m/killed? *rt* (:id %)) lives))))
        (run! deref held)
        (run! #(m/end! *rt* %) lives)))
    (m/close-account! *rt* "small")
    (is (= {:held 0} (m/usage *rt* "small")))
    (is (= [] (filter #(re-find #"^s" (.getName ^java.io.File %)) (file-seq (io/file (System/getenv "CGROUP") "a-other")))) "ended sandboxes leave no group")
    (is (= ::m/account (failure #(m/limit! *rt* "../x" 1))))))

(deftest machines-share-a-root
  (let [root (.toFile (java.nio.file.Files/createTempDirectory "root" (make-array java.nio.file.attribute.FileAttribute 0)))
        outside (.toFile (java.nio.file.Files/createTempDirectory "outside" (make-array java.nio.file.attribute.FileAttribute 0)))
        {:keys [mounts]} (ableger.shell/base! root "/w/resources/ableger/guest")
        run (fn [at uid] (m/once! *rt* {:rootfs (str root) :mounts (assoc mounts "/w/test" at) :uid uid :gid uid :command ["ls" (str at "/ableger/guest.py")] :ms 20000}))]
    (doseq [d [root outside]] (.setReadable d true false) (.setExecutable d true false))
    (java.nio.file.Files/createSymbolicLink (.toPath (io/file root "away")) (.toPath outside) (make-array java.nio.file.attribute.FileAttribute 0))
    ;; the first machine makes the place, and others may still enter it
    (is (= [0 0] (mapv #(:exit (run "/some/place" %)) [0 1234])))
    (try (run "/away/place" 0) (catch Exception _))
    (is (empty? (.list outside)) "nothing is made outside of the root")))

(deftest what-an-account-uses-adds-up
  (let [spent #(get (m/spent *rt*) "busy" {:cpu-us 0 :byte-seconds 0})
        busy (boot "busy")
        ;; A guest process clock may advance while its host thread is
        ;; descheduled. Measure the work in the host account, like spent.
        stat (io/file (System/getenv "CGROUP") "a-busy" "cpu.stat")
        cpu #(if (.exists stat) (parse-long (second (re-find #"(?m)^usage_usec (\d+)" (slurp stat)))) 0)
        work "import time\nt=time.process_time()\nwhile time.process_time()-t<1: pass"
        work! (fn [previous]
                (let [start (cpu) before (:cpu-us (spent))]
                  (doseq [_ (range 8) :while (< (- (cpu) start) 2000000)]
                    (is (zero? (:exit (python busy work)))))
                  (let [low (cpu) total (:cpu-us (spent))]
                    (is (< 1900000 (- total before) 6000000))
                    (is (<= low (- total previous) (cpu))))))]
    (testing "of a sandbox that has ended" (work! 0))
    (testing "memory counts for as long as it is held"
      (let [{a :byte-seconds} (spent)
            _ (python busy (str (take-mb 200) "; import time; time.sleep(4)"))
            used (/ (- (:byte-seconds (spent)) a) mb)]
        (is (< 600 used 2500))))
    (testing "nothing is lost or counted twice when the account closes and opens again"
      (let [before (spent)]
        (m/close-account! *rt* "busy")
        (let [closed (spent)]
          (is (every? #(<= (% before) (% closed)) [:cpu-us :byte-seconds]))
          (is (< (- (:cpu-us closed) (:cpu-us before)) 1000000))
          (is (= closed (spent)))
          (work! (:cpu-us closed))
          (is (< (:cpu-us closed) (:cpu-us (spent)))))))
    (is (pos? (get (m/disk-by-account *rt*) "busy")))
    (m/close-account! *rt* "busy")))

(deftest long-chains
  (let [end (reduce (fn [x _] (let [n (:machine (go x ["add" 1]))] (when (not= x *root*) (m/discard! *rt* x)) n)) *root* (range 40))]
    (is (= "40" (out (go end ["total"]))) "machines outlive the ones they were made from")))

(defn- ask [{:keys [^java.io.OutputStream in ^java.io.InputStream out]} line]
  (.write in (.getBytes (str line "\n"))) (.flush in)
  (let [answer (future (loop [sb (StringBuilder.)]
                         (let [c (.read out)]
                           (if (or (neg? c) (= c 10)) (str sb) (recur (.append sb (char c)))))))]
    (deref answer 20000 :no-answer)))

(deftest reading-restore-counters
  (let [id (str "s" (random-uuid))
        read-stats (fn [body]
                     (with-redefs-fn {#'m/runsc! (fn [_ _ _ & args]
                                                   (is (= ["events" "--stats" id] args))
                                                   {:out body})}
                       #(m/restore-stats *rt* {:id id})))]
    (is (nil? (read-stats "{\"data\":{}}")))
    (is (= {:view-bytes 4294967296 :wait-ns 0}
           (read-stats "{\"data\":{\"restore\":{\"view_bytes\":4294967296,\"wait_ns\":0,\"future\":1}}}")))
    (is (= ::m/runtime (failure #(read-stats "{\"data\":{\"restore\":{\"waits\":-1}}}"))))))

(deftest restore-counters
  (let [live (m/start-live! *rt* {:rootfs "/" :command ["sleep" "60"] :reseed :same})]
    (try
      (is (nil? (m/restore-stats *rt* live)))
      (let [machine (m/freeze-live! *rt* live)]
        (try
          (let [copy (m/continue-live! *rt* machine)]
            (try
              (let [stats (m/restore-stats *rt* copy)]
                (when (System/getenv "EXPECT_RESTORE_STATS")
                  (is (some? stats)))
                (when stats
                  (is (:incremental? *rt*))
                  (is (= #{:loaded-bytes :waits :wait-ns :views :view-bytes :revoked-views :revocation-failures}
                         (set (keys stats))))
                  (is (every? nat-int? (vals stats)))
                  (is (<= (:loaded-bytes stats) (:loaded-bytes (m/restore-stats *rt* copy))))))
              (finally (m/end! *rt* copy))))
          (finally (m/discard! *rt* machine))))
      (finally (m/end! *rt* live)))))

(deftest a-running-machine-freezes-what-changed
  (let [rt *rt* size #(.length (io/file (:machines rt) (:id %) "image" "pages.img"))
        live (m/start-live! rt {:rootfs "/" :command ["python3" "/test/keeps.py"] :env {"MB" 64 "PYTHONDONTWRITEBYTECODE" 1} :reseed :same
                                :mounts {(str (System/getProperty "user.dir") "/test/ableger") "/test"}})
        check (fn [[machine said]]
                (let [copy (m/continue-live! rt machine)]
                  (try (is (= said (ask copy "sum")))
                       ;; a copy goes on by itself, and what it freezes is right as well
                       (let [said (ask copy "change 77") again (m/freeze-live! rt copy) third (m/continue-live! rt again)]
                         (try (is (= said (ask third "sum"))) (finally (m/end! rt third) (m/discard! rt again))))
                       (finally (m/end! rt copy)))))]
    (try
      (let [frozen (mapv (fn [i] (let [said (ask live (str "change " (* 2 (inc i)))) machine (m/freeze-live! rt live)]
                                   (is (= said (ask live "sum")))
                                   [machine said]))
                         (range (if (:incremental? rt) 40 4)))]
        (when (:incremental? rt)
          (testing "only the first, and one whose chain got too long, have all of the memory"
            (is (= 2 (count (filter #(< 60e6 (size (first %))) frozen))) (pr-str (map (comp size first) frozen)))))
        (run! check (if (:incremental? rt) (map frozen [0 1 2 5 17 31 32 33 34 39]) frozen))
        (testing "a machine that was discarded is not needed"
          (run! #(m/discard! rt (first %)) (butlast frozen))
          (check (peek frozen))))
      (finally (m/end! rt live)))))

(deftest saved-machines-outlive-their-runtime
  (let [a (:machine (go *root* ["add" 1])) b (:machine (go a ["add" 10]))]
    (m/save! *rt* "x" a {:n 1})
    (m/save! *rt* "x" b {:n 2})
    (run! #(m/discard! *rt* %) [a b])
    (is (= #{"x"} (m/saved-names *rt*)))
    (is (= {:n 2} (:data (m/saved *rt* "x"))))
    (is (nil? (m/load! *rt* "y")))
    (is (= ::m/name (failure #(m/saved *rt* "../x"))))
    (let [one (m/load! *rt* "x") two (m/load! *rt* "x")]
      (m/discard! *rt* (:machine one))
      (is (= "11" (out (go (:machine two) ["total"])))) "each is a copy of its own")
    (testing "a crash while saving leaves one of both"
      (.renameTo (io/file *store* "saved" "x") (io/file *store* "saved" "x.new"))
      (#'m/finish-saving! (io/file *store* "saved"))
      (is (= {:n 2} (:data (m/saved *rt* "x")))))
    (m/forget! *rt* "x")
    (is (nil? (m/saved *rt* "x")))))

(deftest a-machine-is-saved-only-where-there-is-room
  (let [mb 1048576
        a (m/boot! *rt* {:rootfs "/" :command ["python3" "/t/guest.py"] :mounts {here "/t"} :env {"MB" 32} :account "room" :ready (say "total")})
        type #(try (%) :fits (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))]
    (testing "many at once pass the limit by no more than the memory limit"
      (m/limit! *rt* "room" (* 400 mb))
      (m/limit-disk! *rt* "room" 1000)
      (let [batch #(doall (pmap (fn [n] (type (fn [] (go a ["add" n])))) (range 12)))
            rs (concat (batch) (batch) (batch)) held (:held (m/disk *rt* "room"))]
        (is (<= held (+ 1000 (* 400 mb))) (str held))
        (is (every? (set rs) [:fits ::m/no-disk]) (pr-str rs))
        (is (empty? @(:reserved *rt*)) "nothing stays reserved")))
    (testing "nobody gets what has to stay free, and the machine is good afterwards"
      (m/limit-disk! *rt* "room" nil)
      (is (= ::m/no-disk (binding [*rt* (assoc *rt* :disk-reserve (quot Long/MAX_VALUE 2))] (type #(go a ["add" 1])))))
      (is (= :fits (type #(go a ["add" 1])))))
    (run! #(when (= "room" (:account (m/about *rt* %))) (m/discard! *rt* %)) (m/machines *rt*))))

(deftest what-machines-share-counts-once-on-disk
  (when (:incremental? *rt*)
    (let [size (fn [] (m/disk *rt* "disk")) boot #(m/boot! *rt* {:rootfs "/" :command ["python3" "/t/guest.py"] :mounts {here "/t"} :env {"MB" 32} :account "disk"
                                                                 :ready (say "total") :reseed (say "seed" "$SEED")})
          a (boot) one (:held (size)) bs (mapv #(:machine (go a ["add" %])) (range 4))]
      (is (< (* 32 1048576) one))
      (is (< (:held (size)) (* 1.7 one)))
      (testing "over the limit machines are saved in full, and let go of earlier ones"
        (m/limit-disk! *rt* "disk" 1000)
        (is (m/disk-full? *rt* "disk"))
        (let [c (:machine (go (first bs) ["add" 1]))]
          (is (= 1 (count (filter #(re-find #"pages.img|base_" (.getName ^java.io.File %)) (.listFiles (io/file *store* "machines" (:id c) "image"))))))
          (run! #(m/discard! *rt* %) (cons a bs))
          (is (< (:held (size)) (* 1.2 one)))
          (m/discard! *rt* c)))
      (is (zero? (:held (size)))))))

(deftest account-slots
  (let [dir (io/file *store* "pool-test")
        opts {:cgroup dir :account-slots 2}
        mb 1048576]
    (.mkdir dir)
    (spit (io/file dir "memory.max") "max")
    (is (= ::m/pool (failure #(#'m/partition-pool opts))))
    (spit (io/file dir "memory.max") (inc (* 512 mb)))
    (spit (io/file dir "cpu.max") "25000 50000")
    (is (= ::m/pool (failure #(#'m/partition-pool (assoc opts :account-slots 0)))))
    (let [limits (#'m/partition-pool opts)
          rt (merge *rt* (dissoc limits :cgroup :account-cpus))
          start #(m/start-live! rt {:account % :rootfs "/" :command ["sleep" "90"]})
          active (atom [])
          keep! (fn [account] (swap! active conj (start account)))
          gate (promise)]
      (is (= 1/4 (:account-cpus limits)))
      (is (= (* 256 mb) (:account-memory rt)))
      (try
        (is (nil? (m/pool-status *rt*)))
        (is (= {:slots 2 :occupied 0 :refusals 0} (m/pool-status rt)))
        (is (= ::m/account (failure #(keep! nil))))
        (keep! "first")
        (keep! "first")
        (is (= 1 (:occupied (m/pool-status rt))))
        (m/limit! rt "first" (* 512 mb))
        (is (= (* 256 mb) (:limit (m/usage rt "first"))))
        (let [race (mapv (fn [account] (future @gate (failure #(keep! account)))) ["second" "third"])]
          (deliver gate true)
          (is (= {nil 1 ::m/pool-busy 1} (frequencies (map deref race)))))
        (m/end! rt (first @active))
        (swap! active subvec 1)
        (is (= ::m/pool-busy (failure #(keep! "fourth"))))
        (m/end! rt (first @active))
        (swap! active subvec 1)
        (is (= {:slots 2 :occupied 1 :refusals 2} (m/pool-status rt)))
        (keep! "fourth")
        (is (= 2 (count @active)))
        (is (= {:slots 2 :occupied 2 :refusals 2} (m/pool-status rt)))
        (finally
          (run! #(m/end! rt %) @active)
          (run! #(m/close-account! rt %) ["first" "second" "third" "fourth"]))))))
