"""An outbreak in a town, seen through reported cases. An ordinary simulator, except that it asks for
its random numbers and says what was observed. MB of memory stand for the state of a larger one."""
import os, sys
sys.path.insert(0, "/guest")
from machine import observe, run, sample

CASES = [1, 3, 2, 6, 7, 13, 18, 27, 33, 39, 42, 35, 30, 21, 17, 10]
ballast = bytearray(b"1") * (int(os.environ.get("MB", "0")) << 20)


class Town:
    def __init__(self, people, ill):
        self.healthy, self.ill, self.history = people - ill, ill, []

    def day(self, contagion, recovery, t):
        people = self.healthy + self.ill + sum(r for _, r in self.history)
        new = min(self.healthy, sample(["poisson", contagion * self.healthy * self.ill / people + 1e-9], f"new{t}"))
        well = min(self.ill, sample(["poisson", recovery * self.ill + 1e-9], f"well{t}"))
        self.healthy -= new; self.ill += new - well
        self.history.append((new, well))
        for i in range(0, len(ballast) // 50, 4096): ballast[i] = t   # 2 % of it changes each day
        return new


def outbreak():
    contagion, recovery = sample(["gamma", 8.0, 0.1], "contagion"), sample(["beta", 4.0, 8.0], "recovery")
    town = Town(1000, 5)
    for t, seen in enumerate(CASES):
        observe(["poisson", 0.4 * town.day(contagion, recovery, t) + 0.1], seen, f"seen{t}")
    return [contagion, recovery, town.ill]


run(outbreak)
