import os, socket, sys
s = socket.socket(socket.AF_UNIX); s.connect("/tmp/s")
s.sendall((os.path.expandvars(" ".join(sys.argv[1:])) + "\n").encode()); print(s.recv(999).decode())
