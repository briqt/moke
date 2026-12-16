#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Build only a disposable observer. Never update the normal native lock or artifacts.
set -euo pipefail
cd "$(dirname "$0")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cp ../{native.py,regional-indicators.patch,stream-guards.patch} executed-actions.patch "$work/"
python3 - "$work/inputs.lock.json" <<'PY'
import json
from pathlib import Path
import sys
base = json.loads(Path("../inputs.lock.json").read_text())
observer = json.loads(Path("observer.json").read_text())
# native.py verifies all patch inputs, then the final tree after applying the stack.
for patch in base["patches"]:
    for filename in observer["outputs"]:
        patch["outputs"].pop(filename, None)
base["patches"].append(observer)
Path(sys.argv[1]).write_text(json.dumps(base))
PY
export MOKE_VT_NATIVE="$work/out"
python3 "$work/native.py" "$MOKE_VT_NATIVE"
python3 observe.py

# Run against the same verified, instrumented library. The older static
# archive cannot supply effective mouse state or in-batch invalidations.
(
    cd ../../../core/crates/moke-vt
    export CARGO_TARGET_DIR="$work/target"
    cargo test --offline --locked --lib engine::
    if [[ -n ${MOKE_VT_REPLAY:-} ]]; then
        : "${GOLDEN_SYMBOLS:?set the JDK symbol list}"
        cargo test --release --offline --locked java_semantics -- --ignored --nocapture
    fi
    if [[ ${MOKE_VT_BENCH:-0} == 1 ]]; then
        cargo test --release --offline --locked frame_costs -- --ignored --nocapture
    fi
)
