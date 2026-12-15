#!/usr/bin/env bash
# Apply the Android probe only to a private project snapshot.
set -euo pipefail
cd "$(dirname "$0")/../.."
project="$(cd "$1" && pwd -P)"
case "$project" in
    "$PWD"/build/vt-review/project.*) ;;
    *) echo "Expected an isolated project snapshot" >&2; exit 1;;
esac
test "$(dirname "$project")" = "$PWD/build/vt-review"
git apply --no-index --whitespace=error --directory="${project#"$PWD"/}" scripts/vt-review/android.patch
grep -q 'setWindowFactory' "$project/terminal-emulator/src/main/java/com/termux/terminal/TerminalSession.java"
cp -R scripts/vt-review/android/. "$project/"
