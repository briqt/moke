# Third-party notices

**English** · [简体中文](THIRD_PARTY_NOTICES.zh-CN.md)

Moke Terminal includes the components below. Each keeps its own copyright and license. This page names the main ones. The APK carries the license texts of all of them, which you can read under **Settings → About → Open source & licenses**.

| Part | License texts in the APK | Versions |
|---|---|---|
| Android libraries, terminal view and fonts | [`assets/notices/app.txt`](app/src/main/assets/notices/app.txt) | `gradle/libs.versions.toml`; fonts are listed below |
| Terminal engine | `assets/build/NOTICES.txt` | [`scripts/vt/inputs.lock.json`](scripts/vt/inputs.lock.json) |
| Rust core | `assets/notices/rust.txt` | `core/Cargo.lock` and the Rust toolchain |
| Built-in network | `assets/notices/go.txt` | `netbridge/go.mod` and `netbridge/go.sum` |
| File viewer | [`assets/viewer/NOTICES.txt`](app/src/main/assets/viewer/NOTICES.txt) | `webviewer/package-lock.json` |

## Components

### Terminal view

`terminal-view/` comes from [termux/termux-app](https://github.com/termux/termux-app), which is based on [Android Terminal Emulator](https://github.com/jackpal/Android-Terminal-Emulator) by Jack Palevich and others. It is under the Apache License 2.0; see [LICENSE-APACHE-2.0.txt](LICENSE-APACHE-2.0.txt). Moke Terminal changes its input, layout, drawing and scrolling, as described in [terminal-view/README.md](terminal-view/README.md).

### Terminal engine

`libmoke_core.so` statically links [libghostty-vt](https://github.com/ghostty-org/ghostty) 1.1.0 by Mitchell Hashimoto and Ghostty contributors, under the MIT License. It is built from commit `58deb5fb92503433c9da25047f9e7932b0ef1a2c`. The patches in `scripts/vt/` change the width of regional indicators and the handling of oversized links and 8-bit control sequences, and add interfaces that report terminal actions and input state.

| Component | License |
|---|---|
| Zig 0.17.1 runtime, with musl | MIT |
| Highway 1.2.0 | BSD-3-Clause, chosen from Apache-2.0 or BSD-3-Clause |
| [simdutf 9.2.1](https://github.com/simdutf/simdutf/releases/tag/v9.2.1), replacing the bundled version | MIT / Apache-2.0 |
| translate_c 2.0.0 | MIT |
| uucode 0.2.0 | MIT and Unicode-3.0, with code by Björn Höhrmann |
| Symbol table generated from [Unicode 18.0.0](https://www.unicode.org/Public/18.0.0/ucd/extracted/DerivedGeneralCategory.txt) data | Unicode-3.0 |

### Rust core

| Component | License | Use |
|---|---|---|
| [russh](https://github.com/warp-tech/russh), [russh-sftp](https://github.com/AspectUnk/russh-sftp) | Apache-2.0 | SSH and SFTP |
| [AWS-LC](https://github.com/aws/aws-lc-rs) | ISC, Apache-2.0, BSD-3-Clause and MIT, with code from BoringSSL and OpenSSL | Cryptography for SSH |
| [curve25519-dalek](https://github.com/dalek-cryptography/curve25519-dalek), ed25519-dalek, [subtle](https://github.com/dalek-cryptography/subtle) | BSD-3-Clause | Ed25519 and X25519 |
| [RustCrypto](https://github.com/RustCrypto) crates | MIT / Apache-2.0 | Key formats, backup encryption and mosh encryption |
| [prost](https://github.com/tokio-rs/prost) | Apache-2.0 | mosh messages |
| [encoding_rs](https://github.com/hsivonen/encoding_rs) | Apache-2.0 / MIT, and BSD-3-Clause | Telnet character encodings |
| [Tokio](https://github.com/tokio-rs/tokio) | MIT | Asynchronous runtime |
| [UniFFI](https://github.com/mozilla/uniffi-rs) | MPL-2.0 | Kotlin bindings |

The other crates and the Rust standard library can be used under MIT or Apache-2.0. Some of them contain code by others under BSD, ISC or similar terms, which the license texts include.

### Built-in network

| Component | License |
|---|---|
| [Tailscale](https://github.com/tailscale/tailscale) | BSD-3-Clause |
| [wireguard-go](https://github.com/tailscale/wireguard-go) | MIT |
| [gVisor](https://github.com/gvisor/gvisor) | Apache-2.0, with some files under BSD or MIT |
| Go and `golang.org/x/*` | BSD-3-Clause |

The other modules are under BSD, MIT or Apache-2.0.

### Android libraries

| Component | License |
|---|---|
| AndroidX with Jetpack Compose and Material 3, Kotlin and kotlinx, [OkHttp](https://github.com/square/okhttp) and Okio | Apache-2.0 |
| [Material Symbols](https://github.com/google/material-design-icons), application icons | Apache-2.0 |
| [JNA](https://github.com/java-native-access/jna), with [libffi](https://github.com/libffi/libffi) | Apache-2.0, chosen from Apache-2.0 or LGPL-2.1+; libffi is under MIT |
| Protocol Buffers, in AndroidX DataStore | BSD-3-Clause |
| [Public Suffix List](https://publicsuffix.org/), in OkHttp | MPL-2.0 |

### File viewer

| Component | License |
|---|---|
| [CodeMirror](https://codemirror.net/) and [Lezer](https://lezer.codemirror.net/) | MIT |
| [marked](https://github.com/markedjs/marked) | MIT |
| [DOMPurify](https://github.com/cure53/DOMPurify) | Apache-2.0, chosen from Apache-2.0 or MPL-2.0 |

## Fonts

### In the APK

| Font | License |
|---|---|
| [JetBrains Mono](https://github.com/JetBrains/JetBrainsMono) | SIL OFL 1.1; the official v2.304 variable font without the named instances ExtraLight and ExtraBold |
| [Noto Sans Symbols 2](https://github.com/notofonts/symbols) | SIL OFL 1.1; unmodified |
| [Symbols Nerd Font Mono](https://github.com/ryanoasis/nerd-fonts) | MIT; the official v3.4.0 Regular, unmodified. The icon sets in it have their own licenses, listed in `app.txt` |

### Downloaded on request

These fonts are not in the APK. Users can download them in the font settings, and the app stores them privately. [FontCatalog.kt](app/src/main/java/com/briqt/moke/terminal/FontCatalog.kt) lists the exact files and checksums.

| Font | License | Source |
|---|---|---|
| [Maple Mono NF CN](https://github.com/subframe7536/maple-font) | SIL OFL 1.1, icon sets under their own licenses | Official release |
| [Fira Code](https://github.com/tonsky/FiraCode) | SIL OFL 1.1 | Official release |
| [Hack](https://github.com/source-foundry/Hack) | MIT and Bitstream Vera License | Official release |
| [DejaVu Sans Mono](https://github.com/dejavu-fonts/dejavu-fonts) | Bitstream Vera License | Official release |
| [JetBrainsMono Nerd Font](https://github.com/ryanoasis/nerd-fonts) | SIL OFL 1.1, icon sets under their own licenses | Nerd Fonts repository |
| [Ubuntu Mono](https://design.ubuntu.com/font) | Ubuntu Font Licence | google/fonts |
| [IBM Plex Mono](https://github.com/IBM/plex), [Source Code Pro](https://github.com/adobe-fonts/source-code-pro), [Roboto Mono](https://github.com/googlefonts/RobotoMono), [Inconsolata](https://github.com/googlefonts/Inconsolata), [Space Mono](https://github.com/googlefonts/spacemono), [Anonymous Pro](https://www.marksimonson.com/fonts/view/anonymous-pro), [Cascadia Code](https://github.com/microsoft/cascadia-code), [Victor Mono](https://github.com/rubjo/victor-mono) | SIL OFL 1.1 | google/fonts |

Fonts that users import stay on their device. Users are responsible for the licenses of those fonts.

## Build tools

These tools are used to build Moke Terminal and are not part of the APK: the Zig compiler (MIT), aro (MIT and Unicode-3.0), Minisign 2.0.1 (ISC), the Rust crate cc 1.13.0 (MIT / Apache-2.0), and the [Gradle Wrapper](https://github.com/gradle/gradle) in this repository (Apache-2.0). The libghostty-vt dependency archive also contains wuffs, which the build removes and does not link. [CONTRIBUTING](CONTRIBUTING.md) describes how the inputs are fetched, verified and rebuilt.

## Distribution

Anyone who distributes an APK or another binary of Moke Terminal must provide the complete corresponding source under the terms of the GPL, including changes, the required build scripts, and the source of linked dependencies where the GPL covers it, and must keep the copyright and license notices. A link to an upstream repository or to a prebuilt library does not replace this obligation. Linked dependencies remain under their own licenses. The license of Moke Terminal itself is in [LICENSE](LICENSE) and [COPYRIGHT.md](COPYRIGHT.md).

APKs built from the current source do not contain `libmosh-client.so`; the mosh client is part of `core/`. Some earlier APKs do. That file was built from the [mobile-shell/mosh](https://github.com/mobile-shell/mosh) 1.4.0 front end and prebuilt static libraries from [rjyo/mosh-android](https://github.com/rjyo/mosh-android), is under GPLv3, and ran as a separate program through a PTY without being linked with the app. The build script and the inputs of that time are described in `scripts/build-mosh-native.sh` at the corresponding version tag. Removing the file later does not change the license and source obligations for those APKs.
