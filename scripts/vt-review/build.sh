#!/usr/bin/env bash
# Usage: MOKE_VT_ROOT=<versioned release directory> bash scripts/vt-review/build.sh [--host CAPTURE_DIR]
set -euo pipefail
cd "$(dirname "$0")/../.."
: "${MOKE_VT_ROOT:?set the directory containing the pinned release files}"
MOKE_VT_ROOT="$(cd "$MOKE_VT_ROOT" && pwd)"
export MOKE_VT_ROOT
unset MOKE_KEYSTORE MOKE_KEYSTORE_PASSWORD MOKE_KEY_ALIAS MOKE_KEY_PASSWORD
unset MOKE_CRASH_REPORT_URL MOKE_CRASH_REPORT_TOKEN
export CARGO_NET_OFFLINE=true RUSTUP_AUTO_INSTALL=0

# Give the existing builder, Gradle source sets and all preBuild checks
# one private project root. Never switch the normal artifact symlink.
if [[ $# -ne 0 ]]; then
    [[ $# -eq 2 && $1 == --host ]] || { echo "Usage: $0 [--host CAPTURE_DIR]" >&2; exit 1; }
    captures="$(cd "$2" && pwd -P)"
    case "$captures/" in "$PWD"/*) echo "Use an external capture directory" >&2; exit 1;; esac
fi
mkdir -p build/vt-review
project="$(mktemp -d "$PWD/build/vt-review/project.XXXXXXXX")"
echo "Project: $project"
python3 - "$project" <<'PYTHON'
from pathlib import Path
import os
import shutil
import subprocess
import sys

project = Path(sys.argv[1])
files = subprocess.check_output(["git", "ls-files", "-z", "--", "app", "core", "gradle",
                                 "gradlew", "scripts", "netbridge", "terminal-emulator",
                                 "terminal-view", "webviewer", "build.gradle.kts",
                                 "settings.gradle.kts", "gradle.properties"])
for name in files.split(b"\0"):
    if name:
        path = Path(os.fsdecode(name))
        dest = project / path
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, dest)

# Only the private manifest enables this feature. Cargo metadata, both
# builds and the binding generator must agree on the dependency graph.
manifest = project / "core/crates/moke-ffi/Cargo.toml"
text = manifest.read_text()
if text.count("[features]\n") != 1:
    raise SystemExit("missing feature table")
manifest.write_text(text.replace("[features]\n", '[features]\ndefault = ["vt-review"]\n'))
PYTHON
mkdir -p "$project/app/libs" "$project/app/src/main/jniLibs/arm64-v8a"
aar="$(readlink -f app/libs/netbridge.aar)"
cp "$aar" "$aar.fingerprint" "$project/app/libs/"
cp app/src/main/jniLibs/arm64-v8a/libmosh-client.so "$project/app/src/main/jniLibs/arm64-v8a/"
if [[ $# -eq 0 ]]; then
    bash scripts/vt-review/android.sh "$project"
fi
cd "$project"

cat >> app/build.gradle.kts <<'KTS'

android {
    buildTypes.getByName("debug") {
        applicationIdSuffix = ".vtreview"
        signingConfig = signingConfigs.getByName("debug")
    }
}
androidComponents.beforeVariants { variant ->
    if (variant.buildType != "debug") variant.enable = false
}
KTS

# The Rust source fingerprint covers the private manifest, tool and package
# pins, target options, build scripts, notices and both static archives.
export MOKE_VT_NATIVE="$project/core/crates/moke-vt/native"
mkdir -p "$MOKE_VT_NATIVE"
cp scripts/vt-review/{build.sh,native.py,inputs.lock.json,regional-indicators.patch,stream-guards.patch} "$MOKE_VT_NATIVE/"
python3 "$MOKE_VT_NATIVE/native.py" "$MOKE_VT_NATIVE"
if [[ $# -ne 0 ]]; then
    exec bash scripts/vt-review/host.sh "$captures"
fi
cp "$MOKE_VT_NATIVE/NOTICES.txt" app/src/main/assets/vt-notices.txt
bash scripts/build-rust-core.sh
./gradlew --offline --no-build-cache :app:assembleDebug :app:testDebugUnitTest \
    --tests 'com.briqt.moke.terminal.WindowSmokeTest'
apk=app/build/outputs/apk/debug/app-debug.apk
bash scripts/verify-elf-alignment.sh apk "$apk"
echo "APK: $project/$apk"
