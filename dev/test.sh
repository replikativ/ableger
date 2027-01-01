#!/bin/sh
# Run the tests in a container that may create sandboxes. RUNSC_DIR is an unpacked gVisor release (see fetch-gvisor.sh), JDK a Java home.
# Arguments: test namespaces. ALIASES adds deps aliases, ARCHIVE a konserve store, INCREMENTAL=1 needs a gVisor with incremental checkpoints.
# Set EXPECT_RESTORE_STATS=1 with INCREMENTAL=1 on a build with restore counters.
set -e
cd "$(dirname "$0")/.."
[ $# = 0 ] && set -- ableger.gvisor-test ableger.backend-test ableger.effects-test ableger.shell-test
N=$(nproc); [ "$N" -lt 8 ] || N=8
CP=${CP:-$(clojure -A:test$ALIASES -Spath)}
exec docker run --rm --memory "${MEM:-8g}" --cpus "${CPUS:-$N}" --network ${NET:-none} \
  --security-opt seccomp=unconfined --security-opt apparmor=unconfined --security-opt systempaths=unconfined \
  --cap-add SYS_ADMIN --cap-add SYS_PTRACE --cap-add NET_ADMIN \
  -v "$PWD:/w:ro" -v "$HOME/.m2:$HOME/.m2:ro" -v "$HOME/.gitlibs:$HOME/.gitlibs:ro" -v "$RUNSC_DIR:/gvisor:ro" -v "$JDK:/jdk:ro" ${MOUNTS:-} -v /tmp -w /w \
  -e DVERGR_HOME=/tmp/dvergr -e RUNSC=/gvisor/runsc ${ARCHIVE:+-e "ARCHIVE=$ARCHIVE"} ${INCREMENTAL:+-e INCREMENTAL=1} ${EXPECT_RESTORE_STATS:+-e EXPECT_RESTORE_STATS=1} python:3.11-slim sh /w/dev/cgroup.sh /jdk/bin/java -Xmx1g -Xss8m --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -cp "$CP" clojure.main -e "
  (let [nss '[$*]] (require 'clojure.test) (run! require nss) (let [r (apply (resolve 'clojure.test/run-tests) nss)] (shutdown-agents) (System/exit (+ (:fail r) (:error r)))))"
