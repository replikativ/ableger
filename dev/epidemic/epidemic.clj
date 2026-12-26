;; SMC over a simulator in machines, in Python and in Perl, against the same model in Clojure.
;; ALIASES=:foerster dev/run.sh $PWD/dev/epidemic/epidemic.clj -e N=100
(require '[ableger.foerster-test :as t] '[ableger.effects :as e] '[ableger.foerster :as mf] '[ableger.gvisor :as m]
         '[clojure.string :as str]
         '[org.replikativ.foerster.core :as infer :refer [sample observe]] '[org.replikativ.foerster.dist :as dist]
         '[org.replikativ.foerster.measure :as measure] '[org.replikativ.spindel.core :as sp :refer [task]])
(defn setting [k default] (or (some-> (System/getenv k) parse-long) default))
(def cases [1 3 2 6 7 13 18 27 33 39 42 35 30 21 17 10])
(defn native []
  (task (let [contagion (sample (dist/gamma 8.0 0.1) :id "contagion") recovery (sample (dist/beta 4.0 8.0) :id "recovery")]
          (loop [t 0 healthy 995 ill 5]
            (if (= t (count cases))
              [contagion recovery ill]
              (let [new (min healthy (sample (dist/poisson (+ 1e-9 (/ (* contagion healthy ill) 1000.0))) :id (str "new" t)))
                    well (min ill (sample (dist/poisson (+ 1e-9 (* recovery ill))) :id (str "well" t)))]
                (observe (dist/poisson (+ 0.1 (* 0.4 new))) (nth cases t) :id (str "seen" t))
                (recur (inc t) (- healthy new) (- (+ ill new) well))))))))
(defn cpu [] (/ (parse-long (second (re-find #"usage_usec (\d+)" (slurp "/sys/fs/cgroup/cpu.stat")))) 1e6))
(defn moments [r]
  (let [xs (map measure/get-value (measure/get-contexts r)) lw (vec (measure/get-log-weights r)) mx (reduce max lw)
        ws (map #(Math/exp (- % mx)) lw) z (reduce + ws)]
    (mapv (fn [i] (/ (reduce + (map #(* %1 (double (nth %2 i))) ws xs)) z)) (range 3))))
(defn show [what secs r more]
  (println (format "%-14s %6.1f s  evidence %7.2f  contagion %.3f  recovery %.3f  ill %5.1f  %s" what (double secs) (double (measure/log-marginal r))
                   (nth (moments r) 0) (nth (moments r) 1) (nth (moments r) 2) (str more))))
(defn timed [f] (let [t (System/nanoTime) r (f)] [(/ (- (System/nanoTime) t) 1e9) r]))
(let [n (setting "N" 100) runs (setting "RUNS" 3)
      rt (m/open-runtime {:runsc "/gvisor/runsc" :store "/tmp/m" :flags ["--ignore-cgroups"] :incremental? true :cgroup (System/getenv "CGROUP")})]
  (dotimes [i 3] (let [[s r] (timed #(t/infer! infer/smc-infer native 3000 {:seed i}))] (show "native 3000" s r "")))
  (dotimes [i runs] (let [[s r] (timed #(t/infer! infer/smc-infer native n {:seed i}))] (show (str "native " n) s r "")))
  (doseq [[what command mb] [["python" ["python3" "/epidemic/epidemic.py"] 0] ["perl" ["perl" "/epidemic/epidemic.pl"] 0] ["python 200 MB" ["python3" "/epidemic/epidemic.py"] 200]]
          i (range (if (zero? mb) runs 1))]
    (let [host (e/open-host rt {:max-live (setting "LIVE" 64)}) account (str "x" (hash [what i]))
          most (atom {:memory 0 :disk 0}) going (atom true)
          watch (future (while @going (try (let [u (:held (m/usage rt account)) d (:held (m/disk rt account))]
                                             (swap! most #(-> % (update :memory max u) (update :disk max d)))) (catch Exception _)) (Thread/sleep 300)))
          start (e/start host {:rootfs "/" :command command :account account :env {"PYTHONDONTWRITEBYTECODE" 1 "MB" mb}
                               :mounts {"/w/resources/ableger/guest" "/guest" "/w/dev/epidemic" "/epidemic"}})
          c0 (cpu) [s r] (timed #(t/infer! infer/smc-infer (mf/model start) n {:seed i}))]
      (reset! going false) @watch
      (show (str what " " n) s r (merge (e/counts host) {:processor-seconds (long (- (cpu) c0))} (update-vals @most #(quot % 1048576))))
      (e/close-host! host))))
(shutdown-agents) (System/exit 0)
