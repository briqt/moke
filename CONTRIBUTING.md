# Contributing to Moke

**English** · [简体中文](CONTRIBUTING.zh-CN.md)

## Issues and pull requests

Bug reports, suggestions and pull requests are welcome.

- **Bug reports**: Include steps to reproduce, expected and actual behavior, Android version, and relevant server or proxy capabilities.
- **Pull requests**: Keep each PR focused on one issue. Describe the motivation, implementation and validation. Add or update tests for behavior changes, and run the relevant checks below.
- **Labels**: Issues are classified as `bug`, `enhancement` or `question`. When a change ships in a pre-release, its issue is labeled `released-in-rc` and stays open until the stable release or until the reporter confirms the fix. Requests that will not be pursued are closed as *not planned*.

Do not include passwords, private keys, tokens or other sensitive information in code, logs or screenshots.

## Build requirements

Run the commands below from the repository root in a Bash environment with GNU coreutils, Python 3.9+, Git, curl, tar with xz support and unzip.

- **JDK 25**, matching CI; use the checked-in Gradle wrapper. Gradle, Android Gradle Plugin and Kotlin versions are locked in `gradle/wrapper/gradle-wrapper.properties` and `gradle/libs.versions.toml`.
- **Android SDK platform 37.2**, with the Build-Tools required by the locked Android Gradle Plugin, and **NDK r30 (`30.0.16248370`)**. The app requires Android 11 or newer and packages only `arm64-v8a`.
- **Rust**: install the exact version specified in `core/rust-toolchain.toml` with the `aarch64-linux-android` target. Rust dependencies are locked in `core/Cargo.toml` and `core/Cargo.lock`.
- **Go**: install the exact version selected from `netbridge/go.mod` (`toolchain`, or `go` when omitted). The network builder rejects a different local version rather than downloading a toolchain. Go dependencies and gomobile/gobind are locked in `netbridge/go.mod` and `netbridge/go.sum`.

Set the SDK and NDK paths, and create `local.properties` if it does not exist:

```bash
export ANDROID_HOME=/path/to/Android/sdk
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/30.0.16248370"
# local.properties: sdk.dir=/path/to/Android/sdk
```

All three native build scripts accept `ANDROID_NDK_HOME` or `ANDROID_NDK`; `ANDROID_NDK_HOME` takes precedence.

## Terminal engine inputs

Use Apple silicon macOS with Xcode command line tools or x86_64 GNU/Linux with a C compiler. The Android target is arm64 on API 30. The default Rust feature `vt` links libghostty-vt statically into the core. Host tests also need its headers and host archive.

```bash
python3 scripts/vt/native.py fetch
(cd core && cargo fetch --locked)
```

The fetch step downloads missing files to `build/vt-inputs`. Set `MOKE_VT_ROOT` to an absolute path to share that cache across checkouts. [The input lock](scripts/vt/inputs.lock.json) pins Minisign 2.0.1, Zig 0.17.1, libghostty-vt 1.1.0, the dependency bundle, notice sources and patches. Both fetch and build check SHA-256 before running the pinned verifier and verify the Zig and libghostty-vt archives and the upstream checksum list with Minisign. The builder extracts fresh copies, checks Zig package hashes and license metadata, applies the patches and checks the resulting files and notices. For a failed check, remove the affected cached file and its signature and repeat fetch. Review upstream provenance before updating any pin.

