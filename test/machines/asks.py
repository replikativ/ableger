import random, sys
sys.path.insert(0, "/guest")
import machine


def program():
    total, seen = 0, []
    print("this goes to stderr")
    while True:
        a = machine.perform("ask", total)
        if a == "stop":
            return {"total": total, "seen": seen}
        if a == "random":
            seen.append(random.random())
        elif a == "fail":
            raise ValueError("no")
        elif a == "sleep":
            while True: pass
        elif a == "grow":
            total += 1; seen.append("x" * 2000000)
            machine.perform("big", seen[-1])
        else:
            total += a


machine.run(program)
