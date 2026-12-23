#!/usr/bin/env python3
"""Collect the license notices of linked components, each distinct text once under the names it covers.

As a program: notices.py OUTPUT < LIST, one "component version<TAB>directory" per line of the web viewer.
"""
import re
import sys
from functools import cache
from pathlib import Path

NAME = re.compile(r"(licen[sc]e|unlicense|copying|copyright|notice|acknowledgements)", re.I)
TERMS = re.compile(r"(licen[sc]e|unlicense|copying)", re.I)
# A line that names a year or a holder, unlike the word in the terms themselves.
HOLDER = re.compile(r"^\W*(?:portions )?(?:copyrights?\b(?: in\b)?|©)(?!\s*(?:[\[{<,.]|$|notice|license|holder|owner"
                    r"|law|and\b|or\b|statement|interest))", re.I | re.M)
SIGN = re.compile(r"copyright|©|\(c\)", re.I)
COMMENT = re.compile(r"\s*(?://[/!]?|/\*[*!]?|\*/|\*|#)")

JITTER = "aws-lc/third_party/jitterentropy/jitterentropy-library/src"
# Copyright lines that must be there, by file and holder. In a license file the line is only checked. From any other
# file the comment around it is quoted, for components whose license files name nobody and for code of others.
# A key with a version makes every other version of that component fail until its sources are reviewed.
REQUIRED = {
    # Rust
    "aws-lc-rs": [("src/hmac.rs", "Brian Smith"), ("src/debug.rs", "Trent Clarke"), ("src/aead/chacha.rs", "Google Inc.")],
    "aws-lc-sys": [("aws-lc/LICENSE", "The OpenSSL Project"), ("aws-lc/third_party/fiat/LICENSE", "fiat-crypto"),
                   (f"{JITTER}/jitterentropy-gcd.c", "Joshua E. Hill"), (f"{JITTER}/jitterentropy-gcd.c", "Stephan Mueller")],
    "camino": [("src/lib.rs", "The camino Contributors")],
    "crypto-bigint": [("src/modular/safegcd.rs", "Privacy Scaling Explorations Team")],
    "crypto-primes": [("src/hazmat/libm.rs", "Sun Microsystems")],
    "curve25519-dalek": [("LICENSE", "The Beneficial AI Foundation"), ("ACKNOWLEDGEMENTS.md", "The Go Authors"),
                         ("src/scalar.rs", "Brian Smith"),
                         ("src/backend/serial/scalar_mul/pippenger.rs", "Oleg Andreev")],
    "der": [("src/datetime.rs", "The humantime Developers")],
    "encoding_rs": [("LICENSE-MIT", "Mozilla Foundation"), ("LICENSE-WHATWG", "WHATWG")],
    "futures-channel": [("src/mpsc/queue.rs", "Dmitry Vyukov")],
    "polyval 0.6.2": [("src/backend/soft64.rs", "Thomas Pornin")],
    "polyval 0.7.3": [("src/field_element/mul64.rs", "Thomas Pornin"),
                      ("src/backend/intrinsics/armv8.rs", "HPCrypt Contributors")],
    "prost": [("README.md", "Dan Burkert &")],
    "russh": [("src/session.rs", "Pierre-Étienne Meunier")],
    "russh-cryptovec": [("src/lib.rs", "Pierre-Étienne Meunier")],
    "serde_json": [("src/lexical/mod.rs", "Alexander Huszagh")],
    # Go
    "github.com/golang/groupcache": [("lru/lru.go", "Google Inc.")],
    "github.com/google/btree": [("btree_generic.go", "Google Inc.")],
    "github.com/klauspost/compress": [("LICENSE", "Klaus Post"), ("zstd/internal/xxhash/LICENSE.txt", "Caleb Spare")],
    "github.com/tailscale/wireguard-go": [("tun/tun.go", "WireGuard LLC"), ("tun/tun.go", "Tailscale Inc & contributors")],
    "go4.org/mem": [("mem.go", "The Go4 AUTHORS")],
    "gvisor.dev/gvisor": [("pkg/sync/gate_unsafe.go", "The gVisor Authors")],
    # Web viewer
    "dompurify": [("dist/purify.es.mjs", "Cure53 and other contributors")],
    "marked": [("lib/marked.esm.js", "Christopher Jeffrey"), ("LICENSE.md", "MarkedJS")],
}
# Published without a copyright line in any file.
UNSIGNED = set("""anyhow cargo-platform cargo_metadata fastrand itoa once_cell pin-project-lite rsa russh-sftp russh-util
semver serde serde_bytes serde_core simdutf8 thiserror uniffi uniffi_core uniffi_pipeline zmij""".split())


