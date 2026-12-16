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
mkdir -p "$work/classes" "$work/stubs"
src=terminal-emulator/src/main/java/com/termux/terminal
for t in Nullable NonNull; do
    echo "package androidx.annotation; public @interface $t {}" > "$work/stubs/$t.java"
done
echo 'package com.termux.terminal; class TerminalSession {}' > "$work/stubs/TerminalSession.java"
cat > "$work/stubs/Log.java" <<'JAVA'
package android.util;
public class Log {
    public static int e(String t,String m){return 0;}
    public static int w(String t,String m){return 0;}
    public static int i(String t,String m){return 0;}
    public static int d(String t,String m){return 0;}
    public static int v(String t,String m){return 0;}
}
JAVA
javac -encoding UTF-8 -cp "$ANDROID_HOME/platforms/android-37.2/android.jar" -d "$work/classes" \
    "$work"/stubs/*.java "$src"/{DrawSource,TerminalEngine,KeyHandler,Logger,TerminalBuffer,TerminalBufferSearch,TerminalColorScheme,TerminalColors,TerminalEmulator,TerminalOutput,TerminalRow,TerminalSessionClient,TerminalTextSnapshot,TextStyle,WcWidth}.java \
    scripts/vt-review/Replay.java
(cd core/crates/moke-vt && cargo build --release --example replay --features replay --locked)
java -cp "$work/classes" com.termux.terminal.Replay palette "$out/palette"
cd "$out"
shasum -a 256 -c SHA256SUMS
java_cmd=(java -Xms64m -Xmx256m -cp "$work/classes" com.termux.terminal.Replay)
rust_cmd="$work/target/release/examples/replay"
traces=(traces/*.trace)
"${java_cmd[@]}" dump "${traces[@]}" >java.dump 2>java.export
"$rust_cmd" dump palette "${traces[@]}" >rust.dump 2>rust.export
: > timing.tsv
for round in 1 2 3 4 5; do
    if ((round%2)); then order=(java rust); else order=(rust java); fi
    for engine in "${order[@]}"; do
        if [[ $engine == java ]]; then
            timing=$("${java_cmd[@]}" bench "${traces[@]}")
        else
            timing=$("$rust_cmd" bench palette "${traces[@]}")
        fi
        echo "$round $engine $timing" | tee -a timing.tsv
    done
done
python3 "$compare" "$out" | tee summary.txt
