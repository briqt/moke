#!/usr/bin/env bash
# Compare the distributed bytes. Host libraries, symbol files and APK signatures
# have separate lifecycles and are not part of the reproducibility comparison.
set -euo pipefail
cd "$(dirname "$0")/.."
bash scripts/verify-rust-core.sh check
out=app/libs/rust-core
files=(jniLibs/arm64-v8a/libmoke_core.so kotlin/com/briqt/moke/core/uniffi/moke_core.kt native/NOTICES.txt)
(cd "$out"; sha256sum "${files[@]}")

case "$1" in
  rebuild)
    mkdir -p build
    tmp="$(mktemp -d "$PWD/build/core-rebuild.XXXXXXXX")"
    trap 'rm -rf -- "$tmp"' EXIT
    mkdir "$tmp/core"
    cp -R core/{Cargo.toml,Cargo.lock,rust-toolchain.toml,crates} "$tmp/core/"
    cp -R scripts "$tmp/"
    export MOKE_VT_ROOT="${MOKE_VT_ROOT:-$PWD/build/vt-inputs}"
    CARGO_NET_OFFLINE=true bash "$tmp/scripts/build-rust-core.sh" --distribution-only
    for path in "${files[@]}"; do
      cmp "$out/$path" "$tmp/build/distribution/$path"
    done
    echo "Independent Rust core rebuild matched."
    ;;
  apk)
    python3 - "$out" "$2" <<'PY'
import hashlib
import json
from pathlib import Path
import sys
import zipfile

root, apk = map(Path, sys.argv[1:])
expected = json.loads(Path("scripts/vt/inputs.lock.json").read_text())["notices_sha256"]
with zipfile.ZipFile(apk) as z:
    for name, source in {
        "lib/arm64-v8a/libmoke_core.so": "jniLibs/arm64-v8a/libmoke_core.so",
        "assets/build/NOTICES.txt": "native/NOTICES.txt",
    }.items():
        if z.namelist().count(name) != 1 or z.read(name) != (root / source).read_bytes():
            sys.exit(f"{apk}: missing, duplicate or mismatched {name}")
    if hashlib.sha256(z.read("assets/build/NOTICES.txt")).hexdigest() != expected:
        sys.exit("APK notices differ from the locked text")
    for item in sorted(z.infolist(), key=lambda entry: entry.filename):
        print(hashlib.sha256(z.read(item)).hexdigest(), item.filename)
PY
    sha256sum "$2"
    ;;
  *) echo "Usage: $0 rebuild | apk FILE" >&2; exit 1 ;;
esac
