#!/usr/bin/env bash
# Isolated regression tests for verify-rust-core.sh; touches no real build outputs or toolchains.
set -euo pipefail

SOURCE_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FIXTURE="$(mktemp -d)"
trap 'rm -rf -- "$FIXTURE"' EXIT

mkdir -p "$FIXTURE"/{scripts/vt,app/src/main/assets/build,core/crates/moke-telnet/src,app/libs/rust-core-artifacts}
cp "$SOURCE_ROOT/scripts/verify-rust-core.sh" "$FIXTURE/scripts/verify-rust-core.sh"
cp "$SOURCE_ROOT/scripts/build-rust-core.sh" "$FIXTURE/scripts/build-rust-core.sh"
cp "$SOURCE_ROOT/scripts/notices.py" "$FIXTURE/scripts/notices.py"
cp -R "$SOURCE_ROOT/scripts/fixtures" "$FIXTURE/scripts/fixtures"
printf '[workspace]\n' > "$FIXTURE/core/Cargo.toml"
printf 'version = 4\n' > "$FIXTURE/core/Cargo.lock"
printf '[toolchain]\nchannel = "1.100.1"\n' > "$FIXTURE/core/rust-toolchain.toml"
printf 'pub fn ok() {}\n' > "$FIXTURE/core/crates/moke-telnet/src/lib.rs"

cp -R "$SOURCE_ROOT/scripts/vt/." "$FIXTURE/scripts/vt/"
python3 - "$FIXTURE/scripts/vt/inputs.lock.json" <<'PY'
import hashlib, json, sys
from pathlib import Path
lock = json.loads(Path(sys.argv[1]).read_text())
Path(sys.argv[1]).write_text(json.dumps(lock | {"notices_sha256": hashlib.sha256(b"NOTICES.txt\n").hexdigest()}))
PY
CHECK="$FIXTURE/scripts/verify-rust-core.sh"
OUT="$FIXTURE/app/libs/rust-core"

fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }
reject() {
  if bash "$CHECK" check > "$FIXTURE/check.log" 2>&1; then fail "$1 was accepted"; fi
  grep -q 'Rebuild with: bash scripts/build-rust-core.sh' "$FIXTURE/check.log" || fail 'missing rebuild guidance'
  printf 'PASS: rejected %s\n' "$1"
}

reject 'missing rust-core directory'

STAGE="$FIXTURE/app/libs/rust-core-artifacts/gen.1"
mkdir -p "$STAGE/jniLibs/arm64-v8a" "$STAGE/host" "$STAGE/kotlin/com/briqt/moke/core/uniffi"
mkdir -p "$STAGE"/native/{host,android,include/ghostty} "$STAGE/assets/notices"
printf '== notices ==\n' > "$STAGE/assets/notices/rust.txt"
for file in host/libghostty-vt.a android/libghostty-vt.a include/ghostty/vt.h NOTICES.txt; do
  echo "$file" > "$STAGE/native/$file"
done
asset="$FIXTURE/app/src/main/assets/build/NOTICES.txt"
ln -s ../../../../libs/rust-core/native/NOTICES.txt "$asset"
host=so
if [ "$(uname -s)" = Darwin ]; then host=dylib; fi
printf 'elf-android\n' > "$STAGE/jniLibs/arm64-v8a/libmoke_core.so"
printf 'elf-host\n' > "$STAGE/host/libmoke_core.$host"
printf 'package com.briqt.moke.core.uniffi\n' > "$STAGE/kotlin/com/briqt/moke/core/uniffi/moke_core.kt"

bash "$CHECK" record "$STAGE" "$(bash "$CHECK" fingerprint)"
ln -s "rust-core-artifacts/gen.1" "$OUT"
bash "$CHECK" check
printf 'PASS: accepted valid recorded generation\n'

# Modifying any Rust source invalidates check even if mtime is preserved
cp -p "$FIXTURE/core/crates/moke-telnet/src/lib.rs" "$FIXTURE/saved.rs"
printf 'pub fn changed() {}\n' > "$FIXTURE/core/crates/moke-telnet/src/lib.rs"
touch -r "$FIXTURE/saved.rs" "$FIXTURE/core/crates/moke-telnet/src/lib.rs"
reject 'stale Rust source with preserved mtime'
cp -p "$FIXTURE/saved.rs" "$FIXTURE/core/crates/moke-telnet/src/lib.rs"
bash "$CHECK" check

# Modifying any output file invalidates check
printf 'tampered\n' > "$STAGE/host/libmoke_core.$host"
reject 'tampered host shared library'
printf 'elf-host\n' > "$STAGE/host/libmoke_core.$host"
bash "$CHECK" check

# Removing host shared library invalidates check
rm -f "$STAGE/host/libmoke_core.$host"
reject 'missing host shared library'
printf 'elf-host\n' > "$STAGE/host/libmoke_core.$host"
bash "$CHECK" check

