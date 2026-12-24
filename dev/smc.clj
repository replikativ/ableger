;; SMC over a program in machines: time, processor time and what was frozen and copied.
;; ALIASES=:foerster dev/run.sh $PWD/dev/smc.clj -e N=100
(require '[machines.foerster-test :as t] '[machines.effects :as e] '[machines.foerster :as mf] '[machines.gvisor :as m]
         '[org.replikativ.foerster.core :as infer])
(defn setting [k default] (parse-long (or (System/getenv k) (str default))))
(defn cpu [] (/ (parse-long (second (re-find #"usage_usec (\d+)" (slurp "/sys/fs/cgroup/cpu.stat")))) 1e6))
(let [rt (m/open-runtime {:runsc "/gvisor/runsc" :store "/tmp/m" :incremental? (some? (System/getenv "INCREMENTAL"))
                          :flags (into ["--ignore-cgroups"] (when (System/getenv "KVM") ["--platform=kvm"]))})]
  (dotimes [i 3]
    (let [host (e/open-host rt {:max-live (setting "LIVE" 200)})]
      (binding [t/*host* host]
        (let [start (t/program "walk") cpu0 (cpu) t0 (System/nanoTime)
              r (t/infer! infer/smc-infer (mf/model start) (setting "N" 100) {:seed i :resample-threshold ##Inf})]
          (t/report "smc" t0 r) (println "processor seconds" (- (cpu) cpu0))))
      (e/close-host! host))))
(shutdown-agents) (System/exit 0)
