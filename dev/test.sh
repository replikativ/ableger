#!/bin/sh
# Run the tests in a container that may create sandboxes. RUNSC_DIR is an unpacked gVisor release, JDK a Java home.
set -e
cd "$(dirname "$0")/.."
CP=$(clojure -A:test -Spath)
exec docker run --rm --memory "${MEM:-8g}" --cpus 8 --network none \
  --security-opt seccomp=unconfined --security-opt apparmor=unconfined --security-opt systempaths=unconfined \
  --cap-add SYS_ADMIN --cap-add SYS_PTRACE --cap-add NET_ADMIN \
  -v "$PWD:/w:ro" -v "$HOME/.m2:$HOME/.m2:ro" -v "$RUNSC_DIR:/gvisor:ro" -v "$JDK:/jdk:ro" -v /tmp -w /w \
  -e RUNSC=/gvisor/runsc ${INCREMENTAL:+-e INCREMENTAL=1} python:3.11-slim /jdk/bin/java -Xmx1g -cp "$CP" clojure.main -e "${1:-(require 'machines.gvisor-test) (let [r (clojure.test/run-tests 'machines.gvisor-test)] (shutdown-agents) (System/exit (+ (:fail r) (:error r))))}"
