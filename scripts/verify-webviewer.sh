#!/usr/bin/env bash
# Content-based webviewer bundle verification. Requires Bash and GNU coreutils; never invokes Node.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="$REPO_ROOT/app/src/main/assets/viewer"
STAMP="$OUT_DIR/viewer.fingerprint"
FORMAT="moke-webviewer-v1"
EXPECTED_OUTPUTS=(NOTICES.txt viewer.css viewer.html viewer.js)

fail() {
  printf 'webviewer: %s\nRebuild with: bash scripts/build-webviewer.sh\n' "$*" >&2
  exit 1
}

file_hash() {
  local result
  result="$(sha256sum < "$1")" || return
  printf '%s\n' "${result%% *}"
}

inputs_fingerprint() {
  (
    cd "$REPO_ROOT"
    printf '%s\0' \
      webviewer/.npmrc \
      webviewer/package.json \
      webviewer/package-lock.json \
      webviewer/build.mjs \
      scripts/build-webviewer.sh \
      scripts/notices.py \
      scripts/verify-webviewer.sh
    find webviewer/src -type f -print0
  ) | LC_ALL=C sort -z | while IFS= read -r -d '' path; do
    [ -f "$REPO_ROOT/$path" ] || exit 1
    hash="$(file_hash "$REPO_ROOT/$path")" || exit 1
    printf '%s\0%s\0' "$path" "$hash"
  done | sha256sum | cut -d ' ' -f 1
}

outputs_fingerprint() {
  local target_dir="$1"
  local name hash
  for name in "${EXPECTED_OUTPUTS[@]}"; do
    [ -s "$target_dir/$name" ] || return 1
    hash="$(file_hash "$target_dir/$name")" || return 1
    printf '%s\0%s\0' "$name" "$hash"
  done | sha256sum | cut -d ' ' -f 1
}

verify_inventory() {
  local target_dir="$1"
  [ -d "$target_dir" ] || fail 'viewer asset directory is missing.'
  shopt -s nullglob dotglob
  local files=("$target_dir"/*)
  shopt -u nullglob dotglob
  [ "${#files[@]}" -eq 5 ] || fail 'unexpected viewer asset inventory.'
  local f base
  for f in "${files[@]}"; do
    [ -f "$f" ] || fail "unexpected directory in viewer assets: ${f##*/}"
    base="${f##*/}"
    case "$base" in
      NOTICES.txt|viewer.css|viewer.html|viewer.js|viewer.fingerprint) ;;
      *) fail "unexpected viewer asset: $base" ;;
    esac
  done
}

check() {
  verify_inventory "$OUT_DIR"
  [ -f "$STAMP" ] || fail 'viewer.fingerprint is missing.'
  [ "$(wc -c < "$STAMP")" -le 256 ] || fail 'viewer.fingerprint is invalid.'
  local -a fields
  mapfile -t fields < "$STAMP"
  [ "${#fields[@]}" -eq 3 ] || fail 'viewer.fingerprint is invalid.'
  [[ "${fields[0]}" == "$FORMAT" && "${fields[1]}" =~ ^[0-9a-f]{64}$ && "${fields[2]}" =~ ^[0-9a-f]{64}$ ]] \
    || fail 'viewer.fingerprint is invalid.'
  local inputs actual
  inputs="$(inputs_fingerprint)" || fail 'cannot fingerprint webviewer inputs.'
  [ "$inputs" = "${fields[1]}" ] || fail 'bundle is stale: webviewer sources or lockfile changed.'
  actual="$(outputs_fingerprint "$OUT_DIR")" || fail 'cannot hash viewer bundle outputs.'
  [ "$actual" = "${fields[2]}" ] || fail 'viewer bundle content does not match viewer.fingerprint.'
  printf 'webviewer: bundle is current (inputs=%s, bundle=%s).\n' "$inputs" "$actual"
}

case "${1:-check}" in
  fingerprint)
    [ "$#" -eq 1 ] || fail 'Usage: verify-webviewer.sh fingerprint'
    inputs_fingerprint
    ;;
  check)
    [ "$#" -le 1 ] || fail 'Usage: verify-webviewer.sh check'
    check
    ;;
  record)
    [ "$#" -eq 3 ] || fail 'Usage: verify-webviewer.sh record STAGE_DIR INPUT_FINGERPRINT'
    inputs="$(inputs_fingerprint)" || fail 'cannot fingerprint webviewer inputs.'
    [ "$inputs" = "$3" ] || fail 'webviewer inputs changed during build; output was not published.'
    bundle_hash="$(outputs_fingerprint "$2")" || fail 'build did not produce complete viewer assets.'
    printf '%s\n%s\n%s\n' "$FORMAT" "$inputs" "$bundle_hash" > "$2/viewer.fingerprint"
    verify_inventory "$2"
    ;;
  *) fail 'Usage: verify-webviewer.sh [check|fingerprint|record STAGE_DIR INPUT_FINGERPRINT]' ;;
esac
