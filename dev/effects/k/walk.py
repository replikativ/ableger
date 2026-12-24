from ppl import sample, observe, perform
def positions(x=0.0):            # a generator, so state is on a suspended Python frame
    while True:
        x = sample("normal", x, 1.0); yield x
def follow(ys, xs):              # recursion with an effect in the middle of a comprehension
    if not ys: return []
    x = next(xs); observe(["normal", x, 0.7], ys[0])
    return [x] + follow(ys[1:], xs)
perform("return", follow([0.8, 1.9, 1.4, 2.6, 3.9, 3.1], positions()))
