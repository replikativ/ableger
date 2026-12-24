import json, os
for p in ("/tmp/ask", "/tmp/answer"): os.mkfifo(p)
def perform(op, *args):          # leave to the handler outside; return what it answers
    with open("/tmp/ask", "w") as f: f.write(json.dumps([op, *args]))
    with open("/tmp/answer") as f: return json.loads(f.read())
def sample(*d): return perform("sample", *d)
def observe(d, y): return perform("observe", d, y)
