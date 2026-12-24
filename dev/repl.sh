#!/bin/sh
# An nREPL where machines can be started, on 127.0.0.1:${PORT:-47888}. Same environment variables as test.sh.
export NET=bridge SECS="${SECS:-86400}" ALIASES=":repl$ALIASES"
exec "$(dirname "$0")/run.sh" "$(cd "$(dirname "$0")" && pwd)/repl.clj" -p "127.0.0.1:${PORT:-47888}:7888" --name "${NAME:-machines-repl}"
