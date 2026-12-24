mkdir -p /tmp/b; cd /tmp/b
python3 - <<'P'
import json,os
devs=[]
for p in ("/dev/nvidiactl","/dev/nvidia0","/dev/nvidia-uvm"):
    s=os.stat(p); devs.append(dict(path=p,type="c",major=os.major(s.st_rdev),minor=os.minor(s.st_rdev),fileMode=0o666,uid=0,gid=0))
json.dump({"ociVersion":"1.0.0","process":{"user":{"uid":0,"gid":0},"args":["/usr/local/bin/python3","/g/loop.py"],"env":["PATH=/usr/bin:/bin","NVIDIA_VISIBLE_DEVICES=all"],"cwd":"/"},"root":{"path":"/","readonly":True},"mounts":[{"destination":"/proc","type":"proc","source":"proc"},{"destination":"/tmp","type":"tmpfs","source":"tmpfs"}],"linux":{"devices":devs,"namespaces":[{"type":"pid"},{"type":"mount"},{"type":"ipc"}]}},open("config.json","w"))
P
for pf in systrap kvm; do echo "== $pf"; timeout 80 /gvisor/runsc --root /tmp/r$pf --ignore-cgroups --network=none --platform=$pf --nvproxy --nvproxy-driver-version=620.70.10 --nvproxy-allow-unsupported-driver  run x$pf 2>&1 | tail -14; echo exit $?; done
