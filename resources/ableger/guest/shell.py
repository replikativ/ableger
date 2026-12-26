"""The first process of a machine that runs commands for a shell outside. Between two
commands it waits; what they leave running goes on, and is copied with the machine."""
import base64, itertools, os, shutil, signal, subprocess, sys, tempfile
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from machine import perform, run

LIMIT = 1_000_000          # bytes kept of each output


def signature(path):
    s = os.lstat(path)
    return (s.st_size, s.st_mtime_ns, s.st_ino, s.st_mode & 0o111 != 0)


def files(root, skip):
    """The regular files under `root`, {path below it: signature}."""
    found = {}
    for directory, names, leaves in os.walk(root):
        names[:] = [n for n in names if n not in skip and not os.path.islink(os.path.join(directory, n))]
        for leaf in leaves:
            path = os.path.join(directory, leaf)
            if os.path.isfile(path) and not os.path.islink(path):
                found["/" + os.path.relpath(path, root)] = signature(path)
    return found


def put(root, path, content, executable):
    target = root + path
    os.makedirs(os.path.dirname(target), exist_ok=True)
    new = base64.b64decode(content)
    try:
        with open(target, "rb") as f: same = f.read() == new
    except OSError:
        same = False
    if not same:           # the same bytes keep their time, so that a build need not start over
        with open(target, "wb") as f: f.write(new)
    if (os.stat(target).st_mode & 0o111 != 0) != executable:
        os.chmod(target, 0o755 if executable else 0o644)


linked = {}                # {path: target}, as this machine has them


def link(path, target):
    """Make `path` a directory with a link to each entry of `target`."""
    if linked.get(path) == target and os.path.isdir(path): return
    if os.path.islink(path) or os.path.isfile(path): os.remove(path)
    shutil.rmtree(path, ignore_errors=True)
    os.makedirs(path, exist_ok=True)
    for name in os.listdir(target): os.symlink(os.path.join(target, name), os.path.join(path, name))
    linked[path] = target


def unlink(given, directory):
    """Take back the packages that a program in `directory` would find before those `given`, or without
    any: Node looks in every directory above. Those of a project above that has its own stay, as they
    would in any checkout, and those of other projects, for what still runs there."""
    nearest = max((len(p) for p in given if os.path.basename(p) == "node_modules"), default=0)
    for path, target in list(linked.items()):
        if path in given: continue
        if os.path.basename(path) == "node_modules" and (
                len(path) < nearest or not (directory + "/").startswith(os.path.dirname(path).rstrip("/") + "/")): continue
        del linked[path]
        if os.path.islink(path) or not os.path.isdir(path): continue
        for name in os.listdir(path):
            entry = os.path.join(path, name)
            if os.path.islink(entry) and os.readlink(entry) == os.path.join(target, name): os.remove(entry)
        try: os.rmdir(path)
        except OSError: pass       # something else is there too


def read_back(f):
    f.seek(0, os.SEEK_END); size = f.tell(); f.seek(0)
    text = f.read(LIMIT)
    return base64.b64encode(text).decode() , size > LIMIT


numbers = itertools.count(1)


def in_background(c):
    """Leave the program running: its process and the file that has its output. One that ends
    at once has failed or is done, and answers like any other."""
    log = f"/tmp/background-{next(numbers)}.log"
    with open(log, "wb") as out:
        p = subprocess.Popen(c["argv"], cwd=c["dir"], env=c["env"], stdin=subprocess.DEVNULL, stdout=out,
                             stderr=subprocess.STDOUT, start_new_session=True)
    try:
        code = p.wait(0.5)
    except subprocess.TimeoutExpired:
        p.returncode = 0       # nobody asks for its end: `reap` collects it
        return 0, {"process": p.pid, "log": log}
    with open(log, "rb") as f: shutil.copyfileobj(f, c["err"])
    return code, None


gate = None                # the program that passes on what arrives at a port, see gate.py


def open_gate(socket, port):
    global gate
    if gate and os.path.exists(f"/proc/{gate}"): return
    given, ours = os.pipe()
    p = subprocess.Popen([sys.executable, "-S", os.path.join(os.path.dirname(os.path.abspath(__file__)), "gate.py"), socket, str(port)],
                         stdin=subprocess.DEVNULL, stdout=ours, start_new_session=True)
    os.close(ours)
    with os.fdopen(given) as ready: ready.read()      # until it listens, or cannot
    gate, p.returncode = p.pid, 0


def command(c):
    if c["gate"]: open_gate(*c["gate"])
    root, skip = c["at"], set(c["skip"])
    for path, (content, executable) in c["put"].items(): put(root, path, content, executable)
    for path in c["gone"]:
        try: os.remove(root + path)
        except OSError: pass
    os.makedirs(c["dir"], exist_ok=True)
    unlink(c["links"], c["dir"])
    for path, target in c["links"].items(): link(path, target)
    before = files(root, skip)
    background = None
    with tempfile.TemporaryFile() as out, tempfile.TemporaryFile() as err, tempfile.TemporaryFile() as given:
        given.write(base64.b64decode(c["in"])); given.seek(0)
        try:
            if c["background"]:
                code, background = in_background({**c, "err": err})
            else:
                p = subprocess.Popen(c["argv"], cwd=c["dir"], env=c["env"], stdin=given, stdout=out, stderr=err,
                                     start_new_session=True)
                try:
                    code = p.wait(c["ms"] / 1000)
                except subprocess.TimeoutExpired:
                    os.killpg(p.pid, signal.SIGKILL); p.wait(); code = 124
            code = 128 - code if code < 0 else code
        except FileNotFoundError:
            err.write(f"{c['argv'][0]}: command not found\n".encode()); code = 127
        except PermissionError:
            err.write(f"{c['argv'][0]}: permission denied\n".encode()); code = 126
        (o, cut_o), (e, cut_e) = read_back(out), read_back(err)
    after, changed, left = files(root, skip), {}, []
    room = c["most"]
    for path, s in after.items():
        if before.get(path) != s:
            if s[0] > room: left.append(path); continue
            room -= s[0]
            with open(root + path, "rb") as f: changed[path] = [base64.b64encode(f.read()).decode(), s[3]]
    return {"exit": code, "out": o, "err": e, "cut": cut_o or cut_e, "changed": changed, "left": left, "background": background,
            "gone": [p for p in before if p not in after]}


def reap():
    """Collect what others left behind: this is process 1."""
    try:
        while os.waitpid(-1, os.WNOHANG)[0]: pass
    except ChildProcessError:
        pass


def serve():
    answer = None
    while True:
        c = perform("command", answer)
        reap()
        answer = command(c)


run(serve)
