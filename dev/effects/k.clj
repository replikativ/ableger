(require '[machines.gvisor :as m] '[clojure.data.json :as json] '[org.replikativ.foerster.core :as infer :refer [sample observe]] '[org.replikativ.foerster.dist :as dist] '[org.replikativ.foerster.measure :as me] '[org.replikativ.spindel.core :as sp :refer [task]])
(def rt (m/open-runtime {:runsc "/gvisor/runsc" :store "/tmp/m" :flags ["--ignore-cgroups"]}))
(defn boot [f] (m/boot! rt {:rootfs "/" :command ["python3" f] :env {"PYTHONDONTWRITEBYTECODE" 1} :mounts {"/k" "/k"} :ready ["test" "-p" "/tmp/answer"]}))
(defn go [k & v] (let [{:keys [out err machine]} (m/step rt k {:seed :same :ms 20000 :command (into ["python3" "/k/k.py"] (map json/write-str v))})] [(try (json/read-str out) (catch Exception _ (throw (ex-info err {})))) machine]))
(defn d [[k a b]] (case k "normal" (dist/normal a b)))
;; the handler: guest effects become Foerster effects of this task
(defn program [root] (fn [] (task
  (loop [[[op a b c] k] (go root)]
    (case op
      "sample" (let [v (if (= a "flip") (< (sample (dist/uniform 0 1)) b) (sample (d [a b c])))] (recur (go k v)))
      "observe" (do (observe (d a) b) (recur (go k nil)))
      "return" a)))))
(defn infer [f n seed stat]
  (let [root (boot f) w (sp/world) t (System/nanoTime) mu (sp/with-world w (sp/value (infer/smc-infer (program root) n {:seed seed}) 400000 ::timeout))]
    (sp/release-world! w)
    (if (= mu ::timeout) (println f "timeout")
      (let [xs (mapv me/get-value (me/get-contexts mu)) lw (vec (me/get-log-weights mu)) mx (reduce max lw) ws (mapv #(Math/exp (- % mx)) lw)]
        (println f n :mean (/ (reduce + (map * ws (map stat xs))) (reduce + ws)) :log-evidence (me/log-marginal mu) :distinct (count (distinct xs)) :secs (/ (- (System/nanoTime) t) 1e9) :steps (dec (count (m/machines rt))))))
    (run! #(m/discard! rt %) (m/machines rt))))
(let [[r k] (go (boot "/k/walk.py"))] (println "asks" r) (println "same continuation, three answers:" (mapv #(first (go k %)) [0.0 1.0 -5.0])))
(run! #(m/discard! rt %) (m/machines rt))
(infer "/k/walk.py" 60 1 peek) (infer "/k/walk.py" 60 2 peek)
(infer "/k/geo.py" 100 1 identity) (infer "/k/geo.py" 100 2 identity)
(let [p (map (fn [n] [n (* (Math/pow 0.5 (inc n)) (/ (Math/exp (* -0.5 (- n 3) (- n 3))) (Math/sqrt (* 2 Math/PI))))]) (range 40)) z (reduce + (map second p))] (println "exact geo mean" (/ (reduce + (map #(apply * %) p)) z) "log evidence" (Math/log z)))
(m/close-runtime! rt) (shutdown-agents) (System/exit 0)
