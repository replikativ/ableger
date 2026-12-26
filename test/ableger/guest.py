"""A program whose state is only in this process: a sum, a random generator and a file."""
import os, random, socketserver
total = 0
ballast = bytearray(os.urandom(1 << 20)) * int(os.environ.get("MB", "1"))
class H(socketserver.StreamRequestHandler):
    def handle(self):
        global total
        word, *rest = self.rfile.readline().decode().split()
        if word == "add": total += int(rest[0])
        if word == "seed": random.seed(int(rest[0]))
        out = random.random() if word == "draw" else total
        open("/tmp/log", "a").write(word + "\n")
        self.wfile.write(str(out).encode())
class S(socketserver.UnixStreamServer): request_queue_size = 64
S("/tmp/s", H).serve_forever()
