(ns machines.dvergr-test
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
            [machines.dvergr :as machines]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.io ByteArrayOutputStream]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def mb 1048576)
(defn- directory [] (.toFile (Files/createTempDirectory "room" (into-array FileAttribute []))))

(deftest the-programs-of-a-room-share-its-limit
  (let [{:keys [run close! end! session continue!]}
        (machines/open! {:runsc (System/getenv "RUNSC") :store (str (directory)) :cgroup (System/getenv "CGROUP")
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
