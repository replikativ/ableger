(require '[ableger.gvisor :as m] '[clojure.string :as str])
(def rt (m/open-runtime {:runsc "/gvisor/runsc" :store "/tmp/m" :flags ["--ignore-cgroups"]}))
(def env {"PATH" "/opt/wine-stable/bin:/usr/bin:/bin" "WINEARCH" "wow64" "HOME" "/w" "WINEPREFIX" "/w/p" "WINEDEBUG" "err+all,fixme-all,+seh"})
(try (let [root (m/boot! rt {:rootfs "/root-wine" :uid 1000 :gid 1000 :env env :cwd "/w" :command ["bash" "-c" "sleep 1000"] :ready ["true"] :ms 60000})]
       (doseq [e ["h64" "h32"]] (let [r (m/step rt root {:seed :same :ms 60000 :env env :command ["bash" "-c" (str "timeout 25 wine /w/" e ".exe 2>&1 | grep -vE \"preloader|try_map\" | cut -c1-160 | head -14")]})] (println e (:exit r) (:out r) (:err r)))))
     (catch Throwable e (println "FAILED" (ex-message e) (ex-data e))))
(m/close-runtime! rt) (shutdown-agents)
