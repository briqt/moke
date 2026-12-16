#!/usr/bin/env bash
# Replay synthetic traces with the same locked native inputs as the app.
set -euo pipefail
cd "$(dirname "$0")/../.."
[[ $# -eq 2 && $1 == --host ]] || { echo "Usage: $0 --host CAPTURE_DIR" >&2; exit 1; }
captures="$(cd "$2" && pwd -P)"
case "$captures/" in "$PWD"/*) echo "Use an external capture directory" >&2; exit 1;; esac
export CARGO_NET_OFFLINE=true RUSTUP_AUTO_INSTALL=0
if bash scripts/verify-rust-core.sh check >/dev/null 2>&1; then
    export MOKE_VT_NATIVE="$(readlink -f app/libs/rust-core/native)"
    exec bash scripts/vt-review/host.sh "$captures"
fi
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
export MOKE_VT_NATIVE="$work/native"
python3 scripts/vt/native.py build "$MOKE_VT_NATIVE"
bash scripts/vt-review/host.sh "$captures"
