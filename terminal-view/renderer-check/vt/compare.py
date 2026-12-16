"""Compare ordered Canvas calls. Only two exact, reviewed frame pairs can differ per entry."""
from hashlib import sha256
from pathlib import Path
import sys


def frames(path):
    rows = {}
    for line in path.read_bytes().splitlines(keepends=True):
        if line.startswith(b"# "):
            name = line[2:].strip().decode()
            if name in rows:
                sys.exit("Repeated frame " + name)
            rows[name] = bytearray()
        else:
            rows[name].extend(line)
    return rows


expected = {}
for entry in Path(__file__).with_name("accepted.tsv").read_text().splitlines()[1:]:
    name, original, current, reason = entry.split("\t")
    expected[name] = (original, current, reason)

before, after = map(frames, map(Path, sys.argv[1:]))
if not before or list(before) != list(after):
    sys.exit("Missing, extra or reordered frames")
failures = 0
matches = 0
for name, left in before.items():
    right = after[name]
    if left == right:
        matches += 1
        continue
    pair = sha256(left).hexdigest(), sha256(right).hexdigest()
    if name in expected and pair == expected[name][:2]:
        print(name, expected[name][2], "accepted")
    else:
        print(name, "unexpected difference")
        failures += 1
print(len(before), "frames,", matches, "identical,", failures, "unexpected")
if failures:
    sys.exit(1)
