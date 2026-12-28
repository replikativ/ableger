#!/bin/sh
# In the container: give the runtime a control group of its own, then run the arguments.
set -e
C=/sys/fs/cgroup
mount -o remount,rw $C
mkdir -p $C/main $C/machines
# the `cat` in this line is over before it could move
for p in $(cat $C/cgroup.procs); do echo "$p" > $C/main/cgroup.procs || true; done 2>/dev/null
echo +memory +cpu > $C/cgroup.subtree_control
export CGROUP=$C/machines
# like a server that keeps its files to itself
umask 077
exec "$@"
