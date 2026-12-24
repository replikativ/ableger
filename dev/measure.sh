#!/bin/sh
# measure.sh <directory with runsc> <script.clj> [docker options]: run a script like the tests.
cd "$(dirname "$0")/.."; R=$1; F=$2; shift 2
exec docker run --rm --memory 11g --cpus 8 --network none --security-opt seccomp=unconfined --security-opt apparmor=unconfined --security-opt systempaths=unconfined --cap-add SYS_ADMIN --cap-add SYS_PTRACE --cap-add NET_ADMIN "$@" -v "$PWD:/w:ro" -v "$HOME/.m2:$HOME/.m2:ro" -v "$R:/gvisor:ro" -v "$HOME/.local/share/dvergr/jdk-22.0.2+9:/jdk:ro" -v "$HOME/.cache/simmis-work/ttc:/h:ro" -v "$F:/s.clj:ro" -v /tmp -w /w python:3.11-slim timeout 280 /jdk/bin/java -Xmx1g -cp "$(clojure -A:test -Spath)" clojure.main /s.clj
