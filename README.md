# machines

Linux machines as immutable values, on gVisor, and programs in them whose effects are
answered outside.

| Layer | Namespace | What it gives |
|---|---|---|
| Machines | `machines.gvisor` | Boot, freeze, and run a command in a copy: `machine -> [result machine]` |
| Effects | `machines.effects`, `resources/machines/guest/machine.py` | A program runs to its next question. What is left of it is a continuation that can be resumed many times |
| Foerster | `machines.foerster` (in `foerster/`) | Such a program is a Foerster model |

Each layer needs only those above it in the table.

## Machines

```clojure
(require '[machines.gvisor :as m])
(def rt (m/open-runtime {:runsc "/opt/gvisor/runsc" :store "/var/lib/machines"}))
(def root (m/boot! rt {:rootfs "/images/python" :command ["python3" "/srv/app.py"]
                       :ready ["test" "-S" "/tmp/s"] :reseed ["/srv/reseed"]}))
(def a (m/step rt root {:command ["/srv/do" "x"] :seed 1}))   ; {:exit 0 :out … :machine …}
(def b (m/step rt root {:command ["/srv/do" "y"] :seed 2}))   ; from the same root
```

Processes, memory and files continue in every copy.

With `:cgroup`, a directory of control groups that belongs to the runtime, machines have accounts:

```clojure
(m/limit! rt "room-7" (* 512 1024 1024))
(m/boot! rt {… :account "room-7"})   ; and everything made from this machine
(m/usage rt "room-7")                ; {:held … :limit …}
```

`:account-memory` and `:account-cpus` of the runtime are what an account gets by itself.
The kernel holds the limit for all sandboxes of the account together. A sandbox that takes more is
ended with `:machines.gvisor/memory`, and the machine it was copied from can go on. Programs see the
limit as the memory of their computer.

## Effects

```python
from machine import perform, run
run(lambda: perform("price", "coffee") * 2)
```

```clojure
(require '[machines.effects :as e])
(def host (e/open-host rt))
(def q (e/start host {:rootfs … :command ["python3" "/srv/order.py"]}))  ; {:op "price" :args ["coffee"] :k …}
(e/resume (:k q) 3)   ; {:op "return" :args [6]}
(e/resume (:k q) 4)   ; {:op "return" :args [8]}, from the same point
```

A continuation is a sandbox that waits, a frozen machine, or both. `{:once? true}` promises
that a continuation is not resumed again: then nothing is frozen, and an effect costs a
message. What nobody can reach any more is given back.

## Foerster

```clojure
(infer/smc-infer (machines.foerster/model q) 100)
```

The inference decides what is copied. A particle that goes on in its own world, from a site
the method did not keep, continues its sandbox. SMC freezes only ancestors with several
children; Metropolis-Hastings freezes the choices it may return to.

SMCP3 steps (`:anchors :all :smcp3 {:forward … :backward …}`) rerun the program from the
earliest choice that they change. A core set (`foerster.inference.scmc`) can hold programs as
data: each is a machine that has prepared its datum and scores one parameter after the other.

Whatever a program draws without `sample` belongs to its own law, as in any proposal without
a density. That is right for `sample`/`observe` programs, but a core set raises likelihoods
to powers: there a program must return the same score each time.

## Shell and Dvergr

`machines.shell` runs commands of a directory in a machine that stays: what one command starts is
there for the next. A session is a value, so going on from an older one is a fork.

`machines.dvergr/runner` is the `:run` of Dvergr's jail settings (dvergr#523). Every world of a
room has its own session, a fork of the room goes on with a copy, and `session`/`continue!` carry
programs over to a later Run, next to the checkpoint of its files. With accounts, `provide-capacity!` makes the memory of a room's machines a
capacity of the room, `:programs`, with the warnings and limits that Dvergr has for its heap. Programs read the packages that
Dvergr installed for their project, and cannot list those of others. `open!` is all of this for a server. `experiments/nested` uses this for an inference around agents.

## gVisor

Released versions work. `:incremental? true` shares unchanged memory between machines and
loads it when it is used; it needs the gVisor branch `layers/demand-restore`.

## Limits

- A program asks one question at a time, also when it has threads. There is a guest library
  for Python only.
- Random numbers a program draws by itself are not part of the inference. `:seed` gives a
  copy numbers of its own (Python's `random` only).
- What a program prints is dropped.
- No network. What programs write counts as their memory, but frozen machines take disk space
  that nothing limits yet.
- `m/step` results stay until they are discarded.

Tests: `RUNSC_DIR=… JDK=… dev/test.sh`, and `ALIASES=:foerster dev/test.sh machines.foerster-test`
(needs Docker). `dev/run.sh` runs a script the same way, and `dev/repl.sh` opens an nREPL on
port 47888 with a runtime and a host ready.
