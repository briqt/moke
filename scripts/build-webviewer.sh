#!/usr/bin/env bash
# Build the offline WebView file viewer & editor bundle into app/src/main/assets/viewer/.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODULE="$REPO_ROOT/webviewer"
OUT_DIR="$REPO_ROOT/app/src/main/assets/viewer"
VERIFY="$REPO_ROOT/scripts/verify-webviewer.sh"

if [ "${1:-}" != "--rebuild" ] && [ -f "$MODULE/package-lock.json" ] && bash "$VERIFY" check >/dev/null 2>&1; then
  bash "$VERIFY" check
  exit 0
fi

command -v node >/dev/null 2>&1 || { echo "node is required to build webviewer" >&2; exit 1; }
command -v npm >/dev/null 2>&1 || { echo "npm is required to build webviewer" >&2; exit 1; }

# Code, versions and notices all come from the installed packages, so install exactly what is locked.
[ -f "$MODULE/package-lock.json" ] || { echo "webviewer/package-lock.json is missing" >&2; exit 1; }
inputs="$(bash "$VERIFY" fingerprint)"
(cd "$MODULE" && npm ci --ignore-scripts --no-audit --no-fund)

mkdir -p "$REPO_ROOT/build/webviewer"
STAGE="$(mktemp -d "$REPO_ROOT/build/webviewer/stage.XXXXXXXX")"
cleanup() {
  rm -rf -- "$STAGE"
}
trap cleanup EXIT

node "$MODULE/build.mjs" "$STAGE" | python3 "$REPO_ROOT/scripts/notices.py" "$STAGE/NOTICES.txt"
bash "$VERIFY" record "$STAGE" "$inputs"

mkdir -p "$OUT_DIR"
rm -f -- "$OUT_DIR"/*
cp -f -- "$STAGE"/* "$OUT_DIR/"
bash "$VERIFY" check
