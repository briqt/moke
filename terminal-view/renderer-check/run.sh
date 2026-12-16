#!/usr/bin/env bash
# Compile both renderers in isolation against one deterministic host Canvas.
set -euo pipefail
cd "$(dirname "$0")"
root="$(cd ../.. && pwd)"
out="${RENDER_WORK:-$root/build/render-check}"
: "${ANDROID_HOME:?}" "${TRACES:?Set TRACES to an external directory containing synthetic .trace files}"
umask 077
mkdir -p "$out"
sdk="$ANDROID_HOME/platforms/android-37.2/android.jar"
compgen -G "$TRACES/*.trace" >/dev/null || { echo "No synthetic traces found" >&2; exit 1; }
for t in Nullable NonNull; do
    echo "package androidx.annotation; public @interface $t {}" > "$out/$t.java"
done
compile() {
    local src="$1" dest="$2" adapter="$3"
    local e="$src/terminal-emulator/src/main/java/com/termux/terminal"
    local v="$src/terminal-view/src/main/java/com/termux/view"
    javac -encoding UTF-8 -cp "$sdk" -d "$dest" "$out"/{NonNull,Nullable}.java \
        "$e"/*.java "$v"/{TerminalRenderer,TerminalGraphics,CellGlyph,GlyphLayout,TerminalSearchHighlight}.java \
        android/{graphics,util}/*.java "$adapter"/Adapter.java Frames.java
}
case "$1" in
    freeze)
        test ! -e "$out/before.calls"
        compile "${SOURCE_ROOT:-$root}" "$out/before" "${BASE_ADAPTER:-baseline}"
        java -cp "$out/before" Frames "$TRACES" "$out/before.calls"
        sha256sum "$out/before.calls"
        ;;
    compare)
        compile "$root" "$out/after" "${ADAPTER:-current}"
        java -cp "$out/after" Frames "$TRACES" "$out/after.calls"
        cmp "$out/before.calls" "$out/after.calls"
        sha256sum "$out/before.calls" "$out/after.calls"
        java -Xms512m -Xmx512m Pairs.java "$TRACES" "$out/before" "$out/after"
        ;;
    *) exit 2 ;;
esac