def license_files(directory):
    directory = Path(directory)
    # A REUSE folder names its files after the licenses.
    every = directory.name.lower() in ("licenses", "licences")
    return [p for p in sorted(directory.iterdir())
            if p.is_file() and (every or NAME.match(p.name)) and p.suffix not in (".go", ".rs")]


def comment_around(lines, at):
    first = last = at
    while first and COMMENT.match(lines[first - 1]):
        first -= 1
    while last + 1 < len(lines) and COMMENT.match(lines[last + 1]):
        last += 1
    plain = [re.sub(r"\s*\*/\s*$", "", line[m.end():] if (m := COMMENT.match(line)) else line) for line in lines[first:last + 1]]
    return "\n".join(line.removeprefix(" ") for line in plain).strip("\n")


def collect(component, folders, fallback=()):
    """The notices of one component as (component, text) pairs. The first folder is the root of its sources."""
    name, root = component.rsplit(" ", 1)[0], Path(folders[0])
    files = [p for folder in folders for p in license_files(folder)]
    texts = [p.read_text(encoding="utf-8") for p in files]
    # Neither other notices nor the licenses of code further down replace the license of the component.
    if not any(TERMS.match(p.relative_to(root).parts[0]) for p in files):
        if not fallback:
            sys.exit(f"No license file: {component}")
        texts += fallback
    reviewed = [key for key in REQUIRED if key.startswith(f"{name} ")]
    if reviewed and component not in reviewed:
        sys.exit(f"{component}: only {', '.join(reviewed)} reviewed in scripts/notices.py")
    lines = cache(lambda path: path.read_text(encoding="utf-8").splitlines() if path.is_file() else [])
    quoted = []
    for file, holder in REQUIRED.get(component) or REQUIRED.get(name, ()):
        path = root / file
        at = next((i for i, line in enumerate(lines(path)) if holder in line and SIGN.search(line)), None)
        if at is None:
            sys.exit(f"{component}: no copyright line of {holder} in {file}. Review scripts/notices.py")
        if path not in files:
            quoted.append(comment_around(lines(path), at))
    if not quoted and name not in UNSIGNED and not any(HOLDER.search(text) for text in texts):
        sys.exit(f"No copyright line: {component}. Look for one in its sources and list it in scripts/notices.py")
    return [(component, text) for text in [*dict.fromkeys(quoted), *texts]]


def write(output, entries):
    """Write (component, text) pairs. The app splits the result at its "== names ==" lines."""
    texts = {}
    for name, text in entries:
        lines = [line.rstrip() for line in text.lstrip("\ufeff").splitlines()]
        if not any(lines) or any(re.fullmatch(r"== .* ==", line) for line in lines):
            sys.exit(f"Unusable license text: {name}")
        # Copies often differ in wrapping only.
        names, variants = texts.setdefault(" ".join(" ".join(lines).split()), (set(), set()))
        names.add(name)
        variants.add("\n".join(lines).strip("\n"))
    if not texts:
        sys.exit("No license texts")
    # Texts under the same names keep their order: a quoted copyright line comes before the terms it belongs to.
    sections = {}
    for names, variants in texts.values():
        sections.setdefault(", ".join(sorted(names, key=lambda name: (name.lower(), name))), []).append(min(variants))
    parts = [part for names in sorted(sections) for part in (f"== {names} ==", *sections[names])]
    Path(output).write_text("\n\n".join(parts) + "\n", encoding="utf-8")


if __name__ == "__main__":
    rows = sorted(row.split("\t") for row in sys.stdin.read().splitlines())
    write(sys.argv[1], [entry for component, directory in rows for entry in collect(component, [directory])])
