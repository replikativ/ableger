#!/bin/sh
# Download the gVisor that the tests use, for RUNSC_DIR: fetch-gvisor.sh simvisor|official <new directory>
set -e
case "$1" in
  simvisor) V=release-20261231.0-simvisor.1; URL=https://github.com/replikativ/simvisor/releases/download/$V/$V-linux-x86_64.tar.gz
    CHECK=sha256sum SUM=c8e88186590d748c851b1baf80aa70376a57222bbb37eb1c34a292d46e835d6b STRIP=1 ;;
  official) URL=https://storage.googleapis.com/gvisor/releases/release/20261231.0/x86_64/gvisor.tar.bz2
    CHECK=sha512sum SUM=e3005150a9362e27e645fd2c9786c98bf7e571a6d3d1d2a85ab902a2d4f25bef1cbb80e56cf8b55ef7c874a5995110bfeb8b563add29ace78d6c7320b78969c0 STRIP=0 ;;
  *) echo "usage: $0 simvisor|official <new directory>" >&2; exit 1 ;;
esac
mkdir "$2"; F=$(mktemp); trap 'rm -f "$F"' EXIT
curl -fsSL -o "$F" "$URL"; echo "$SUM  $F" | $CHECK -c - >&2
tar -xf "$F" -C "$2" --strip-components=$STRIP; chmod -R a+rX "$2"
