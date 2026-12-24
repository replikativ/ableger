from ppl import sample, observe, perform
def count(): return 1 + count() if sample("flip", 0.5) else 0
n = count(); observe(["normal", n, 1.0], 3.0); perform("return", n)
