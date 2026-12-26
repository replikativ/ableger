(ns ableger.dvergr-test
  "The programs of a room in machines, and what they hold. See dev/test.sh."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.discourse :as d]
            [dvergr.room.capacity :as capacity]
            [dvergr.room.registry :as registry]
            [dvergr.room.store.memory :as store]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.paths :as paths]
            [ableger.dvergr :as ableger]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.io ByteArrayOutputStream]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def mb 1048576)
(defn- directory [] (.toFile (Files/createTempDirectory "room" (into-array FileAttribute []))))

(deftest the-programs-of-a-room-share-its-limit
  (let [{:keys [run close! end! session continue!]}
        (ableger/open! {:runsc (System/getenv "RUNSC") :store (str (directory)) :cgroup (System/getenv "CGROUP")
                            :account-memory (* 300 mb) :account-cpus 2 :incremental? (some? (System/getenv "INCREMENTAL"))})
        room (d/make-room {:id :programs :ctx (rctx/world) :store (store/make)}) root (str (directory)) levels (atom [])
        sh (fn [world command & [installed]]
             (let [out (ByteArrayOutputStream.) err (ByteArrayOutputStream.)
                   exit ((run world) {:binds [[root "/home/agent"]] :dir "/home/agent" :env {"PATH" "/usr/local/bin:/usr/bin:/bin"} :out out :err err :installed installed}
                                                           ["sh" "-c" command])]
               [exit (str/trim (str out)) (str/trim (str err))]))
        hold (fn [n] (str "nohup python3 -c \"x=bytearray(b'1')*(" n "<<20); open('/tmp/ready','w').close(); import time\nwhile 1: x[::4096]=x[::4096]; time.sleep(0.05)\" >/dev/null 2>&1 & while [ ! -e /tmp/ready ]; do sleep 0.1; done"))
        programs #(:programs (capacity/status room))]
    (capacity/on-level! ::test #(when (= :programs (:capacity %)) (swap! levels conj (:level %))))
    (try
      (spindel/with-world (:ctx room) (registry/register! room))
      (is (nil? (programs)) "a room without programs holds nothing")
      (is (= [0 "300" ""] (sh (:ctx room) "python3 -c \"print(int(open('/proc/meminfo').readline().split()[1])>>10)\"")) "programs see the limit")
      (is (= [(* 300 mb) :ok] ((juxt :limit :level) (programs))))
      (is (= "200000 100000" (str/trim (slurp (io/file (System/getenv "CGROUP") (str "a-" (capacity/account (:ctx room))) "cpu.max")))))
      (testing "programs read the packages of their project, and see no others"
        (let [store (io/file (str (paths/path "packages"))) mine (io/file store "python-1/greet")]
          (.mkdirs mine) (.mkdirs (io/file store "python-2"))
          (spit (io/file mine "__init__.py") "def hello(): return 'hello'")
          (is (= [0 "hello" ""] (sh (:ctx room) "PYTHONPATH=/packages/python python3 -c 'import greet; print(greet.hello())'" {"/packages/python" (str (io/file store "python-1"))})))
          (is (= [1 "" ""] (sh (:ctx room) "touch /packages/python/greet/x 2>/dev/null")))
          (is (not= 0 (first (sh (:ctx room) "ls /installed"))))
          (is (thrown? clojure.lang.ExceptionInfo (sh (:ctx room) "true" {"/packages/python" "/etc"})))))
      (testing "a command that takes more ends, and the agent can go on"
        (sh (:ctx room) "echo kept > /tmp/state")
        (let [[exit _ err] (sh (:ctx room) "python3 -c \"x=bytearray(b'1')*(500<<20)\"")]
          (is (= 137 exit)) (is (str/includes? err "may not hold more memory")))
        (is (= [0 "kept" ""] (sh (:ctx room) "cat /tmp/state"))))
      (testing "what still runs counts, and the host is told"
        (is (= 0 (first (sh (:ctx room) (hold 230)))))
        (is (< (* 230 mb) (:held (programs))))
        (is (= :low (last @levels)))
        (is (str/includes? (capacity/notice (:ctx room)) "Memory of programs")))
      (testing "a host can raise it, and a fork uses the same account"
        (capacity/set-limits! room {:programs (* 900 mb)})
        (let [fork (spindel/with-world (:ctx room) (forks/fork! room))]
          (is (= 0 (first (sh (:ctx fork) "grep -l 'bytearra[y]' /proc/[0-9]*/cmdline"))) "with what ran in the room")
          (is (= (* 900 mb) (:limit (:programs (capacity/status fork)))))
          (d/discard fork)))
      (testing "programs that were ended while they waited do not block the room"
        (capacity/set-limits! room {:programs (* 120 mb)})
        (let [[exit out err] (loop [n 0 said ""]
                              (let [[exit out err] (sh (:ctx room) "echo again; ls /tmp/state") said (str said err)]
                                (if (and (= 137 exit) (< n 3)) (recur (inc n) said) [exit out said])))]
          (is (= "again" out)) (is (not= 0 exit)) (is (str/includes? err "were ended"))))
      (testing "a later world goes on with them, and the host can end them"
        (capacity/set-limits! room {:programs nil})
        (sh (:ctx room) "echo kept > /tmp/state; sleep 600 &")
        (let [later (rctx/world)]
          (continue! later (session (:ctx room)))
          (is (= [0 "kept" ""] (sh later "cat /tmp/state")))
          (end! (:ctx room))
          (is (nil? (programs)))
          (is (= 0 (first (sh (:ctx room) "true"))))))
      (finally
        (d/close-room! room)
        (capacity/on-level! ::test nil)
        (is (empty? (filter #(str/starts-with? (.getName ^java.io.File %) "a-") (.listFiles (io/file (System/getenv "CGROUP"))))) "a closed room holds nothing")
        (close!)))))

(deftest the-programs-of-a-room-outlive-the-server
  (let [store (str (directory)) archive {:backend :file :path (str (directory) "/archive") :id #uuid "6b0c5a0e-3a52-4f54-9f0e-0f4a7a5f1c11"}
        open! #(ableger/open! {:runsc (System/getenv "RUNSC") :store % :cgroup (System/getenv "CGROUP") :archive archive
                               :account-memory (* 500 mb) :incremental? (some? (System/getenv "INCREMENTAL"))})
        sh (fn [{:keys [run]} world root command]
             (let [out (ByteArrayOutputStream.) err (ByteArrayOutputStream.)
                   exit ((run world) {:binds [[root "/home/agent"]] :dir "/home/agent" :env {"PATH" "/usr/local/bin:/usr/bin:/bin"} :out out :err err}
                                     ["sh" "-c" command])]
               [exit (str/trim (str out)) (str/trim (str err))]))
        root #(let [d (str (directory))] (spit (io/file d "a.txt") "a") d)
        counter "nohup python3 -c \"import time\nn=0\nwhile 1:\n n+=1; open('/tmp/n','w').write(str(n)); time.sleep(0.05)\" >/dev/null 2>&1 & sleep 1"
        serve (fn [store f]
                (let [k (open! store) room (d/make-room {:id (keyword (str "r" (random-uuid))) :ctx (rctx/world) :store (store/make)})]
                  (try (spindel/with-world (:ctx room) (registry/register! room))
                       (f k (:ctx room) room)
                       (finally ((:close! k)) (d/close-room! room)))))
        n #(parse-long (second (sh %1 %2 %3 "sleep 0.3; cat /tmp/n")))
        seen (atom 0)]
    (serve store (fn [k world room]
                   (is (not ((:load! k) world "room")))
                   (sh k world (root) (str "echo b > b.txt; " counter))
                   (reset! seen (n k world (root)))
                   ((:save! k) world "room")))
    (testing "it goes on after a restart, on the files that are there now"
      (serve store (fn [k world room]
                     (is ((:load! k) world "room"))
                     (let [r (root) more (n k world r)]
                       (is (< @seen more (+ 200 @seen)) (str @seen " " more))
                       (is (= [0 "a.txt" ""] (sh k world r "ls")) "files of an earlier project do not come back")
                       (is (pos? (:held (:program-files (capacity/status room))))))
                     ((:save! k) world "room"))))
    (testing "and on another server, from the archive"
      (serve (str (directory)) (fn [k world _]
                                 (is ((:load! k) world "room"))
                                 ;; this one has another path for the root, but the machine brings its own
                                 (println "elsewhere:" (sh k world (root) "cat /tmp/n")))))
    (testing "what cannot go on is said once"
      (let [f (first (filter #(= "machine.edn" (.getName ^java.io.File %)) (file-seq (io/file store "saved"))))]
        (spit f (str/replace (slurp f) #":version \"" ":version \"other ")))
      (serve store (fn [k world _]
                     (is ((:load! k) world "room"))
                     (let [[exit out err] (sh k world (root) "echo new; ls /tmp")]
                       (is (= [0 "new"] [exit out])) (is (str/includes? err "no longer fit")))
                     (is (= [0 "" ""] (sh k world (root) "true")))
                     ((:forget! k) "room"))))
    (serve store (fn [k world _] (is (not ((:load! k) world "room")))))))

(deftest a-room-at-its-limit-on-disk
  (let [{:keys [run close!] :as k} (ableger/open! {:runsc (System/getenv "RUNSC") :store (str (directory)) :cgroup (System/getenv "CGROUP") :incremental? (some? (System/getenv "INCREMENTAL"))})
        room (d/make-room {:id :disk :ctx (rctx/world) :store (store/make)}) root (str (directory))
        sh (fn [& argv] (let [out (ByteArrayOutputStream.) err (ByteArrayOutputStream.)
                              exit ((run (:ctx room)) {:binds [[root "/home/agent"]] :dir "/home/agent" :env {"PATH" "/usr/local/bin:/usr/bin:/bin"} :out out :err err} argv)]
                          [exit (str out) (str err)]))]
    (try
      (spindel/with-world (:ctx room) (registry/register! room))
      (is (zero? (first (sh "sh" "-c" "head -c 100000000 /dev/urandom > /tmp/big"))))
      (Thread/sleep 1500)
      (capacity/set-limits! room {:program-files (* 90 mb)})
      (is (= :full (get-in (capacity/status room) [:program-files :level])))
      (is (= 122 (first (sh "sh" "-c" "echo x"))))
      (is (zero? (first (sh "machine" "rm" "/tmp/big"))))
      (Thread/sleep 1500)
      (is (= [0 "x\n" ""] (sh "sh" "-c" "echo x")) "room again")
      (finally (d/close-room! room) (close!)))))
