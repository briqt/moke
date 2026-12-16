#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Build only a disposable observer. Never update the normal native lock or artifacts.
set -euo pipefail
cd "$(dirname "$0")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
root="$(cd ../../.. && pwd)"
if bash "$root/scripts/verify-rust-core.sh" check >/dev/null 2>&1; then
    export MOKE_VT_NATIVE="$(readlink -f "$root/app/libs/rust-core/native")"
else
    export MOKE_VT_NATIVE="$work/native"
    python3 "$root/scripts/vt/native.py" build "$MOKE_VT_NATIVE"
fi
python3 observe.py

# Use the production observer and the same signed upstream source for both tests.
(
    cd ../../../core/crates/moke-vt
    export CARGO_TARGET_DIR="$work/target"
    cargo test --offline --locked --lib engine::
    if [[ -n ${MOKE_VT_REPLAY:-} ]]; then
        if [[ -z ${GOLDEN_SYMBOLS:-} ]]; then
            cat > "$work/Categories.java" <<'JAVA'
class Categories {
    public static void main(String[] args) {
        for (int cp = 128; cp <= Character.MAX_CODE_POINT; cp++) {
            switch (Character.getType(cp)) {
                case Character.PRIVATE_USE, Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL,
                     Character.MODIFIER_SYMBOL, Character.OTHER_SYMBOL -> System.out.println(cp);
            }
        }
    }
}
JAVA
            export GOLDEN_SYMBOLS="$work/categories.txt"
            java "$work/Categories.java" > "$GOLDEN_SYMBOLS"
        fi
        cargo test --release --offline --locked java_semantics -- --ignored --nocapture
    fi
    if [[ ${MOKE_VT_BENCH:-0} == 1 ]]; then
        cargo test --release --offline --locked frame_costs -- --ignored --nocapture
    fi
)
