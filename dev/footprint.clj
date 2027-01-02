;; One measurement per dev/run.sh container. See README for the comparison.
(require '[ableger.backend :as b]
         '[ableger.effects :as e]
         '[ableger.foerster-test :as t]
         '[ableger.gvisor :as m]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[org.replikativ.foerster.core :as infer :refer [sample observe]]
         '[org.replikativ.foerster.dist :as dist]
         '[org.replikativ.spindel.core :refer [task]]
         '[org.replikativ.foerster.measure :as measure])

(defn setting [key fallback] (parse-long (or (System/getenv key) (str fallback))))
(def cg (System/getenv "CGROUP"))
(defn memory [file] (parse-long (str/trim (slurp (io/file cg file)))))

(defn metered [rt totals]
  (let [backend (b/->GVisor rt)]
    (reify b/Backend
      (start! [_ opts] (b/start! backend (assoc opts :account "trial")))
      (freeze! [_ live]
        (let [snap (b/freeze! backend live)
              dir (io/file (:machines rt) (:id snap) "image")
              ;; Count each new image before it can be discarded. The base files
              ;; are hard links to previously counted data.
              files (or (.listFiles dir) (throw (ex-info "Missing checkpoint image" {:dir dir})))
              sizes (into {} (for [f files
                                   :when (not (str/starts-with? (.getName f) "base_"))]
                               [(.getName f) (.length f)]))]
          (swap! totals #(merge-with + % sizes))
          snap))
      (restore! [_ snap] (b/restore! backend snap))
      (end! [_ live] (b/end! backend live))
      (discard! [_ snap] (b/discard! backend snap))
      (resource-error [_ live] (b/resource-error backend live)))))

(defn native-walk []
  (task
   (loop [i 0 x 0.0]
     (if (= i 4)
       x
       (let [next-x (sample (dist/normal x 1.0) :id (str "x" i))]
         (observe (dist/normal next-x 0.5) (nth [0.8 1.9 2.7 4.1] i) :id (str "y" i))
         (recur (inc i) next-x))))))

(defn profile [rt trial]
  (let [totals (atom {}) n (setting "N" 24) live (setting "LIVE" 12) seed (setting "SEED" 0)
        host (e/open-host (metered rt totals) {:max-live live})]
    (try
      (binding [t/*host* host]
        (let [model (if (= trial "native") native-walk (t/walk-model (= trial "host")))
              r (t/infer! infer/smc-infer model n {:seed seed :resample-threshold ##Inf})]
          (prn {:particles n :live-limit live :seed seed :trial trial
                :mean (t/mean r) :log-evidence (measure/log-marginal r)
                :counts (e/counts host) :peak-bytes (memory "memory.peak")
                :container-peak-bytes (memory "../memory.peak")
                :image-bytes @totals :total-bytes (reduce + (vals @totals))})))
      (finally (e/close-host! host)))))

(defn idle [rt walk?]
  (let [live (atom [])
        opts {:rootfs "/" :account "trial" :reseed :same
              :env {"PYTHONDONTWRITEBYTECODE" "1"}
              :mounts {"/w/resources/ableger/guest" "/guest" "/w/foerster/test/ableger" "/test"}
              :command (if walk? ["python3" "/test/walk.py" "walk"] ["sleep" "500"])}]
    (try
      (let [root (m/start-live! rt opts)
            _ (swap! live conj root)
            _ (when walk?
                (when-not (.readLine (io/reader (:out root)))
                  (throw (ex-info "Missing initial question" {}))))
            snap (m/freeze-live! rt root)]
        (try
          (Thread/sleep 250)
          (let [before (memory "memory.current")]
            (dotimes [_ 8] (swap! live conj (m/continue-live! rt snap)))
            (Thread/sleep 250)
            (let [after (memory "memory.current")]
              (when-not (every? #(m/running? rt (:id %)) @live)
                (throw (ex-info "An idle sandbox exited during measurement" {})))
              (prn {:guest (first (:command opts)) :root before :with-eight after
                    :bytes-per-copy (/ (- after before) 8.0)})))
          (finally (m/discard! rt snap))))
      (finally (run! #(m/end! rt %) @live)))))

(let [rt (m/open-runtime {:runsc (System/getenv "RUNSC") :store "/tmp/m" :cgroup cg
                          :incremental? (some? (System/getenv "INCREMENTAL"))
                          :flags ["--ignore-cgroups" "--platform=systrap"]})]
  (try
    (let [trial (System/getenv "TRIAL")]
      (case trial
        "sleep" (idle rt false)
        "python" (idle rt true)
        ("guest" "host" "native") (profile rt trial)))
    (finally (m/close-runtime! rt) (shutdown-agents))))
