"""Compare private replay dumps. Only counts go to stdout."""
from collections import Counter, defaultdict
from pathlib import Path
from statistics import median
import json
import sys

STATE = "cols rows history alternate x y visible shape pending cursorKeys keypad tracking alternateScroll paste reverse palette".split()
FIELDS = "text width fg bg flags".split()


def load(path):
    result = {}
    for line in path.read_text().splitlines():
        tag, _, value = line.partition(" ")
        if tag == "T":
            trace = value
            block = observation = 0
            commands = Counter()
        elif tag == "B":
            observation += 1
            block = int(value)
        elif tag == "S":
            fields = value.split()
            assert len(fields) == len(STATE)
            result[trace, observation, block, "state"] = dict(zip(STATE, fields))
        elif tag == "R":
            row, wrap, *cells = value.split()
            key = trace, observation, block, "state"
            assert len(cells) == int(result[key]["cols"])
            result[trace, observation, block, "row", int(row)] = (wrap, cells)
        elif tag == "E":
            source, sequence, payload = value.split(" ", 2)
            result[trace, int(source), "event", int(sequence)] = payload
        elif tag == "L":
            y, x, uri = value.split()
            result[trace, observation, block, "uri", int(y), int(x)] = uri
        else:
            assert tag in "ACFHIU"
            commands[tag] += 1
            result[trace, observation + (tag == "A"), block, tag, commands[tag]] = value
    return result


def compare(root):
    java, rust = (load(root / (engine + ".dump")) for engine in ("java", "rust"))
    changes = []
    counts = defaultdict(Counter)
    for key in dict.fromkeys([*java, *rust]):
        a, b = java.get(key), rust.get(key)
        report = counts[key[0]]
        if key[2] == "event":
            if a != b:
                changes.append([*key, a, b])
                report["event"] += 1
        elif key[3] == "state":
            report["points"] += 1
            for name in STATE:
                if a[name] != b[name]:
                    changes.append([*key, name, a[name], b[name]])
                    report[name] += 1
        elif key[3] == "row":
            if a is None or b is None:
                changes.append([*key, "missing", a is None, b is None])
                report["missing"] += 1
                continue
            if a[0] != b[0]:
                changes.append([*key, "wrap", a[0], b[0]])
                report["wrap"] += 1
            assert len(a[1]) == len(b[1])
            report["cells"] += len(a[1])
            for x, (left, right) in enumerate(zip(a[1], b[1])):
                if left == right:
                    continue
                report["different"] += 1
                for field, av, bv in zip(FIELDS, left.split(":"), right.split(":"), strict=True):
                    if av != bv:
                        changes.append([*key, x, field, av, bv])
                        report[field] += 1
        elif a != b:
            changes.append([*key, a, b])
            report[key[3]] += 1
    (root / "differences.json").write_text(json.dumps(changes, indent=1))
    for name, report in counts.items():
        print(name, dict(report))
    print("total", dict(sum(counts.values(), Counter())))


def throughput(root):
    pairs = defaultdict(dict)
    expected = sum(len(bytes.fromhex(line[5:])) for path in (root / "traces").glob("*.trace")
                   for line in path.read_text().splitlines() if line.startswith("data "))
    for line in (root / "timing.tsv").read_text().splitlines():
        n, engine, size, ns, wall, read, resize, lifecycle = line.split()
        assert int(size) == expected * 250 and 0 < int(ns) <= int(wall)
        pairs[int(n)][engine] = int(size) * 1e9 / int(ns) / (1 << 20)
    assert sorted(pairs) == list(range(1, 6))
    results = [(p["java"], p["rust"], p["rust"] / p["java"]) for p in pairs.values()]
    print("bytes per pass", expected)
    for data in [*results, list(map(median, zip(*results)))]:
        print("%.4f %.4f %.4f" % tuple(data))


if __name__ == "__main__":
    directory = Path(sys.argv[1])
    compare(directory)
    throughput(directory)
