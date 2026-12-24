# machines

Frozen Linux machines as immutable values, on unmodified gVisor.

```clojure
(require '[machines.gvisor :as m])
(def rt (m/open-runtime {:runsc "/opt/gvisor/runsc" :store "/var/lib/machines"}))
(def root (m/boot! rt {:rootfs "/images/python" :command ["python3" "/srv/app.py"]
                       :ready ["test" "-S" "/tmp/s"] :reseed ["/srv/reseed"]}))
(def a (m/step rt root {:command ["/srv/do" "x"] :seed 1}))   ; {:exit 0 :out … :machine …}
(def b (m/step rt root {:command ["/srv/do" "y"] :seed 2}))   ; from the same root
```

Processes, memory and files continue in every copy. No sandbox runs between steps, and a
machine is saved before it is returned.

Not done yet: limits on memory, processors and disk; removing machines nobody refers to;
a network. Without `:incremental? true`, which needs the gVisor branch `layers/demand-restore`,
each machine is a full copy.

Tests: `RUNSC_DIR=… JDK=… dev/test.sh` (needs Docker).
