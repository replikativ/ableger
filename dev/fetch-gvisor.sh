#!/bin/sh
# Download the gVisor that the tests use, for RUNSC_DIR: fetch-gvisor.sh simvisor|official <new directory>
set -e
case "$1" in
  simvisor) V=release-20261226.0-simvisor.1; URL=https://github.com/replikativ/simvisor/releases/download/$V/$V-linux-x86_64.tar.gz
    CHECK=sha256sum SUM=950beeae6bfd7dac8a4770d96e0430bc3187d52be9d39026f9550c8354f5334c STRIP=1 ;;
  official) URL=https://storage.googleapis.com/gvisor/releases/release/20261226.0/x86_64/gvisor.tar.bz2
    CHECK=sha512sum SUM=931dbcbdd7ec8f9d1da8560add77c9ad96aed98e089d8931d7d058e084aaf77cf2e492bdd156b5e809c9eae29fea231fca26947f013f38540f2023f619997e7b STRIP=0 ;;
  *) echo "usage: $0 simvisor|official <new directory>" >&2; exit 1 ;;
esac
mkdir "$2"; F=$(mktemp); trap 'rm -f "$F"' EXIT
curl -fsSL -o "$F" "$URL"; echo "$SUM  $F" | $CHECK -c - >&2
tar -xf "$F" -C "$2" --strip-components=$STRIP; chmod -R a+rX "$2"