The build replaces the bundled simdutf sources with the [official 9.2.1 release](https://github.com/simdutf/simdutf/releases/tag/v9.2.1) for GHSA-pw55-7mm7-cvhh and GHSA-2hcf-vh97-g9vq. The tag and commit are unsigned. The lock pins the SHA-256 digests published by GitHub for `singleheader.zip`, `simdutf.cpp` and `simdutf.h`. Remove the override once libghostty-vt includes both fixes.

For an offline rebuild, keep the downloads and Cargo cache, then run the following. The second command uses a fresh project and compiler output directory and compares the Android library, Kotlin binding and notices byte for byte.

```bash
CARGO_NET_OFFLINE=true bash scripts/build-rust-core.sh
bash scripts/verify-core-distribution.sh rebuild
```

Zig uses a local package directory with `--system`. macOS blocks network access with `sandbox-exec`. Linux uses a separate network namespace when unprivileged user namespaces are available. Otherwise the script warns and only package resolution is offline. Use a container with networking disabled for enforced isolation in that case.

## Core engine, network bridge and debug build

Every app build requires the Rust core engine and the Go network bridge:

```bash
bash scripts/build-rust-core.sh
bash scripts/verify-rust-core.sh check
(cd netbridge && go mod download)
bash scripts/build-netbridge.sh
bash scripts/verify-netbridge.sh check
./gradlew assembleDebug
```

The builders create `app/libs/rust-core` and `app/libs/netbridge.aar` together with their content fingerprints. Each reuses a verified current artifact; otherwise it rebuilds with the locked inputs. Gradle checks production sources, dependency locks, build settings and artifact digests before building. Missing, stale or damaged artifacts must be rebuilt with the corresponding builder; Gradle does not rebuild them automatically. Do not copy build outputs without their generated fingerprints or edit fingerprints manually.

The debug APK is written to `app/build/outputs/apk/debug/`. Debug builds can omit the mosh native artifacts; mosh is then unavailable. The primary font and symbol fallbacks are checked in. CJK uses system fonts by default; other fonts can be downloaded or imported through font management.

## mosh native and release build

```bash
bash scripts/build-mosh-native.sh arm64-v8a
./gradlew assembleRelease
bash scripts/verify-bundled-fonts.sh apk app/build/outputs/apk/release/app-release.apk
bash scripts/verify-core-distribution.sh apk app/build/outputs/apk/release/app-release.apk
```

The mosh script builds `libmosh-client.so` (16 KB page-aligned) from mosh 1.4.0 sources plus the pinned rjyo/mosh-android prebuilt libraries and places it in `app/src/main/jniLibs/arm64-v8a/`. Rebuild it after changing the mosh native build inputs; the binary is not tracked in Git.

The font verifier checks packaged font contents and rejects missing, extra or mismatched resources. The release APK is written to `app/build/outputs/apk/release/`. Configure `MOKE_KEYSTORE`, `MOKE_KEYSTORE_PASSWORD`, `MOKE_KEY_ALIAS` and `MOKE_KEY_PASSWORD` for release signing. Without signing configuration, a local release build uses the debug key and is not a replacement for the published stable-signature APK.

Redistribution must meet the license and corresponding-source obligations in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md), including those of the native components and linked dependencies.

## Tests and checks

```bash
./gradlew testDebugUnitTest lintDebug
(cd core && cargo test --workspace --locked)
(cd core && cargo clippy --workspace --all-targets --locked -- -D warnings)
(cd netbridge && go test -race -count=1 ./...)
bash scripts/test-verify-rust-core.sh
bash scripts/test-verify-netbridge.sh
```

The unqualified Gradle tasks cover all modules. Go race tests require a host C compiler. Optional real-mosh relay interoperability tests also require `mosh-server`, `mosh-client` and `script` on `PATH`:

```bash
(cd netbridge && go test -race -count=1 -tags moshlab ./internal/relay)
```

CI builds the Rust core and Go network bridge in parallel with Rust tests and Clippy. The bridge job runs Go race tests. Once both builds finish, CI assembles the debug APK, checks fonts, 16 KB alignment, the packaged core and notices, then runs JVM tests and Android Lint.

Pull requests can read build caches. Only pushes to `main` populate them. Pushes to `main` and release builds also compare the Android core library, Kotlin bindings and notices against an independent rebuild.

The Security Audit workflow checks Rust, Go and web viewer dependencies weekly and whenever a push to `main` changes the monitored dependency files or the workflow itself.

Run `python3 scripts/audit-vt.py` online to check upstream advisories for the native lock, including Zig packages and vendored C/C++. The security workflow runs the same check. Review new or changed advisories against the locked revisions and targets before updating `scripts/vt-advisories.json`. The feeds can be incomplete.

The release workflow also builds mosh native artifacts, signs the APK and verifies packaged native libraries and fonts.

## Code conventions

- Keep app-specific behavior in `app/`, behind the `TerminalSession` and `TerminalEngine` interfaces of `terminal-view/`; minimize changes to the vendored Apache-2.0 terminal modules and document necessary modifications in their READMEs.
- Use [Conventional Commits](https://www.conventionalcommits.org/) and the official Kotlin code style (`kotlin.code.style=official`).

## Release convention

- Stable tags use `vX.Y.Z`; pre-releases use a SemVer suffix such as `vX.Y.Z-rc.1`. `versionName` is the tag without the leading `v`.
- Increase `versionCode` for every distributed APK, including a stable release following a pre-release of the same `X.Y.Z`.
- Tags with a SemVer suffix are published as GitHub Pre-releases and never become Latest. In-app update checks use the latest stable release by default; users can opt into pre-releases in Settings.
- Before tagging, update `CHANGELOG.md` and run the tests, debug build and lint checks above. The release workflow validates the tag against `versionName` and publishes the signed APK with that version's changelog section.

## License

Contributions are licensed under **GPL-3.0-or-later**; see [LICENSE](LICENSE). Third-party components retain their own licenses.
