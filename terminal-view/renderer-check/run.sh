#!/usr/bin/env bash
# Compare renderer calls recorded with deterministic host metrics.
set -euo pipefail
cd "$(dirname "$0")"
root="$(cd ../.. && pwd)"
out="${RENDER_WORK:-$root/build/render-check}"
: "${ANDROID_HOME:?}" "${TRACES:?Set TRACES to an external directory containing synthetic .trace files}"
umask 077
mkdir -p "$out"
sdk="$ANDROID_HOME/platforms/android-37.2/android.jar"
jvm=("-Dextended=${EXTENDED:-false}")
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
version() { sed -n "s/^$1 = \"\\([^\"]*\\)\"/\\1/p" "$root/gradle/libs.versions.toml"; }
jar() {
    local files=("$cache/$1/$2/$3"/*/"$2-$3.jar")
    test -f "${files[0]}" || { echo "Missing cached $2" >&2; exit 1; }
    printf '%s' "${files[0]}"
}
classes="$root/app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"
extra=":$classes:$(jar org.jetbrains.kotlin kotlin-stdlib "$(version kotlin)"):$(jar net.java.dev.jna jna "$(version jna)"):$sdk"
jvm+=(--enable-native-access=ALL-UNNAMED "-Djna.library.path=$root/app/libs/rust-core/host")
compgen -G "$TRACES/*.trace" >/dev/null || { echo "No synthetic traces found" >&2; exit 1; }
for t in Nullable NonNull; do
    echo "package androidx.annotation; public @interface $t {}" > "$out/$t.java"
done
case "${1:-}" in
    freeze) file="$out/before.calls"; test ! -e "$file" ;;
    compare) file="$out/after.calls"; test -s "$out/before.calls" ;;
    *) echo "Usage: $0 freeze|compare" >&2; exit 2 ;;
esac
# The engine draws each terminal in a frame example; the host only renders.
(cd "$root/core/crates/moke-vt" && CARGO_NET_OFFLINE=true CARGO_TARGET_DIR="$out/target" \
    cargo build --release --example frames --locked)
jvm+=("-Dframes=$out/target/release/examples/frames")
e="$root/terminal-emulator/src/main/java/com/termux/terminal"
v="$root/terminal-view/src/main/java/com/termux/view"
dest="$(mktemp -d "$out/classes.XXXXXXXX")"
trap 'rm -rf "$dest"' EXIT
javac -encoding UTF-8 -cp "$sdk$extra" -d "$dest" "$out"/{NonNull,Nullable}.java \
    "$e"/*.java "$v"/{TerminalRenderer,GlyphLayout}.java \
    android/{graphics,util}/*.java vt/Adapter.java Frames.java
java "${jvm[@]}" -cp "$dest$extra" Frames "$TRACES" "$file"
sha256sum "$file"
if [[ $1 == compare ]]; then cmp "$out/before.calls" "$file"; fi
