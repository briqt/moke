#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Test the actual mutation stream and frame producer against the production archive.
set -euo pipefail
cd "$(dirname "$0")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
root="$(cd ../../.. && pwd)"
# Compile the live adapter separately from the frozen pre-interface sources.
for annotation in NonNull Nullable; do
    echo "package androidx.annotation; public @interface $annotation {}" > "$work/$annotation.java"
done
javac -encoding UTF-8 -cp "${ANDROID_HOME:?}/platforms/android-37.2/android.jar" -d "$work" \
    "$work"/{NonNull,Nullable}.java "$root"/terminal-emulator/src/main/java/com/termux/terminal/*.java \
    "$root"/terminal-view/renderer-check/android/util/Log.java LegacyInputs.java
java -cp "$work" com.termux.terminal.LegacyInputs inputs.tsv > "$work/inputs.tsv"
cmp inputs.tsv "$work/inputs.tsv"
echo "LegacyEngine inputs.tsv matched (824 encodeUnbound outputs)"

bash "$root/scripts/build-rust-core.sh"
export MOKE_VT_NATIVE="$(readlink -f "$root/app/libs/rust-core/native")"

(
    cd "$root/core"
    export CARGO_TARGET_DIR="$work/target"
    cargo test -p moke-vt --offline --locked --lib -- --nocapture
    if [[ -n ${MOKE_VT_REPLAY:-} ]]; then
        export GOLDEN_CELL_GLYPH="$work/CellGlyph.java"
        python3 "$root/scripts/vt-review/golden/freeze.py" --cell-glyph > "$GOLDEN_CELL_GLYPH"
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
