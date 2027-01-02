# Ableger

[![Clojars Project](https://img.shields.io/clojars/v/org.replikativ/ableger.svg)](https://clojars.org/org.replikativ/ableger)
[![CircleCI](https://circleci.com/gh/replikativ/ableger.svg?style=shield)](https://circleci.com/gh/replikativ/ableger)
[![Slack](https://img.shields.io/badge/slack-join_chat-brightgreen.svg)](https://clojurians.slack.com/archives/CB7GJAN0L)

Linux machines as immutable values, on [gVisor](https://gvisor.dev), and programs in them whose
effects are answered outside. A frozen machine has its files, its processes and their memory, and
any number of copies can go on from it. (An Ableger is a cutting: a piece of a plant that grows on
by itself.)

**This is early.** Names and formats will change, and it has run on one kind of computer only: Linux on
x86-64.

Each layer is a library on Clojars, all with the same version. Take `org.replikativ/ableger`, and
`ableger-konserve`, `ableger-foerster` or `ableger-dvergr` for what you use it with. It also needs a
gVisor: `dev/fetch-gvisor.sh simvisor <new directory>` downloads one, see [gVisor](#gvisor).

| Layer | Namespace | What it gives |
|---|---|---|
| Machines | `ableger.gvisor` | Boot, freeze, and run a command in a copy: `machine -> [result machine]` |
| Effects | `ableger.effects`, `resources/ableger/guest/machine.py` | A program runs to its next question. What is left of it is a continuation that can be resumed many times |
| Archive | `ableger.archive` (in `konserve/`) | Saved machines in any [konserve](https://github.com/replikativ/konserve) store, such as S3 |
| Foerster | `ableger.foerster` (in `foerster/`) | Such a program is a Foerster model |

Foerster needs the effects, all others need only the machines.

## Where it belongs

[Foerster](https://github.com/replikativ/foerster) decides which copies to make, what they weigh and
which go on. Its models normally run in worlds of [Spindel](https://github.com/replikativ/spindel),
which fork inside one process and cost little. Ableger adds machines for programs that exist already
and that nobody wants to port first. A machine is a value in such a world: worlds that fork share it, and
a copy is made only when one of them goes on with the program. A model can do most of its work in Clojure
and use a machine for single steps, such as running tests.

Below is gVisor, or simVisor, our fork of it, which makes copies cheaper and random numbers repeatable.
It knows nothing about inference. See [gVisor](#gvisor).

## Machines

```clojure
(require '[ableger.gvisor :as m])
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
The limit is for all sandboxes of the account together, and the kernel holds it. Shortly before it, at
most 16 MB, the sandbox that holds most is ended with `:ableger.gvisor/memory`, and more only if that is not
enough. The machine it was copied from can go on. Programs see the
limit as the memory of their computer.

For a shared server, pass `:account-slots 2` to `open-runtime` to admit two resident
accounts at once. This requires a dedicated cgroup with a finite `memory.max` and
an account on every launch. Set the pool limits before opening the runtime and
keep them fixed. With 512 MiB and `cpu.max` of `50000 100000`, each account gets
at most 256 MiB and 0.25 CPU across all its guests. Smaller limits still apply.
A finite CPU budget must provide at least 10 millicpus per slot. Leave headroom
for the host and kernel. Without a finite CPU budget only memory is divided.

An idle live sandbox holds its slot. Frozen machines do not. When all slots are
occupied, a new account gets `:ableger.gvisor/pool-busy` (Dvergr exit 75).
Retry after another account releases its last live sandbox. There is no wait
queue or borrowing unused shares. Without `:account-slots` admission is unchanged.

### Saving

```clojure
(m/save! rt "room-7" a {:any "data"})   ; on the disk, for a later process
(m/load! rt "room-7")                   ; {:machine … :data …}, a machine of its own each time
```

Saving copies nothing: files of machines never change, so it links them. With `ableger.archive` a
saved machine goes to a konserve store and from there to another server:

```clojure
(def ar (archive/open (k/connect-store {:backend :s3 …} {:sync? true})))
(archive/put! ar rt "room-7")
(archive/fetch! ar other-rt "room-7")   ; then m/load! there
```

Files are stored in compressed pieces under their digests. What machines share is stored, sent and
fetched once, and `archive/collect!` removes what no saved machine needs. A machine holds what its
programs hold in memory, also secrets: use a store that you trust, or konserve's encryption.

A machine goes on only with the same gVisor, the same files in its `:rootfs` and `:mounts` at the
same paths, and a processor with the features that it saw. After an update of the system its
programs may have to start again.

`m/disk` says what the machines of an account take on disk, each file once. At `:account-disk`, or what
`m/limit-disk!` set, machines are saved in full, which lets go of files of earlier ones, and whoever starts
work should start no more. Each machine reserves its room before it is saved: an account passes its limit
by no more than its memory limit, and `:disk-reserve` bytes of the disk stay free for all else. What does not fit
throws `::m/no-disk`, and the sandbox runs on.

## Effects

```python
from machine import perform, run
run(lambda: perform("price", "coffee") * 2)
```

```clojure
(require '[ableger.effects :as e])
(def host (e/open-host rt))
(def q (e/start host {:rootfs … :command ["python3" "/srv/order.py"]}))  ; {:op "price" :args ["coffee"] :k …}
(e/resume (:k q) 3)   ; {:op "return" :args [6]}
(e/resume (:k q) 4)   ; {:op "return" :args [8]}, from the same point
```

A continuation is a sandbox that waits, a frozen machine, or both. `{:once? true}` promises
that a continuation is not resumed again: then nothing is frozen, and an effect costs a
message. What nobody can reach any more is given back.

### Choosing a program backend

Pass a runtime from `ableger.gvisor/open-runtime` to `open-host` as above for
simVisor or upstream gVisor. A host can also take an implementation of
[`ableger.backend/Backend`](src/ableger/backend.clj). It starts, freezes, resumes
and ends machines for that host. The host schedules continuations and exchanges
JSON lines with each live program. Foerster uses the same interface for either.
The runtime defines the supported start options and snapshot format. Only pass
a snapshot to a compatible runtime.

Finish outstanding work and call `e/close-host!` before closing the runtime.
It ends waiting programs and releases all snapshots owned by the host, including
those passed to `e/from-machine`. A snapshot returned by `e/machine` is borrowed.
Make an independent copy before closing the host if you want to keep it.
Other hosts can keep using the same runtime.

## Foerster

```clojure
(infer/smc-infer (ableger.foerster/model q) 100)
```

A program can also be one part of a larger model, between parts in Clojure. It runs for as long as it is
awaited, and `:answers` hand it values from the model:

```clojure
(task (let [theta (sample (dist/normal 0.0 1.0) :id :theta)
            x     (with-path [:box 1]                        ; its choices are [:box 1 …]
                    (await ((ableger.foerster/model q {:answers {"where" (fn [] theta)}}))))]
        (observe (dist/normal (+ theta x) 0.5) 2.0 :id :y)
        x))
```

Tests compare SMC, resample-move, SMCP3, Metropolis-Hastings and core sets (SCMC) with exact answers.
Particle Gibbs and PGAS have not been tried with machines. There are no gradients through a program, so
HMC and NUTS cannot move its choices.

A choice is addressed by the `id` that the program gives it, or else by its position in the order of
questions. Give ids where the control flow depends on earlier choices: methods that change one choice and
keep the others, such as Metropolis-Hastings, find the others by their addresses.

The inference decides what is copied. A particle that goes on in its own world, from a site
the method did not keep, continues its sandbox. SMC can freeze an ancestor selected several times.
A live limit can also force a waiting program to be saved. Metropolis-Hastings
keeps the choices it may return to.

### Finish a particle without restoring a process

The [Python walk](foerster/test/ableger/walk.py) normally asks the host to score its
last observation and waits for permission to return `x`. Resampling can then
restore an entire sandbox just to get that number. When the guest has finished
all its work, it can return `[x, y, id]` instead. The host scores the same
observation at the same site. Only the Clojure continuation has to cross the
last resampling step.

```clojure
;; guest is (ableger.foerster/model question) for the "finish" variant.
(fn []
  (sp/task
   (let [[x y id] (sp/await (guest))]
     (observe (dist/normal x 0.5) y :id id)
     x)))
```

Use this when the final score and result depend only on values the program can
return. Keep the guest continuation if it still has to do work after the
observation. The [paired test](foerster/test/ableger/foerster_test.clj) checks
the particle values, weights and log evidence with resampling at every
observation and with resampling disabled.

### Other inference methods

SMCP3 steps (`:anchors :all :smcp3 {:forward … :backward …}`) rerun the program from the
earliest choice that they change. A core set (`foerster.inference.scmc`) can hold programs as
data: each is a machine that has prepared its datum and scores one parameter after the other.

Other questions of a program get their answers from functions, which may take a while:

```clojure
(ableger.foerster/model q {:answers {"attempt" (fn [task] …)}})   ; perform("attempt", task) in the program
```

So a harness of a language model can be an ordinary program that calls the model with `perform`,
scores what comes back in its own machine and weighs it with `observe` or `factor`. SMC then
copies the harness, with all it has by then, where that went well.

Programs in any language can take part: a question is a line of JSON on the standard output, its
answer a line on the standard input. `dev/epidemic` has one model in Python, Perl and Clojure, and
with one seed all three give the same numbers. SMC with 50 particles asks 2,500 questions in about ten
seconds there, and 50 copies of a program with 200 MB hold 1.3 GB. Give the host at least as many
sandboxes (`:max-live`) as there are particles: with half as many it took ten times as long.

What a program draws by itself, with Python's `random` or from the kernel, follows from the seed of its
particle. With `:random-seed "x"` in the options of `start`, which needs simVisor, the kernel's random
numbers can be repeated too, so one seed gives the same run again in any language, as far as the
program does not depend on the time or on the order of its threads. Keys and tokens are no secrets then.

Whatever a program draws without `sample` belongs to its own law, as in any proposal without
a density. That is right for `sample`/`observe` programs, but a core set raises likelihoods
to powers: there a program must return the same score each time.

## Network

Machines have no network card. What they reach, they reach through sockets, and a process of the host decides
where these lead. With `:sockets? true`, the machines of an account see the Unix sockets in
`(m/socket-dir rt account)` at `/network`. The sockets belong to the account: a machine that is loaded for
another one finds those of that one, or none. `:network "name"` in the options of `boot!` or `step` gives one machine
or one step the sockets in `(m/socket-dir rt "name")` instead, while its account still pays for it.

`:setup [{:command [...] :capabilities ["CAP_SYS_ADMIN"]}]` of `boot!` runs commands that you trust as root with these
rights, before anything else asks the machine. A program that they leave running can offer the rest a file system, for
example, without giving them rights. Such a program goes on in copies with simVisor only: gVisor ends it at a restore.

Most programs know proxies instead, at an address with a port. `:gate` of `ableger.shell/run` makes a socket
available as a port in the machine. [Dvergr](https://github.com/replikativ/dvergr) has a proxy for it, and any
other that listens on a Unix socket works too:

```clojure
(require '[ableger.shell :as shell] '[dvergr.intake.network :as network])
(def close-proxy! (network/open! {:socket (io/file (m/socket-dir rt "room-7") "proxy")
                                  :policy (fn [] {:packages? true :hosts #{"api.example.com"}})}))
(shell/run session {… :env network/environment :gate {:socket "/network/proxy" :port network/port}}
           ["pip" "install" "requests"])
```

The policy is asked again at every connection. It allows packages of PyPI and npm, names to connect to on port
443, or `:any` name, and never leads to the host itself or to private networks. Rooms of Dvergr need none
of this by hand, see [below](#shell-and-dvergr).

All copies of a machine in an account use the same way out. What they do there is not recorded, and dropping a copy
does not undo it.

`(m/once! rt {… :command ["pip" …] :writes {"/srv/out" "/out"}})` runs a command in a sandbox that nothing is kept
of, but what it writes to a directory of the host.

## Shell and Dvergr

`ableger.shell` runs commands of a directory in a machine that stays: what one command starts is
there for the next. A session is a value, so going on from an older one is a fork.

`ableger.dvergr/open!` gives the `:run` and `:once` of Dvergr's jail settings: programs of a room run in its
machine, and packages are installed in a sandbox of their own. Programs reach nothing outside, unless
`(settings world {:network (fn [] policy)})` has a policy as [above](#network). It holds for the room and all its forks,
and a change also for programs that run already. Every world of a
room has its own session, a fork of the room goes on with a copy, and `session`/`continue!` carry
programs over to a later Run, next to the checkpoint of its files. With accounts it makes the memory of a room's machines a
capacity of the room, `:programs`, with the warnings and limits that Dvergr has for its heap. Programs read the packages that
Dvergr installed for their project, and cannot list those of others. What the frozen machines of a room
take on disk is another capacity, `:program-files`: at its limit no new program starts. `open!` is all of
this for a server, and its `:save!` and `:load!` let the programs of a room outlive it, with
`:archive` also its disk. The programs are those of the computer, or with `:base {:rootfs …}` those of another root,
which needs Python and an empty directory `/guest`.

## gVisor

Released versions work, and save and load all memory of a machine each time. `:incremental? true` saves
only what changed and lets copies share memory. It needs [simVisor](https://github.com/replikativ/simvisor),
our experimental fork of gVisor, at
[release-20261226.0-simvisor.3](https://github.com/replikativ/simvisor/releases/tag/release-20261226.0-simvisor.3),
which has a build for x86-64. Keep the build that saved a checkpoint to restore it.
Copies of one machine can then learn from access times which of its memory
the others use, so don't share machines between users that must not learn anything about each other.

gVisor needs to create user namespaces and, for accounts, a control group that is delegated to it.
Some distributions allow the former only to programs with an AppArmor profile.

## Limits

- A program asks one question at a time, also when it has threads. There is a guest library
  for Python only.
- Random numbers a program draws by itself are not part of the inference. `:seed` gives a
  copy numbers of its own (Python's `random`, and with `:random-seed` those of the kernel).
- What a program prints is dropped.
- No network but the [sockets and proxies](#network) of an account, and no UDP.
  Connections end in every copy of a machine, and what a program did outside is not undone. What programs write counts as their memory.
- One process writes to an archive at a time.
- `m/step` results stay until they are discarded.

## Development

Tests need Docker, Java and a gVisor. They run in a container that may create sandboxes:

```sh
dev/fetch-gvisor.sh simvisor ~/simvisor
export RUNSC_DIR=~/simvisor INCREMENTAL=1 JDK=$JAVA_HOME
dev/test.sh                                              # machines, effects, shell
ALIASES=:foerster dev/test.sh ableger.foerster-test
ALIASES=:dvergr:konserve dev/test.sh ableger.archive-test ableger.dvergr-test
ALIASES=:foerster dev/repl.sh                            # nREPL on port 47888, with a runtime and a host
```

Without `INCREMENTAL` they run on an official gVisor too. `dev/run.sh` runs a script the same way.
`clojure -M:ffix` formats the code. CI tests every pull request, and publishes every commit on `main`
as a version of its own.

### Measure the cost of a copy

Use the Docker setup above with cgroup v2, a kernel with `memory.peak` and an
incremental simVisor build. For the measured configuration use the
[20261231.0-simvisor.1 archive](https://github.com/replikativ/simvisor/releases/tag/release-20261231.0-simvisor.1)
and set `RUNSC_DIR` to its unpacked directory and `JDK` to a JDK 25 or 27 home.
The [driver](dev/footprint.clj) runs one trial
per fresh container so the peak resets. With the default settings it runs
24 particles on seed 0 and requests resampling at every observation.

```sh
clojure -P -A:test:foerster
export ALIASES=:foerster INCREMENTAL=1 CPUS=3 MEM=4g HEAP=512m SECS=480
for trial in sleep python native guest host; do
  dev/run.sh "$PWD/dev/footprint.clj" -e TRIAL="$trial" -e N=24 -e LIVE=12 -e SEED=0
done
```

If the JDK links to configuration outside its directory, append a read-only
mount of that directory to the Docker options after the script name.
For example, use `-v /etc/java-27-openjdk:/etc/java-27-openjdk:ro`.

* `sleep` and `python` keep an original process running, save it and restore
  eight idle copies. Python waits at its first sample. The driver reports
  the change in the machines cgroup's `memory.current` divided by eight.
  This measures the marginal cost of idle copies under these settings.
* `native` runs the same walk entirely in Clojure. `guest` runs the original
  Python walk. `host` finishes the last observation in Clojure. Compare
  `:mean` and `:log-evidence` with the same seed. Change `LIVE` to test how
  often the host must save waiting programs to make space.
* `:peak-bytes` is the peak charge of the machines cgroup including cache.
  `:container-peak-bytes` covers the whole test container including JVM
  startup. These peaks can occur at different times. Do not subtract them
  or divide either by the number of particles to estimate an idle copy.
* `:total-bytes` sums new image file lengths across all successful freezes,
  including metadata and the first full checkpoint. It counts images even
  if deleted later and excludes hard links to earlier layers. Measure
  device writes and retained storage separately.

To measure just the initial split, try `guest` with `LIVE=24` and `N=24`
and change `:resample-threshold ##Inf` to `:resample-threshold 0.0` in
the driver. Check for zero evictions and one freeze. This control runs
importance sampling. It can give a different estimate on the same seed.

## License

Apache License 2.0, see `LICENSE`.
