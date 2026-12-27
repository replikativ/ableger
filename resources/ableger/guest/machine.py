"""Effects of a program in a machine: `perform` leaves to the handler outside and returns
what it answers. The program talks over its stdin and stdout, so both are taken away from
it here; what it prints goes to stderr."""
import json, os, random, sys, threading, time, traceback

_out = os.fdopen(os.dup(1), "w")
_in = os.fdopen(os.dup(0), "r")
os.dup2(2, 1)
_null = os.open(os.devnull, os.O_RDONLY); os.dup2(_null, 0); os.close(_null)
_one = threading.Lock()


def _send(message):
    _out.write(json.dumps(message)); _out.write("\n"); _out.flush()


def perform(op, *args):
    with _one:                      # one question at a time, also among threads
        _send([op, *args])
        # Nobody holds the other end while a command runs in a copy of this machine.
        while not (line := _in.readline()):
            time.sleep(0.02)
    answer = json.loads(line)
    if "seed" in answer:            # there may be copies: draw other numbers than they do
        random.seed(answer["seed"])
        # also what programs get from the kernel, where that has a seed too (`:random-seed`)
        with open("/dev/urandom", "w") as f:
            f.write(str(answer["seed"]))
    return answer["value"]


def run(f):
    """Run the program `f`; its value is the last thing it sends."""
    try:
        _send(["return", f()])
    except BaseException:
        _send(["error", traceback.format_exc()])
    _in.readline()


# The effects a Foerster program answers.
def sample(law, id=None): return perform("sample", law, id)
def observe(law, value, id=None): return perform("observe", law, value, id)
def factor(log_weight): return perform("factor", log_weight)
def normal(mean, sd): return ["normal", mean, sd]
def uniform(low, high): return ["uniform", low, high]
def flip(p): return ["flip", p]