for file in "$FIXTURE/scripts/vt/"{inputs.lock.json,native.py,*.patch,base64ct-MIT.txt} \
    "$FIXTURE/scripts/notices.py" "$STAGE/assets/notices/rust.txt" \
    "$STAGE/native/"{host/libghostty-vt.a,android/libghostty-vt.a,include/ghostty/vt.h,NOTICES.txt}; do
  cp -p "$file" "$FIXTURE/saved"
  echo modified >> "$file"
  touch -r "$FIXTURE/saved" "$file"
  reject "modified ${file#"$FIXTURE/"}"
  mv "$FIXTURE/saved" "$file"
done
builder="$FIXTURE/scripts/vt/native.py"
for change in 's/-Dsimd=true/-Dsimd=false/' 's/aarch64-linux-android.30/aarch64-linux-android.31/'; do
  cp -p "$builder" "$FIXTURE/saved"
  sed "$change" "$FIXTURE/saved" > "$builder"
  touch -r "$FIXTURE/saved" "$builder"
  reject "native setting change $change"
  mv "$FIXTURE/saved" "$builder"
done
cp "$STAGE/rust-core.fingerprint" "$FIXTURE/stamp"
sed 's/v2/v1/' "$FIXTURE/stamp" > "$STAGE/rust-core.fingerprint"
reject 'old cache format'
mv "$FIXTURE/stamp" "$STAGE/rust-core.fingerprint"
bash "$CHECK" check

# The package must carry every notice as it was built or reviewed.
mkdir -p "$FIXTURE/netbridge" "$FIXTURE/app/src/main/assets/"{notices,viewer}
cp "$SOURCE_ROOT/scripts/"{app-notices.sha256,build-netbridge.sh,verify-core-distribution.sh,verify-netbridge.sh} "$FIXTURE/scripts/"
cp "$SOURCE_ROOT/netbridge/"go.{mod,sum} "$FIXTURE/netbridge/"
app="$FIXTURE/app/src/main/assets/notices/app.txt"
cp "$SOURCE_ROOT/app/src/main/assets/notices/app.txt" "$app"
printf '== viewer ==\n\nTerms\n' > "$FIXTURE/app/src/main/assets/viewer/NOTICES.txt"
package() {
  (cd "$FIXTURE" && python3 - "$@" <<'PY'
import sys, zipfile
from pathlib import Path
core, go = Path("app/libs/rust-core"), b"== go ==\n\nTerms\n"
files = {
    "lib/arm64-v8a/libmoke_core.so": (core / "jniLibs/arm64-v8a/libmoke_core.so").read_bytes(),
    "assets/build/NOTICES.txt": (core / "native/NOTICES.txt").read_bytes(),
    "assets/notices/rust.txt": (core / "assets/notices/rust.txt").read_bytes(),
    "assets/notices/go.txt": go,
    **{f"assets/{name}": Path("app/src/main/assets", name).read_bytes() for name in ("notices/app.txt", "viewer/NOTICES.txt")},
}
if sys.argv[1:]:
    files[sys.argv[1]] = b"== "
for path, entries in {"app/libs/netbridge.aar": {"assets/notices/go.txt": go}, "app.apk": files}.items():
    with zipfile.ZipFile(path, "w") as z:
        for name, content in entries.items():
            z.writestr(zipfile.ZipInfo(name), content)
PY
  )
  bash "$FIXTURE/scripts/verify-netbridge.sh" record "$FIXTURE/app/libs/netbridge.aar" \
    "$(bash "$FIXTURE/scripts/verify-netbridge.sh" fingerprint)"
  bash "$FIXTURE/scripts/verify-core-distribution.sh" apk app.apk > "$FIXTURE/apk.log" 2>&1
}
package || fail 'a complete package was rejected'
for name in notices/app.txt notices/go.txt notices/rust.txt viewer/NOTICES.txt; do
  if package "assets/$name"; then fail "a package with a cut $name was accepted"; fi
  grep -q "mismatched assets/$name" "$FIXTURE/apk.log" || fail "wrong reason for a cut $name"
done
cp "$app" "$FIXTURE/saved"
for edit in '/^== libffi/,/^== Protocol/{/^== Protocol/!d;}' 's/WITHOUT WARRANTY OF ANY KIND/WITH EVERY WARRANTY/'; do
  sed "$edit" "$FIXTURE/saved" > "$app"
  ! cmp -s "$app" "$FIXTURE/saved" || fail 'the edit changed nothing'
  if package; then fail 'an unreviewed app.txt was accepted'; fi
  grep -q 'differs from the reviewed text' "$FIXTURE/apk.log" || fail 'wrong reason for an unreviewed app.txt'
done
cp "$FIXTURE/saved" "$app"
printf 'PASS: packages must carry the built and reviewed notices\n'

rm "$asset"
reject 'missing APK asset'
rm "$STAGE/native/NOTICES.txt"
if bash "$CHECK" record "$STAGE" "$(bash "$CHECK" fingerprint)" 2>/dev/null; then
  fail 'recorded incomplete native outputs'
fi

printf 'PASS: all verify-rust-core regressions passed\n'
