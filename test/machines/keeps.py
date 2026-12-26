# Keeps memory of several kinds and changes some of it. A line "change <seed>" changes pages, "sum" does not;
# both answer with a sum of what is in memory, and of what a second process sees that shares it since a fork.
import mmap, os, random, sys, zlib
MB = int(os.environ.get("MB", "16")); PAGE = 4096
private = mmap.mmap(-1, MB << 20, flags=mmap.MAP_PRIVATE | mmap.MAP_ANONYMOUS)
shared = mmap.mmap(-1, 4 << 20)
f = open("/tmp/keeps", "w+b"); f.truncate(4 << 20); mapped = mmap.mmap(f.fileno(), 4 << 20)
for i in range(0, len(private), PAGE): private[i:i + 8] = i.to_bytes(8, "little")
noise = os.open("/tmp/noise", os.O_RDWR | os.O_CREAT); os.write(noise, random.Random(1).randbytes(1 << 20))
ask, asked = os.pipe(); answer, answered = os.pipe()
def change(seed, m):
    r = random.Random(seed)
    for _ in range(30):
        at = r.randrange(len(m) // PAGE) * PAGE
        m[at:at + PAGE] = bytes([r.randrange(4)]) * PAGE
    # the kernel writes too, to memory that was read before
    for _ in range(10):
        at = r.randrange(len(m) - 9000)
        with memoryview(m) as v, v[at:at + 5000] as part: os.preadv(noise, [part], r.randrange(1 << 19))
    at = r.randrange(len(m) // PAGE - 8) * PAGE
    if m is private: m.madvise(mmap.MADV_DONTNEED, at, 8 * PAGE)
total = lambda: zlib.crc32(private)
if os.fork() == 0:
    os.close(asked)
    while line := os.read(ask, 9):
        seed = int(line)
        if seed: change(seed + 1, private)
        os.write(answered, b"%012d" % total())
    os._exit(0)
for line in sys.stdin:
    seed = int(line.split()[1]) if line.startswith("change") else 0
    if seed:
        for m in (private, shared, mapped): change(seed, m)
        f.seek(PAGE * (seed % 1000)); f.write(b"w" * 10); f.flush()
        # memory that is released and allocated again
        again = bytearray(os.urandom(1)) * (3 << 20); del again
    os.write(asked, b"%09d" % seed)
    other = os.read(answer, 12).decode()
    print(total(), zlib.crc32(shared), zlib.crc32(mapped), zlib.crc32(open("/tmp/keeps", "rb").read()), other, flush=True)
