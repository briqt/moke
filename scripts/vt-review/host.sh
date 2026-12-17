#!/usr/bin/env bash
# Offline host replay. All captures and observations stay outside the source tree.
set -euo pipefail
umask 077
cd "$(dirname "$0")/../.."
out="$(cd "$1" && pwd)"
case "$out/" in "$PWD"/*) echo "Use an external private capture directory" >&2; exit 1;; esac
compare="$PWD/scripts/vt-review/compare.py"
work="$PWD/build/vt-review/host"
export CARGO_NET_OFFLINE=true CARGO_TARGET_DIR="$work/target"
for input in palette java.dump SHA256SUMS; do
    [[ -s "$out/$input" ]] || { echo "Missing frozen input: $input" >&2; exit 1; }
done
(cd core/crates/moke-vt && cargo build --release --example replay --features replay --locked)
cd "$out"
shasum -a 256 -c SHA256SUMS
rust_cmd="$work/target/release/examples/replay"
traces=(traces/*.trace)
"$rust_cmd" dump palette "${traces[@]}" >rust.dump 2>rust.export
: > rust-timing.tsv
for round in 1 2 3 4 5; do
    timing=$("$rust_cmd" bench palette "${traces[@]}")
    echo "$round rust $timing" | tee -a rust-timing.tsv
done
python3 "$compare" "$out" | tee summary.txt
