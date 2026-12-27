(require '[ableger.gvisor :as m] '[clojure.string :as str])
(def rt (m/open-runtime {:runsc "/gvisor/runsc" :store "/tmp/m" :incremental? (some? (System/getenv "INCREMENTAL")) :flags ["--ignore-cgroups"]}))
(defn sh [x c] (let [t (System/nanoTime) r (m/step rt x {:seed :same :ms 60000 :command ["sh" "-c" c]})] (println (quot (- (System/nanoTime) t) 1000000) "ms" (:exit r) (str/trim (:out r)) (let [e (:err r)] (subs e 0 (min 400 (count e))))) (:machine r)))
(def root (m/boot! rt {:rootfs "/root-wine" :uid 1000 :gid 1000 :env {"HOME" "/w" "WINEPREFIX" "/w/p" "WINEDEBUG" "-all"} :cwd "/w"
                       :command ["sh" "-c" "wine /h.exe > /tmp/out 2>&1; echo exit $? >> /tmp/out; sleep 1000"] :ready ["grep" "-q" "n 3" "/tmp/out"] :ms 100000}))
(println "booted")
(reduce (fn [x _] (sh x "tail -1 /tmp/out; sleep 1.5; tail -1 /tmp/out")) root (range 6))
(m/close-runtime! rt) (shutdown-agents)
