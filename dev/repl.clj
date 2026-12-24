(require '[nrepl.server :as server] '[machines.gvisor :as m] '[machines.effects :as e])
(def rt (m/open-runtime {:runsc "/gvisor/runsc" :store "/tmp/m" :flags ["--ignore-cgroups"]
                         :incremental? (some? (System/getenv "INCREMENTAL"))}))
(def host (e/open-host rt))
(server/start-server :bind "0.0.0.0" :port 7888)
(println "nREPL ready; user/rt and user/host are open")
@(promise)
