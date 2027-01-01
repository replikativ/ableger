(ns ableger.shell-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [ableger.effects :as effects]
            [ableger.gvisor :as m]
            [ableger.shell :as shell])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- directory [] (.toFile (Files/createTempDirectory "shell" (into-array FileAttribute []))))
(def ^:dynamic *host* nil)
(use-fixtures :each
  (fn [f]
    (let [rt (m/open-runtime {:runsc (System/getenv "RUNSC") :flags ["--ignore-cgroups"] :store (str (directory))
                              :incremental? (some? (System/getenv "INCREMENTAL"))})
          host (effects/open-host rt)]
      (try (binding [*host* host] (f)) (finally (try (effects/close-host! host) (finally (m/close-runtime! rt))))))))

(defn- open [] (shell/open *host* (shell/base! (directory) (str (System/getProperty "user.dir") "/resources/ableger/guest"))))
(defn- sh [session root command & [opts]]
  (-> (shell/run session (merge {:root root :at "/home/agent" :dir "/home/agent" :env {"PATH" "/usr/local/bin:/usr/bin:/bin"}} opts)
                 ["sh" "-c" command])
      (update :out #(String. ^bytes %)) (update :err #(String. ^bytes %))))

(deftest files-go-both-ways
  (let [root (directory)
        _ (do (spit (io/file root "a.txt") "one") (spit (io/file root "old") "x") (.mkdirs (io/file root "target")) (spit (io/file root "target/skipped") "s"))
        r (sh (open) root "cat a.txt; ls target 2>&1; echo two > a.txt; mkdir -p deep/er && echo 3 > deep/er/b; rm old; echo oops >&2; mkdir target; echo k > target/kept; exit 3"
              {:skip #{"target"}})]
    (is (= 3 (:exit r))) (is (= "oops\n" (:err r))) (is (re-find #"^one" (:out r))) (is (not (re-find #"skipped" (:out r))))
    (is (= "two\n" (slurp (io/file root "a.txt")))) (is (= "3\n" (slurp (io/file root "deep/er/b"))))
    (is (not (.exists (io/file root "old")))) (is (not (.exists (io/file root "target/kept"))))
    (testing "what changes here is there for the next command, and builds stay there"
      (spit (io/file root "a.txt") "three") (io/delete-file (io/file root "deep/er/b"))
      (is (= "threek\n0\n" (:out (sh (:session r) root "cat a.txt; cat target/kept; ls deep/er | wc -l" {:skip #{"target"}})))))))

(deftest programs-go-on-and-fork
  (let [root (directory)
        server "import http.server,json\nn=[0]\nclass H(http.server.BaseHTTPRequestHandler):\n def do_GET(s):\n  n[0]+=1; b=str(n[0]).encode(); s.send_response(200); s.send_header('Content-Length',str(len(b))); s.end_headers(); s.wfile.write(b)\n def log_message(s,*a): pass\nhttp.server.HTTPServer(('127.0.0.1',8000),H).serve_forever()\n"
        _ (spit (io/file root "server.py") server)
        get "python3 -c \"import urllib.request as u; print(u.urlopen('http://127.0.0.1:8000').read().decode())\""
        s (:session (sh (open) root "python3 server.py >/tmp/log 2>&1 & sleep 1"))
        a (sh s root get) b (sh (:session a) root get)
        other (directory) _ (spit (io/file other "server.py") server)
        forked (sh (:session a) other get)]
    (is (= ["1\n" "2\n"] [(:out a) (:out b)]))
    (is (= "2\n" (:out forked)) "the fork goes on from where it was forked")
    (is (= "3\n" (:out (sh (:session b) root get))))))

(deftest a-command-can-fail
  (let [root (directory) s (open)]
    (is (= 124 (:exit (sh s root "echo partly; sleep 60" {:ms 500}))))
    (is (= "partly\n" (:out (sh s root "echo partly; sleep 60" {:ms 500}))))
    (is (= 127 (:exit (shell/run s {:root root :at "/p" :dir "/p" :env {}} ["/no/such"]))))
    (is (= "x" (:out (sh s root "cat" {:in (.getBytes "x")}))))))

(deftest programs-in-the-background
  (let [root (directory)
        s (open)
        {:keys [exit background session]} (sh s root "echo started; sleep 100" {:background? true})]
    (is (= 0 exit))
    (is (= "started\n" (:out (sh session root (str "cat " (:log background))))))
    (is (= 0 (:exit (sh session root (str "kill -0 " (:process background))))))
    (is (= 1 (:exit (sh (:session (sh session root (str "kill " (:process background)))) root (str "sleep 0.2; kill -0 " (:process background) " 2>/dev/null")))))
    (testing "one that fails at once says so"
      (let [r (sh s root "echo no; exit 3" {:background? true})]
        (is (= [3 "no\n" nil] ((juxt :exit :err :background) r)))))))
