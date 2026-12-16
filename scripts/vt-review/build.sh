#!/usr/bin/env bash
# Usage: MOKE_VT_ROOT=<versioned release directory> bash scripts/vt-review/build.sh [--release | --host CAPTURE_DIR]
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
variant=debug
captures=
if [[ $# -eq 1 && $1 == --release ]]; then
    variant=release
elif [[ $# -ne 0 ]]; then
    [[ $# -eq 2 && $1 == --host ]] || { echo "Usage: $0 [--release | --host CAPTURE_DIR]" >&2; exit 1; }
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
if [[ -z "$captures" ]]; then
    bash scripts/vt-review/android.sh "$project"
fi
cd "$project"

if [[ $variant == release ]]; then
    mkdir -p app/src/release
    cat > app/src/release/AndroidManifest.xml <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application>
        <profileable android:shell="true" />
    </application>
</manifest>
XML
    # Match the verified NavigationEvent patch available in the offline Debug cache.
    cat >> app/build.gradle.kts <<'KTS'

dependencies {
    constraints {
        releaseImplementation("androidx.navigationevent:navigationevent:1.1.1")
    }
}
KTS
fi

# Inherit release shrinking and the terminal/JNA/UniFFI rules from the app.
cat >> app/build.gradle.kts <<KTS

android {
    buildTypes.getByName("$variant") {
        applicationIdSuffix = ".vtreview"
        signingConfig = signingConfigs.getByName("debug")
    }
}
androidComponents.beforeVariants { variant ->
    if (variant.buildType != "$variant") variant.enable = false
}
KTS

# The Rust source fingerprint covers the private manifest, tool and package
# pins, target options, build scripts, notices and both static archives.
export MOKE_VT_NATIVE="$project/core/crates/moke-vt/native"
mkdir -p "$MOKE_VT_NATIVE"
cp scripts/vt-review/{build.sh,native.py,inputs.lock.json,regional-indicators.patch,stream-guards.patch} "$MOKE_VT_NATIVE/"
python3 "$MOKE_VT_NATIVE/native.py" "$MOKE_VT_NATIVE"
if [[ -n "$captures" ]]; then
    exec bash scripts/vt-review/host.sh "$captures"
fi
cp "$MOKE_VT_NATIVE/NOTICES.txt" app/src/main/assets/vt-notices.txt
bash scripts/build-rust-core.sh
if [[ $variant == release ]]; then
    # Compose stack-trace mapping needs a separate offline tool. Keep R8 and
    # resource shrinking enabled; only omit the supplemental mapping report.
    ./gradlew --offline --no-build-cache :app:assembleRelease \
        -x :app:produceReleaseComposeMapping -x :app:mergeReleaseComposeMapping
else
    ./gradlew --offline --no-build-cache :app:assembleDebug :app:testDebugUnitTest \
        --tests 'com.briqt.moke.terminal.WindowSmokeTest'
fi
apk="app/build/outputs/apk/$variant/app-$variant.apk"
bash scripts/verify-elf-alignment.sh apk "$apk"
unzip -p "$apk" lib/arm64-v8a/libmoke_core.so | cmp - app/libs/rust-core/jniLibs/arm64-v8a/libmoke_core.so
if [[ $variant == release ]]; then
    apkanalyzer manifest print "$apk" | python3 -c '
import sys, xml.etree.ElementTree as ET
manifest = ET.parse(sys.stdin).getroot()
android = "{http://schemas.android.com/apk/res/android}"
app = manifest.find("application")
if (manifest.get("package") != "com.briqt.moke.vtreview"
        or app is None or app.get(android + "debuggable", "false") != "false"
        or not any(p.get(android + "shell") == "true" for p in app.findall("profileable"))):
    sys.exit("Unexpected review APK manifest")
'
fi
sha256sum "$apk"
echo "APK: $project/$apk"
