#!/usr/bin/env bash
# Content-based Rust core verification. Requires Bash and GNU coreutils; never invokes Cargo.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$REPO_ROOT/app/libs/rust-core"
FORMAT="moke-rust-core-v2"

fail() {
  printf 'rust-core: %s\nRebuild with: bash scripts/build-rust-core.sh\n' "$*" >&2
  exit 1
}

file_hash() {
  local result
  result="$(sha256sum < "$1")" || return
  printf '%s\n' "${result%% *}"
}

fingerprint() {
  (
    cd "$REPO_ROOT"
    printf '%s\0' \
      core/Cargo.toml \
      core/Cargo.lock \
      core/rust-toolchain.toml \
      scripts/build-rust-core.sh \
      scripts/fixtures/licenses/MPL-2.0.txt \
      scripts/notices.py \
      scripts/verify-rust-core.sh
    find core/crates scripts/vt \( -type f -o -type l \) ! -name '*.pyc' -print0
  ) | LC_ALL=C sort -z | while IFS= read -r -d '' path; do
    [ -f "$REPO_ROOT/$path" ] || exit 1
    hash="$(file_hash "$REPO_ROOT/$path")" || exit 1
    printf '%s\0%s\0' "$path" "$hash"
  done | { printf '%s\0' "$(uname -s)-$(uname -m)-aarch64-linux-android.30"; cat; } | sha256sum | cut -d ' ' -f 1
}

output_tree_hash() {
  local dir="$1"
  [ -s "$dir/jniLibs/arm64-v8a/libmoke_core.so" ] || return 1
  local host=so
  if [ "$(uname -s)" = Darwin ]; then host=dylib; fi
  [ -s "$dir/host/libmoke_core.$host" ] || return 1
  [ -s "$dir/native/include/ghostty/vt.h" ] || return 1
  [ -s "$dir/native/host/libghostty-vt.a" ] || return 1
  [ -s "$dir/native/android/libghostty-vt.a" ] || return 1
  [ -s "$dir/native/NOTICES.txt" ] || return 1
  [ -s "$dir/assets/notices/rust.txt" ] || return 1
  [ -s "$dir/kotlin/com/briqt/moke/core/uniffi/moke_core.kt" ] || return 1
  (
    cd "$dir"
    find assets jniLibs host kotlin native \( -type f -o -type l \) -print0
  ) | LC_ALL=C sort -z | while IFS= read -r -d '' rel; do
    [ ! -L "$dir/$rel" ] || exit 1
    hash="$(file_hash "$dir/$rel")" || exit 1
    printf '%s\0%s\0' "$rel" "$hash"
  done | sha256sum | cut -d ' ' -f 1
}

check() {
  [ -L "$OUT" ] && [ -d "$OUT" ] || fail 'artifact directory is missing.'
  local resolved stamp inputs actual
  resolved="$(readlink -f -- "$OUT")" || fail 'Cannot resolve rust-core directory.'
  [ "$(readlink -f -- "$REPO_ROOT/app/src/main/assets/build/NOTICES.txt")" = "$resolved/native/NOTICES.txt" ] ||
    fail 'packaged notices are missing or stale.'
  stamp="$resolved/rust-core.fingerprint"
  [ -f "$stamp" ] || fail 'fingerprint is missing.'
  [ "$(wc -c < "$stamp")" -le 256 ] || fail 'fingerprint is invalid.'
  local -a fields
  mapfile -t fields < "$stamp"
  [ "${#fields[@]}" -eq 3 ] || fail 'fingerprint is invalid.'
  [[ "${fields[0]}" == "$FORMAT" && "${fields[1]}" =~ ^[0-9a-f]{64}$ && "${fields[2]}" =~ ^[0-9a-f]{64}$ ]] || fail 'fingerprint is invalid.'
  inputs="$(fingerprint)" || fail 'Cannot fingerprint production inputs.'
  [ "$inputs" = "${fields[1]}" ] || fail 'artifacts are stale: Rust inputs or build settings changed.'
  actual="$(output_tree_hash "$resolved")" || fail 'Required outputs are missing or unreadable.'
  [ "$actual" = "${fields[2]}" ] || fail 'output contents do not match fingerprint (modified or damaged).'
  [ "$(readlink -f -- "$OUT")" = "$resolved" ] || fail 'artifact changed during verification; retry.'
  printf 'rust-core: artifacts are current (inputs=%s, outputs=%s).\n' "$inputs" "$actual"
}

case "${1:-check}" in
  fingerprint)
    [ "$#" -eq 1 ] || fail 'Usage: verify-rust-core.sh fingerprint'
    fingerprint
    ;;
  check)
    [ "$#" -le 1 ] || fail 'Usage: verify-rust-core.sh check'
    check
    ;;
  record)
    [ "$#" -eq 3 ] || fail 'Usage: verify-rust-core.sh record STAGE_DIR INPUT_FINGERPRINT'
    [ -d "$2" ] || fail 'Stage directory does not exist.'
    inputs="$(fingerprint)" || fail 'Cannot fingerprint production inputs.'
    [ "$inputs" = "$3" ] || fail 'Inputs changed during build; output was not published.'
    out_hash="$(output_tree_hash "$2")" || fail 'Stage directory is missing expected build outputs.'
    printf '%s\n%s\n%s\n' "$FORMAT" "$inputs" "$out_hash" > "$2/rust-core.fingerprint"
    ;;
  *) fail 'Usage: verify-rust-core.sh [check|fingerprint|record STAGE_DIR INPUT_FINGERPRINT]' ;;
esac
