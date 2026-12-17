#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Test the actual mutation stream and frame producer against the production archive.
set -euo pipefail
cd "$(dirname "$0")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
root="$(cd ../../.. && pwd)"
bash "$root/scripts/build-rust-core.sh"
export MOKE_VT_NATIVE="$(readlink -f "$root/app/libs/rust-core/native")"

(
    cd "$root/core"
    export CARGO_TARGET_DIR="$work/target"
    cargo test -p moke-vt --offline --locked --lib -- --nocapture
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
        cargo test -p moke-vt --release --offline --locked java_semantics -- --ignored --nocapture
    fi
    if [[ ${MOKE_VT_BENCH:-0} == 1 ]]; then
        cargo test -p moke-vt --release --offline --locked frame_costs -- --ignored --nocapture
    fi
)
