# Contributing to Moke Terminal

**English** · [简体中文](CONTRIBUTING.zh-CN.md)

## Issues and pull requests

Bug reports, suggestions and pull requests are welcome.

- **Bug reports**: Include steps to reproduce, expected and actual behavior, Android version, and relevant server or proxy capabilities.
- **Pull requests**: Keep each PR focused on one issue. Describe the motivation, implementation and validation. Add or update tests for behavior changes, and run the relevant checks below.
- **Labels**: Issues are classified as `bug`, `enhancement` or `question`. When a change ships in a pre-release, its issue is labeled `released-in-rc` and stays open until the stable release or until the reporter confirms the fix. Requests that will not be pursued are closed as *not planned*.

Do not include passwords, private keys, tokens or other sensitive information in code, logs or screenshots.

## Repository layout

| Path | Contents |
|---|---|
| `app/` | Android app: Jetpack Compose interface, session hosting, and system services such as files, notifications and the Keystore (Kotlin) |
| `terminal-view/` | Terminal view: drawing, gestures and text input; adapted from Termux (Java) |
| `core/` | Rust workspace, built into `libmoke_core.so` |
| `netbridge/` | Built-in network: Tailscale nodes, proxies and the UDP relay for mosh (Go) |
| `webviewer/` | File preview and text editor page (JavaScript); the built bundle is checked in under `app/src/main/assets/viewer/` |
| `scripts/` | Build, verification and audit scripts |

Crates in `core/crates/`:

| Crate | Contents |
|---|---|
| `moke-vt` | Terminal state, input encoding, scrollback and search, on libghostty-vt |
| `moke-glyph`, `moke-text` | Shapes of box-drawing and similar characters; link and path recognition |
| `moke-ssh`, `moke-mosh`, `moke-telnet` | Protocols; SFTP is in `moke-ssh` |
| `moke-sync` | Backup encryption, restore planning and version comparison |
| `moke-domain` | Rules for hosts, routes, tmux, file transfers, networks and stored records |
| `moke-kernel` | Runtime for sessions, port forwarding, file transfers, storage and networks |
| `moke-ffi`, `moke-bindgen` | Kotlin bindings and their generator (UniFFI) |

`scripts/verify-core-layering.py` checks the dependency direction between these crates.

## Build requirements

Run the commands below from the repository root with Bash 4 or newer, GNU coreutils, Python 3.9+, Git, curl, tar with xz support and unzip. macOS ships Bash 3.2, so install a newer one and put it before `/bin` in `PATH`.

- **JDK 25**, matching CI; use the checked-in Gradle wrapper. Gradle, Android Gradle Plugin and Kotlin versions are locked in `gradle/wrapper/gradle-wrapper.properties` and `gradle/libs.versions.toml`.
- **Android SDK platform 37.2**, with the Build-Tools required by the locked Android Gradle Plugin, and **NDK r30 (`30.0.16248370`)**. The app requires Android 11 or newer and packages only `arm64-v8a`.
- **Rust**: install the exact version specified in `core/rust-toolchain.toml` with the `aarch64-linux-android` target. Rust dependencies are locked in `core/Cargo.toml` and `core/Cargo.lock`.
- **Go**: install the exact version selected from `netbridge/go.mod` (`toolchain`, or `go` when omitted). The network builder rejects a different local version rather than downloading a toolchain. Go dependencies and gomobile/gobind are locked in `netbridge/go.mod` and `netbridge/go.sum`.
- **Node.js and npm**: needed only when changing `webviewer/`.

Set the SDK and NDK paths, and create `local.properties` if it does not exist:

```bash
export ANDROID_HOME=/path/to/Android/sdk
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/30.0.16248370"
# local.properties: sdk.dir=/path/to/Android/sdk
```

Both native build scripts accept `ANDROID_NDK_HOME` or `ANDROID_NDK`; `ANDROID_NDK_HOME` takes precedence.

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

