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
            [machines.dvergr :as machines]
            [machines.effects :as effects]
            [machines.gvisor :as m]
            [machines.shell :as shell]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.io ByteArrayOutputStream]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def mb 1048576)
(defn- directory [] (.toFile (Files/createTempDirectory "room" (into-array FileAttribute []))))

(deftest the-programs-of-a-room-share-its-limit
  (let [rt (m/open-runtime {:runsc (System/getenv "RUNSC") :flags ["--ignore-cgroups"] :store (str (directory)) :cgroup (System/getenv "CGROUP")
                            :account-memory (* 300 mb) :incremental? (some? (System/getenv "INCREMENTAL"))})
        host (effects/open-host rt) base (shell/base! (directory) (str (System/getProperty "user.dir") "/guest"))
        room (d/make-room {:id :programs :ctx (rctx/world) :store (store/make)}) root (str (directory)) levels (atom [])
        sh (fn [world command]
             (let [out (ByteArrayOutputStream.) err (ByteArrayOutputStream.)
                   exit ((machines/runner host base world) {:binds [[root "/home/agent"]] :dir "/home/agent" :env {"PATH" "/usr/local/bin:/usr/bin:/bin"} :out out :err err}
                                                           ["sh" "-c" command])]
               [exit (str/trim (str out)) (str/trim (str err))]))
        hold (fn [n] (str "nohup python3 -c \"x=bytearray(b'1')*(" n "<<20); open('/tmp/ready','w').close(); import time; time.sleep(600)\" >/dev/null 2>&1 & while [ ! -e /tmp/ready ]; do sleep 0.1; done"))
        programs #(:programs (capacity/status room))]
    (machines/provide-capacity! host)
    (capacity/on-level! ::test #(when (= :programs (:capacity %)) (swap! levels conj (:level %))))
    (try
      (spindel/with-world (:ctx room) (registry/register! room))
      (is (nil? (programs)) "a room without programs holds nothing")
      (is (= [0 "300" ""] (sh (:ctx room) "python3 -c \"print(int(open('/proc/meminfo').readline().split()[1])>>10)\"")) "programs see the limit")
      (is (= [(* 300 mb) :ok] ((juxt :limit :level) (programs))))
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
          (is (= 0 (first (sh (:ctx fork) "grep -l 'time[.]sleep' /proc/[0-9]*/cmdline"))) "with what ran in the room")
          (is (= (* 900 mb) (:limit (:programs (capacity/status fork)))))
          (d/discard fork)))
      (testing "programs that were ended while they waited do not block the room"
        (capacity/set-limits! room {:programs (* 120 mb)})
        (let [[exit out err] (loop [n 0] (let [r (sh (:ctx room) "echo again; ls /tmp/state")] (if (and (= 137 (first r)) (< n 3)) (recur (inc n)) r)))]
          (is (= "again" out)) (is (not= 0 exit)) (is (str/includes? err "were ended"))))
      (finally
        (d/close-room! room)
        (capacity/on-level! ::test nil)
        (capacity/provide! :programs nil)
        (is (empty? (filter #(str/starts-with? (.getName ^java.io.File %) "a-") (.listFiles (io/file (System/getenv "CGROUP"))))) "a closed room holds nothing")
        (effects/close-host! host) (m/close-runtime! rt)))))
