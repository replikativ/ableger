"""A random walk with a noisy look at each step. The posterior is known exactly."""
import sys
sys.path.insert(0, "/guest")
from machine import factor, flip, normal, observe, perform, run, sample

DATA = [0.8, 1.9, 2.7, 4.1]


def walk(host_finish=False):
    x = 0.0
    for i, y in enumerate(DATA):
        x = sample(normal(x, 1.0), f"x{i}")
        if host_finish and i == len(DATA) - 1:
            return [x, y, f"y{i}"]
        observe(normal(x, 0.5), y, f"y{i}")
    return x


def depth():
    """How deep a recursion went that is seen with noise: its length is random."""
    def down(n):
        return down(n + 1) if sample(flip(0.6), f"deeper{n}") else n
    n = down(0)
    observe(normal(n, 1.0), 3.0, "seen")
    return n


def likelihood():
    """A likelihood function: prepares its datum once, then scores any parameter."""
    y, score = float(sys.argv[2]), None
    while True:
        theta = perform("score", score)
        score = -0.5 * (y - theta) ** 2


def asked():
    """Asks somebody for each step, who may take a while."""
    x = 0.0
    for i, y in enumerate(DATA):
        x += perform("step", x)
        factor(-2 * (y - x) ** 2 - 0.2257913526447274)      # the density of normal(x, 0.5) at y
    return x


def own():
    """Draws the steps itself, half of each from Python and half from the kernel."""
    import os, random, statistics
    factor(0.0)                     # up to the first question all particles are one
    x = 0.0
    for y in DATA:
        u = (int.from_bytes(os.urandom(7), "big") + 0.5) / 2 ** 56
        x += (random.gauss(0, 1) + statistics.NormalDist().inv_cdf(u)) / 2 ** 0.5
        factor(-2 * (y - x) ** 2 - 0.2257913526447274)
    return x


def box():
    """A part of a larger model: a step from where that is, and a look at it."""
    start, y = perform("where")
    x = sample(normal(start, 1.0), "x")
    observe(normal(x, 0.5), y, "y")
    return x


run({"box": box, "own": own, "asked": asked, "walk": walk, "finish": lambda: walk(True), "depth": depth, "likelihood": likelihood}[sys.argv[1]])