Every app build requires the Rust core engine and the Go network bridge. Fetch the [terminal engine inputs](#terminal-engine-inputs) first, then run:

```bash
bash scripts/build-rust-core.sh
bash scripts/verify-rust-core.sh check
(cd netbridge && go mod download)
bash scripts/build-netbridge.sh
bash scripts/verify-netbridge.sh check
./gradlew assembleDebug
```

The builders create `app/libs/rust-core` and `app/libs/netbridge.aar` together with their content fingerprints. Each reuses a verified current artifact; otherwise it rebuilds with the locked inputs. Gradle checks production sources, dependency locks, build settings and artifact digests before building. Missing, stale or damaged artifacts must be rebuilt with the corresponding builder; Gradle does not rebuild them automatically. Do not copy build outputs without their generated fingerprints or edit fingerprints manually.

After changing `webviewer/`, rebuild the checked-in bundle and commit it together with the source. Gradle rejects a bundle that does not match the source.

```bash
bash scripts/build-webviewer.sh
```

The debug APK is written to `app/build/outputs/apk/debug/`. The primary font and symbol fallbacks are checked in. CJK uses system fonts by default; other fonts can be downloaded or imported through font management.

## Release build

```bash
./gradlew assembleRelease
bash scripts/verify-bundled-fonts.sh apk app/build/outputs/apk/release/app-release.apk
bash scripts/verify-core-distribution.sh apk app/build/outputs/apk/release/app-release.apk
bash scripts/verify-elf-alignment.sh apk app/build/outputs/apk/release/app-release.apk
```

The font verifier checks packaged font contents and rejects missing, extra or mismatched resources. The other two check the core library and license texts, and the 16 KB alignment of all native libraries. The release APK is written to `app/build/outputs/apk/release/`. Configure `MOKE_KEYSTORE`, `MOKE_KEYSTORE_PASSWORD`, `MOKE_KEY_ALIAS` and `MOKE_KEY_PASSWORD` for release signing. Without signing configuration, a local release build uses the debug key and is not a replacement for the published stable-signature APK.

Redistribution must meet the license and corresponding-source obligations in [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.md#distribution), including those of the native components and linked dependencies.

## Tests and checks

```bash
./gradlew testDebugUnitTest lintDebug
(cd core && cargo test --workspace --locked)
(cd core && cargo clippy --workspace --all-targets --locked -- -D warnings)
python3 -I scripts/verify-core-layering.py
(cd netbridge && go test -race -count=1 ./...)
bash scripts/test-verify-rust-core.sh
bash scripts/test-verify-netbridge.sh
```

The unqualified Gradle tasks cover all modules. Rust tests link the host library built by `scripts/build-rust-core.sh`, so run that first. Clippy needs `rustup component add clippy`, run in `core/`. Go race tests require a host C compiler.

CI builds the Rust core and Go network bridge in parallel with Rust tests, Clippy and the crate layering check. The bridge job runs Go race tests. Once both builds finish, CI assembles the debug APK and runs JVM tests and Android Lint, then checks the APK's fonts, 16 KB alignment, packaged core and notices.

Pull requests can read build caches. Only pushes to `main` populate them. Pushes to `main` and release builds also compare the Android core library, Kotlin bindings and notices against an independent rebuild.

The Android Instrumented Tests workflow runs weekly on an emulator and can be started manually.

The Security Audit workflow checks Rust, Go and web viewer dependencies weekly and whenever a push to `main` changes the monitored dependency files or the workflow itself.

Run `python3 scripts/audit-vt.py` online to check upstream advisories for the native lock, including Zig packages and vendored C/C++. The security workflow runs the same check. Review new or changed advisories against the locked revisions and targets before updating `scripts/vt-advisories.json`. The feeds can be incomplete.

The release workflow runs the Rust tests again, signs the APK, verifies the packaged native libraries and fonts, and publishes a build provenance attestation.

## Code conventions

- Protocols, connection rules, transfers and stored data belong in `core/`. `app/` holds the interface and Android system services, and implements the `TerminalSession`, `TerminalEngine` and `DrawSource` interfaces of `terminal-view/`.
- Minimize changes to the vendored Apache-2.0 module `terminal-view/` and document necessary modifications in its README.
- Builds reject GPL, AGPL and LGPL dependencies in `core/` and `netbridge/`, unless a permissive license can be chosen for a Rust crate. When a change affects a component listed in [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.md), update both language versions.
- The build scripts collect the license texts that ship in the APK from the locked sources of Rust, Go and web viewer dependencies. For Android libraries, fonts and `terminal-view/`, edit `app/src/main/assets/notices/app.txt`, check the text against the upstream licenses, and update `scripts/app-notices.sha256`. The build fails when it finds no license for a component itself, when a component names no copyright holder and `scripts/notices.py` does not say so, when a file or copyright line listed there is gone, or when an Android library group is not listed. These checks do not find every missing file or upstream attribution, nor other terms in a new component of a listed group, so review the sources of new and updated dependencies by hand.
- Write the commit title as a short English sentence in the imperative that says what changes, and give the reason in the body. Releases and documentation may use the `chore:` and `docs:` prefixes.
- Follow the official Kotlin code style (`kotlin.code.style=official`).
- Put all interface text in `res/values` and every other `res/values-*`, all in the same change. A machine translation will do for languages you do not know. Say in short, plain sentences what happened and what to do next. Leave out internal mechanics and implementation limits.

## Translations

The texts of the interface are in `app/src/main/res/values/` in English and in one `values-*` directory per language, with the same files and names. To correct a translation, change the text there; to add a language, also add it to `Language` in `LocaleManager.kt`, to `languages.xml` and to `ResourceConsistencyTest`, which checks that nothing is missing and that parameters and plural forms fit.

- Placeholders such as `%1$s` stay as they are, in whatever order the sentence needs.
- Names of protocols and products are not translated.
- One word for one thing: `host`, `session` and the like have a single translation each.

## Release convention

- Stable tags use `vX.Y.Z`; pre-releases use a SemVer suffix such as `vX.Y.Z-rc.1`. `versionName` is the tag without the leading `v`.
- Increase `versionCode` for every distributed APK, including a stable release following a pre-release of the same `X.Y.Z`.
- Tags with a SemVer suffix are published as GitHub Pre-releases and never become Latest. In-app update checks use the latest stable release by default; users can opt into pre-releases in Settings.
- Before tagging, update `CHANGELOG.md` and run the tests, debug build and lint checks above. The release workflow validates the tag against `versionName` and publishes the signed APK with that version's changelog section.

## License

Contributions are licensed under **GPL-3.0-or-later**; see [LICENSE](LICENSE). Changes to `terminal-view/` are contributed under **Apache-2.0**, the license of that module; see [LICENSE-APACHE-2.0.txt](LICENSE-APACHE-2.0.txt). Third-party components retain their own licenses.

Substantial code contributions also need the [Contributor License Agreement](CLA.md) before they are merged. You keep your copyright and grant the maintainer a permanent license to use and sublicense your contribution. This means that Moke Terminal, including your contribution, may also be released under license terms other than GPL-3.0-or-later. Typo fixes and small documentation changes do not need it, and it does not apply to contributions made before you accept it.

To accept, post this comment on your pull request. Once is enough for each version of the agreement.

```
I have read and agree to the Moke Terminal Individual Contributor License Agreement, version 1.0.
```
