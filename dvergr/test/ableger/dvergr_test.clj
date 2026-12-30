(ns ableger.dvergr-test
  "The programs of a room in machines, and what they hold. See dev/test.sh."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [dvergr.agent.process :as process]
            [dvergr.discourse :as d]
            [dvergr.room.capacity :as capacity]
            [dvergr.room.registry :as registry]
            [dvergr.room.store.memory :as store]
            [dvergr.rooms.forks :as forks]
            [dvergr.runtime.ctx :as rctx]
            [dvergr.substrate.paths :as paths]
            [ableger.dvergr :as ableger]
            [ableger.shell :as shell]
            [dvergr.intake.network :as network]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.io ByteArrayOutputStream File]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent CountDownLatch TimeUnit]))

(def mb 1048576)
(defn- directory [] (.toFile (Files/createTempDirectory "room" (into-array FileAttribute []))))

(defn- readable!
  "`directory` with all in it, for the user of a machine too. These tests run with umask 077."
  [directory]
  (doseq [^File f (file-seq (io/file directory)) :when (not (Files/isSymbolicLink (.toPath f)))]
    (.setReadable f true false)
    (when (.isDirectory f) (.setExecutable f true false))))

(deftest the-programs-of-a-room-share-its-limit
  (let [{:keys [settings close! end! session continue! spent]}
        (ableger/open! {:runsc (System/getenv "RUNSC") :store (str (directory)) :cgroup (System/getenv "CGROUP")
                        :account-memory (* 300 mb) :account-cpus 2 :incremental? (some? (System/getenv "INCREMENTAL"))})
        room (d/make-room {:id :programs :ctx (rctx/world) :store (store/make)}) root (str (directory)) levels (atom [])
        sh (fn [world command & [installed]]
             (let [out (ByteArrayOutputStream.) err (ByteArrayOutputStream.)
                   exit ((:run (settings world)) {:binds [[root "/home/agent"]] :dir "/home/agent" :env {"PATH" "/usr/local/bin:/usr/bin:/bin"} :out out :err err :installed installed}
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
      (testing "what they used is known by room"
        (let [{:keys [cpu-us byte-seconds disk]} (get (spent) (capacity/account (:ctx room)))]
          (is (pos? cpu-us)) (is (nat-int? byte-seconds)) (is (nat-int? (or disk 0)))))
      (testing "programs read the packages of their project, and see no others"
        (let [store (io/file (str (paths/path "packages"))) mine (io/file store "python-1/greet")]
          (.mkdirs mine) (.mkdirs (io/file store "python-2"))
          (spit (io/file mine "__init__.py") "def hello(): return 'hello'")
          (readable! (io/file store "python-1"))
          (is (= [0 "hello" ""] (sh (:ctx room) "PYTHONPATH=/packages/python python3 -c 'import greet; print(greet.hello())'" {"/packages/python" (str (io/file store "python-1"))})))
          (is (= [1 "" ""] (sh (:ctx room) "touch /packages/python/greet/x 2>/dev/null")))
          (is (not= 0 (first (sh (:ctx room) "ls /installed"))))
          (testing "and none that it does not ask for any more"
            (let [node (io/file store "node-1/node_modules") at {"/home/agent/node_modules" (str node)}]
              (.mkdirs (io/file node "left-pad"))
              (readable! (io/file store "node-1"))
              (is (= [0 "left-pad" ""] (sh (:ctx room) "ls node_modules" at)))
              (is (= [0 "left-pad" ""] (sh (:ctx room) "mkdir -p /home/agent/b; ls node_modules" (assoc at "/home/agent/b/node_modules" (str node)))))
              (is (= [0 "" ""] (sh (:ctx room) "test ! -e node_modules" nil)) "gone")
              (sh (:ctx room) "true" {"/packages/python" (str (io/file store "python-1"))})
              (is (= [0 "" ""] (sh (:ctx room) "test ! -e /packages/python/greet" nil)) "also for Python")))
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
          (is (str/starts-with? out "again"))
          ;; with machines that load their memory as they use it, a short command may be over before that is too much
          (is (or (and (= "again" out) (not= 0 exit) (str/includes? err "were ended"))
                  (= [0 "again\n/tmp/state" ""] [exit out err])) (pr-str [exit out err]))))
      (testing "a later world goes on with them, and the host can end them"
        (capacity/set-limits! room {:programs nil})
        (sh (:ctx room) "echo kept > /tmp/state; sleep 600 &")
        (let [later (rctx/world)]
          (continue! later (session (:ctx room)))
          (is (= [0 "kept" ""] (sh later "cat /tmp/state")))
          (end! later)
          (is (= [0 "kept" ""] (sh (:ctx room) "cat /tmp/state")) "each room has its own")
          (end! (:ctx room))
          (is (nil? (programs)))
          (is (= 0 (first (sh (:ctx room) "true"))))))
      (finally
        (d/close-room! room)
        (capacity/on-level! ::test nil)
        (is (empty? (filter #(str/starts-with? (.getName ^java.io.File %) "a-") (.listFiles (io/file (System/getenv "CGROUP"))))) "a closed room holds nothing")
        (close!)))))

(deftest forks-can-run-at-the-same-time-from-one-machine
  (let [{:keys [settings close!]} (ableger/open! {:runsc (System/getenv "RUNSC") :store (str (directory)) :cgroup (System/getenv "CGROUP")
                                                  :account-memory (* 300 mb) :incremental? (some? (System/getenv "INCREMENTAL"))})
        room (d/make-room {:id :parallel :ctx (rctx/world) :store (store/make)})
        world (:ctx room)
        sh (fn [w command]
             (let [out (ByteArrayOutputStream.) err (ByteArrayOutputStream.)
                   exit ((:run (settings w)) {:binds [[(str (directory)) "/home/agent"]] :dir "/home/agent"
                                              :env {"PATH" "/usr/local/bin:/usr/bin:/bin"} :out out :err err}
                                             ["sh" "-c" command])]
               [exit (str/trim (str out)) (str/trim (str err))]))]
    (try
      (spindel/with-world world (registry/register! room))
      (is (= [0 "" ""] (sh world "echo parent > /tmp/state")))
      (let [a (spindel/with-world world (forks/fork! room))
            b (spindel/with-world world (forks/fork! room))]
        (try
          ;; Neither fork can get past this point until both have entered shell/run.
          ;; Do not depend on the scheduler or the speed of the guest.
          (let [run shell/run both (java.util.concurrent.CountDownLatch. 2)]
            (with-redefs [shell/run (fn [session opts argv]
                                      (.countDown both)
                                      (when-not (.await both 10 java.util.concurrent.TimeUnit/SECONDS)
                                        (throw (ex-info "The forks queued behind each other" {})))
                                      (run session opts argv))]
              (let [left (future (sh (:ctx a) "cat /tmp/state; echo left > /tmp/state"))
                    right (future (sh (:ctx b) "cat /tmp/state; echo right > /tmp/state"))]
                (is (= [0 "parent" ""] @left))
                (is (= [0 "parent" ""] @right)))))
          (is (= [0 "left" ""] (sh (:ctx a) "cat /tmp/state")))
          (is (= [0 "right" ""] (sh (:ctx b) "cat /tmp/state")))
          (is (= [0 "parent" ""] (sh world "cat /tmp/state")))
          (is (apply = (map #(capacity/account (:ctx %)) [room a b])))
          (testing "two commands of one fork take turns"
            (let [append #(sh (:ctx a) "x=$(cat /tmp/state); sleep 0.1; echo ${x}x > /tmp/state")
                  first-call (future (append))
                  second-call (future (append))]
              (is (= [0 "" ""] @first-call @second-call))
              (is (= [0 "leftxx" ""] (sh (:ctx a) "cat /tmp/state")))))
          (testing "a stopped command leaves its fork at the previous machine"
            (let [entered (promise) status (atom :running)]
              (with-redefs [shell/run (fn [& _] (deliver entered true) @(promise))]
                (let [work (future (binding [process/*current-process* {:status-signal status}]
                                     (sh (:ctx a) "echo cancelled > /tmp/state")))]
                  (is (deref entered 10000 false))
                  (reset! status :aborted)
                  (is (= [130 "" ""] (deref work 10000 nil)))))
              (is (= [0 "leftxx" ""] (sh (:ctx a) "cat /tmp/state")))))
          (finally (d/discard a) (d/discard b))))
      (finally (d/close-room! room) (close!)))))

(deftest the-programs-of-a-room-outlive-the-server
  (let [store (str (directory)) archive {:backend :file :path (str (directory) "/archive") :id #uuid "6b0c5a0e-3a52-4f54-9f0e-0f4a7a5f1c11"}
        open! #(ableger/open! {:runsc (System/getenv "RUNSC") :store % :cgroup (System/getenv "CGROUP") :archive archive
                               :account-memory (* 500 mb) :incremental? (some? (System/getenv "INCREMENTAL"))})
        sh (fn [{:keys [settings]} world root command]
             (let [out (ByteArrayOutputStream.) err (ByteArrayOutputStream.)
                   exit ((:run (settings world)) {:binds [[root "/home/agent"]] :dir "/home/agent" :env {"PATH" "/usr/local/bin:/usr/bin:/bin"} :out out :err err}
                                                 ["sh" "-c" command])]
               [exit (str/trim (str out)) (str/trim (str err))]))
        root #(let [d (str (directory))] (spit (io/file d "a.txt") "a") d)
        counter "nohup python3 -c \"import os,time\nn=0\nwhile 1:\n n+=1; open('/tmp/m','w').write(str(n)); os.replace('/tmp/m','/tmp/n'); time.sleep(0.05)\" >/dev/null 2>&1 & sleep 1"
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
  (let [{:keys [settings close!]} (ableger/open! {:runsc (System/getenv "RUNSC") :store (str (directory)) :cgroup (System/getenv "CGROUP") :incremental? (some? (System/getenv "INCREMENTAL"))})
        room (d/make-room {:id :disk :ctx (rctx/world) :store (store/make)}) root (str (directory))
        sh (fn [& argv] (let [out (ByteArrayOutputStream.) err (ByteArrayOutputStream.)
                              exit ((:run (settings (:ctx room))) {:binds [[root "/home/agent"]] :dir "/home/agent" :env {"PATH" "/usr/local/bin:/usr/bin:/bin"} :out out :err err} argv)]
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

(deftest the-programs-can-be-those-of-another-root
  (let [base (assoc-in (shell/base! (directory) (directory)) [:mounts (str (doto (directory) (-> (io/file "name") (spit "mine")) readable!))] "/home/own")
        {:keys [settings close!]} (ableger/open! {:runsc (System/getenv "RUNSC") :store (str (directory)) :cgroup (System/getenv "CGROUP")
                                                  :base (update base :mounts #(into {} (remove (comp #{"/guest"} val)) %))})
        room (d/make-room {:id :base :ctx (rctx/world) :store (store/make)}) root (str (directory))]
    (try
      (spindel/with-world (:ctx room) (registry/register! room))
      (doseq [[how binds] {:run [[root "/home/agent"]] :once [[root root]]}
              :let [out (ByteArrayOutputStream.) err (ByteArrayOutputStream.)]]
        (is (= [0 "mine" ""] [((how (settings (:ctx room))) {:binds binds :dir (second (first binds)) :env {"PATH" "/usr/local/bin:/usr/bin:/bin"} :out out :err err} ["cat" "/home/own/name"])
                              (str out) (str err)]) how))
      (finally (d/close-room! room) (close!)))))

(deftest a-room-can-have-files-of-its-own
  (let [image (fn [name] (let [place (doto (directory) (-> (io/file "say") (spit (str "#!/bin/sh\necho " name " $COLOR\n"))) readable!)]
                           (.setExecutable (io/file place "say") true false)
                           (-> (shell/base! (directory) (directory)) (assoc :env {"COLOR" name "PATH" "/home/own:/usr/bin"})
                               (update :mounts #(into {(str place) "/home/own"} (remove (comp #{"/guest"} val)) %)))))
        {:keys [settings close! end!]} (ableger/open! {:runsc (System/getenv "RUNSC") :store (str (directory)) :cgroup (System/getenv "CGROUP")})
        rooms (mapv #(d/make-room {:id % :ctx (rctx/world) :store (store/make)}) [:red :blue]) root (str (directory))
        say (fn [how room base env]
              (let [out (ByteArrayOutputStream.)]
                [((how (settings (:ctx room) {:base base})) {:binds [[root "/home/agent"]] :dir "/home/agent" :env (merge {"PATH" "/usr/local/bin:/usr/bin:/bin"} env) :out out :err out} ["say"])
                 (str/trim (str out))]))
        [red blue] (map image ["red" "blue"])]
    (try
      (doseq [r rooms] (spindel/with-world (:ctx r) (registry/register! r)))
      (doseq [how [:run :once]]
        (is (= [[0 "red red"] [0 "blue blue"]] (mapv #(say how %1 %2 {}) rooms [red blue])) how)
        (is (= [0 "red green"] (say how (first rooms) red {"COLOR" "green"})) "a command decides about its own variables"))
      (testing "what runs keeps its files until it ends"
        (is (= "red" (first (str/split (second (say :run (first rooms) blue {})) #" "))))
        ;; what is frozen does not come back either
        (shell/frozen (ableger/session (:ctx (first rooms))))
        (end! (:ctx (first rooms)))
        (is (str/ends-with? (second (say :run (first rooms) blue {})) "blue blue")))
      (finally (run! d/close-room! rooms) (close!)))))

(deftest a-sandbox-that-dies-takes-little-with-it
  (let [{:keys [settings session close!]} (ableger/open! {:runsc (System/getenv "RUNSC") :store (str (directory)) :cgroup (System/getenv "CGROUP") :incremental? (some? (System/getenv "INCREMENTAL"))})
        room (d/make-room {:id :dies :ctx (rctx/world) :store (store/make)}) root (str (directory)) world (:ctx room)
        sh (fn [& argv]
             (let [out (ByteArrayOutputStream.) err (ByteArrayOutputStream.)]
               [((:run (settings world)) {:binds [[root "/home/agent"]] :dir "/home/agent" :env {"PATH" "/usr/local/bin:/usr/bin:/bin"} :out out :err err} argv)
                (str/trim (str out)) (str/trim (str err))]))
        ;; all sandboxes of this room, as a computer without memory would
        kill! (fn [] (doseq [f (file-seq (io/file (System/getenv "CGROUP") (str "a-" (capacity/account world)))) :when (= "cgroup.procs" (.getName ^File f))
                             pid (str/split-lines (slurp f)) :when (seq pid)]
                       (some-> (.orElse (java.lang.ProcessHandle/of (parse-long pid)) nil) .destroyForcibly))
                (Thread/sleep 500))]
    (try
      (spindel/with-world world (registry/register! room))
      (is (= [0 "" ""] (sh "sh" "-c" "echo 1 >/tmp/n; sleep 777 >/dev/null 2>&1 &")))
      (testing "while it waits, the next command goes on from what was frozen"
        (shell/frozen (session world))
        (kill!)
        (is (= [0 "1\nsleep 777" ""] (sh "sh" "-c" "cat /tmp/n; cat /proc/[0-9]*/cmdline | tr '\\0' ' ' | grep -o 'sleep 77[7]'"))))
      (testing "during a command, only that is lost"
        (let [r (future (sh "sh" "-c" "echo 2 >/tmp/n; sleep 60"))]
          (Thread/sleep 3000) (kill!)
          (let [[exit _ err] @r] (is (= 137 exit)) (is (re-find #"machine of this workspace stopped .* goes on" err))))
        (is (= [0 "1\nsleep 777" ""] (sh "sh" "-c" "cat /tmp/n; cat /proc/[0-9]*/cmdline | tr '\\0' ' ' | grep -o 'sleep 77[7]'"))))
      (testing "before it was frozen, the workspace starts anew and says so"
        (with-redefs [ableger.effects/freeze-soon! (constantly nil)] (sh "true"))
        (kill!)
        (let [[exit out err] (sh "sh" "-c" "cat /tmp/n 2>/dev/null; echo new")]
          (is (= [0 "new"] [exit out])) (is (re-find #"their machine failed" err))))
      (finally (d/close-room! room) (close!)))))

(deftest the-last-of-the-disk-is-not-for-programs
  (let [{:keys [settings close!]} (ableger/open! {:runsc (System/getenv "RUNSC") :store (str (directory)) :cgroup (System/getenv "CGROUP") :disk-reserve (quot Long/MAX_VALUE 2)})
        room (d/make-room {:id :last :ctx (rctx/world) :store (store/make)}) root (str (directory))]
    (try
      (spindel/with-world (:ctx room) (registry/register! room))
      (doseq [[how binds] {:run [[root "/home/agent"]] :once [[root root]]}
              :let [err (ByteArrayOutputStream.)]]
        (is (= 122 ((how (settings (:ctx room))) {:binds binds :dir (second (first binds)) :env {"PATH" "/usr/local/bin:/usr/bin:/bin"} :out (ByteArrayOutputStream.) :err err} ["true"])) how)
        (is (str/includes? (str err) "no room on the server's disk") how))
      (finally (d/close-room! room) (close!)))))

(deftest programs-of-a-room-reach-what-its-policy-allows
  (let [{:keys [settings close! session continue! save! load!]}
        (ableger/open! {:runsc (System/getenv "RUNSC") :store (str (directory)) :cgroup (System/getenv "CGROUP") :incremental? (some? (System/getenv "INCREMENTAL"))})
        room (d/make-room {:id :net :ctx (rctx/world) :store (store/make)}) other (d/make-room {:id :other :ctx (rctx/world) :store (store/make)})
        root (str (directory)) policies (atom {})
        revoked (CountDownLatch. 2)
        in (fn [room world]
             (settings world {:network #(let [policy (get @policies (:id room))]
                                          (when (and (= :net (:id room)) (= {} policy)) (.countDown revoked))
                                          policy)}))
        env {"PATH" "/usr/local/bin:/usr/bin:/bin"}
        sh (fn [room world command]
             (let [out (ByteArrayOutputStream.) err (ByteArrayOutputStream.)
                   exit ((:run (in room world)) {:binds [[root "/home/agent"]] :dir "/home/agent" :env env :out out :err err} ["sh" "-c" command])]
               [exit (str/trim (str out)) (str/trim (str err))]))
        ;; the reason that the gate gives, or what the registry has
        ask "python3 -c \"import urllib.request as u,urllib.error as e
try: print(u.urlopen('http://127.0.0.1:8899/ms',timeout=5).read().decode())
except e.HTTPError as x: print(x.code, x.reason)
except Exception as x: print('nothing')\""
        connect "python3 -c \"import http.client as h
c=h.HTTPSConnection('127.0.0.1',8899,timeout=5); c.set_tunnel('%s',443)
try: c.connect()
except Exception as x: print(x)\""]
    (with-redefs [network/shared-cache (network/open-cache {:directory (directory) :registries []})]
      (try
        (doseq [r [room other]] (spindel/with-world (:ctx r) (registry/register! r)))
        (is (= "nothing" (second (sh room (:ctx room) ask))) "no network by itself")
        (swap! policies assoc :net {:packages? true})
        (is (= "404 Not Found" (second (sh room (:ctx room) ask))))
        (is (str/includes? (second (sh room (:ctx room) (format connect "example.com"))) "403 Programs here may not connect to example.com"))
        (testing "nor to the server, whatever is allowed"
          (swap! policies assoc :net {:hosts :any})
          (is (str/includes? (second (sh room (:ctx room) (format connect "localhost"))) "not on the public internet"))
          (is (str/includes? (second (sh room (:ctx room) ask)) "403 Programs here may not get packages")))
        (testing "what still runs hears of a change without another command"
          (swap! policies assoc :net {:packages? true})
          ;; The guest makes requests in sequence. After writing the first denial it asks
          ;; once more to acknowledge the write. No intervening shell command may refresh
          ;; the gate's policy, or this would test the next command instead of the live one.
          (let [probe (str "ask() { " (str/replace ask "'" "'\\''") "; }; "
                           "while :; do ask > /tmp/new; mv /tmp/new /tmp/said; "
                           "if grep -q ^403 /tmp/said; then ask; exit; fi; sleep 0.2; done")]
            (is (= "404 Not Found"
                   (second (sh room (:ctx room)
                               (str "nohup sh -c '" probe "' >/dev/null 2>&1 & "
                                    "timeout 15 sh -c 'until test -s /tmp/said; do sleep 0.1; done' && cat /tmp/said"))))))
          (swap! policies assoc :net {})
          (is (.await revoked 15 TimeUnit/SECONDS) "the running guest observed revocation before another command")
          (is (= "403 Programs here may not get packages" (second (sh room (:ctx room) "cat /tmp/said")))))
        (testing "a fork has the network of its room, and programs that go on elsewhere that of the other room"
          (swap! policies assoc :net {:packages? true})
          (let [fork (spindel/with-world (:ctx room) (forks/fork! room))]
            (is (= "404 Not Found" (second (sh room (:ctx fork) ask))))
            (d/discard fork))
          (save! (:ctx room) "moves")
          (is (load! (:ctx other) "moves"))
          (is (= "nothing" (second (sh other (:ctx other) ask))))
          (continue! (:ctx other) (session (:ctx room)))
          (is (= "nothing" (second (sh other (:ctx other) ask))) "without a file in between too")
          (swap! policies assoc :other {:hosts #{"example.com"}})
          (is (= "403 Programs here may not get packages" (second (sh other (:ctx other) ask)))))
        (testing "a policy that allows less replaces one that allowed more"
          (sh room (:ctx room) ask)
          ((:run (settings (:ctx room))) {:binds [[root "/home/agent"]] :dir "/home/agent" :env env} ["true"])
          ;; the socket is still there
          (is (= "403 Programs here may not get packages"
                 (second (let [out (ByteArrayOutputStream.)]
                           [((:run (settings (:ctx room))) {:binds [[root "/home/agent"]] :dir "/home/agent" :env env :out out} ["sh" "-c" ask]) (str/trim (str out))])))))
        (testing "a program that is alone, such as one that installs packages"
          (let [work (directory) tools (directory) out (ByteArrayOutputStream.)
                close-gate! (network/open! {:socket (io/file tools "proxy") :policy (constantly {:packages? true})})
                once (:once (in room (:ctx room)))
                run (fn [command & [more]] (once (merge {:binds [[(str work) "/install"]] :reads {(str tools) "/tools"} :dir "/install" :env env :out out :err out} more) ["sh" "-c" command]))]
            (is (= 3 (run "echo made > here; mkdir d; echo x > /tools/x; ls /home/agent /network; exit 3")))
            (is (= "made\n" (slurp (io/file work "here"))))
            (is (= ["proxy"] (vec (.list tools))) "it reads its tools")
            (is (= 0 (run "python3 -c \"import socket; s=socket.socket(socket.AF_UNIX); s.connect('/tools/proxy'); s.sendall(b'GET /ms HTTP/1.1'+bytes([13,10,13,10])); print(s.recv(99))\"")))
            (is (str/includes? (str out) "404 Not Found"))
            (is (= 124 (run "sleep 60" {:timeout-ms 500})))
            (capacity/set-limits! room {:program-files (* 50 mb)})
            (is (= 1 (run "head -c 100000000 /dev/zero > big")) "also when it is done before anybody looks")
            (is (str/includes? (str out) "more than the 50 MB"))
            (is (= 0 (run "rm big")))
            (capacity/set-limits! room {:program-files nil})
            (is (= 1 (run "yes | head -c 300000000; sleep 30")) "one that prints without end is ended")
            (close-gate!)))
        (finally (run! d/close-room! [room other]) (close!))))))

(deftest busy-is-not-a-lost-session
  (doseq [thawed? [true false]]
    (is (= :pool-busy
           (#'ableger/failure
            #(deref (future (throw (ex-info "Busy" {:type :ableger.gvisor/pool-busy}))))
            thawed?)))))
