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
