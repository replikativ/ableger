#!/bin/sh
# Run a Clojure script like the tests: run.sh <script.clj> [docker options]
set -e
cd "$(dirname "$0")/.."; F=$1; shift
exec docker run --rm --memory "${MEM:-11g}" --cpus "${CPUS:-8}" --network "${NET:-none}" \
  --security-opt seccomp=unconfined --security-opt apparmor=unconfined --security-opt systempaths=unconfined \
  --cap-add SYS_ADMIN --cap-add SYS_PTRACE --cap-add NET_ADMIN "$@" \
  -v "$PWD:/w:ro" -v "$HOME/.m2:$HOME/.m2:ro" -v "$HOME/.gitlibs:$HOME/.gitlibs:ro" -v "$RUNSC_DIR:/gvisor:ro" -v "$JDK:/jdk:ro" \
  -v "$F:/s.clj:ro" -v "${TMP_DIR:-/tmp}" -w /w -e DVERGR_HOME=/tmp/dvergr -e RUNSC=/gvisor/runsc ${INCREMENTAL:+-e INCREMENTAL=1} python:3.11-slim sh /w/dev/cgroup.sh \
  timeout "${SECS:-280}" /jdk/bin/java -Xmx${HEAP:-1g} -Xss8m --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED -cp "$(clojure -A:test$ALIASES -Spath)" clojure.main /s.clj
