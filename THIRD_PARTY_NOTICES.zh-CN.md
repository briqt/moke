# 第三方组件与许可

[English](THIRD_PARTY_NOTICES.md) · **简体中文**

Moke Terminal 包含以下组件，各自保留版权与许可。本页只列主要组件。全部组件的许可文本随 APK 提供，可在「设置 → 关于 → 开源与许可」中查看。

| 部分 | APK 中的许可文本 | 版本 |
|---|---|---|
| Android 库、终端视图与字体 | [`assets/notices/app.txt`](app/src/main/assets/notices/app.txt) | `gradle/libs.versions.toml`，字体见下文 |
| 终端引擎 | `assets/build/NOTICES.txt` | [`scripts/vt/inputs.lock.json`](scripts/vt/inputs.lock.json) |
| Rust 核心 | `assets/notices/rust.txt` | `core/Cargo.lock` 与 Rust 工具链 |
| 内置网络 | `assets/notices/go.txt` | `netbridge/go.mod` 与 `netbridge/go.sum` |
| 文件查看器 | [`assets/viewer/NOTICES.txt`](app/src/main/assets/viewer/NOTICES.txt) | `webviewer/package-lock.json` |

## 组件

### 终端视图

`terminal-view/` 来自 [termux/termux-app](https://github.com/termux/termux-app)，源自 Jack Palevich 等人的 [Android Terminal Emulator](https://github.com/jackpal/Android-Terminal-Emulator)，采用 Apache License 2.0，见 [LICENSE-APACHE-2.0.txt](LICENSE-APACHE-2.0.txt)。Moke Terminal 修改了输入、排版、绘制与滚动处理，说明见 [terminal-view/README.md](terminal-view/README.md)。

### 终端引擎

`libmoke_core.so` 静态链接 [libghostty-vt](https://github.com/ghostty-org/ghostty) 1.1.0，作者为 Mitchell Hashimoto 与 Ghostty 贡献者，采用 MIT 许可，由提交 `58deb5fb92503433c9da25047f9e7932b0ef1a2c` 构建。`scripts/vt/` 中的补丁修改了区域指示符宽度、超限链接与八位控制序列的处理，并增加了报告终端动作与输入状态的接口。

| 组件 | 许可 |
|---|---|
| Zig 0.17.1 运行时，含 musl | MIT |
| Highway 1.2.0 | BSD-3-Clause（Apache-2.0 / BSD-3-Clause 双许可中选用） |
| [simdutf 9.2.1](https://github.com/simdutf/simdutf/releases/tag/v9.2.1)，替换上游内嵌版本 | MIT / Apache-2.0 |
| translate_c 2.0.0 | MIT |
| uucode 0.2.0 | MIT 与 Unicode-3.0，含 Björn Höhrmann 的代码 |
| 由 [Unicode 18.0.0](https://www.unicode.org/Public/18.0.0/ucd/extracted/DerivedGeneralCategory.txt) 数据生成的符号表 | Unicode-3.0 |

### Rust 核心

| 组件 | 许可 | 用途 |
|---|---|---|
| [russh](https://github.com/warp-tech/russh)、[russh-sftp](https://github.com/AspectUnk/russh-sftp) | Apache-2.0 | SSH 与 SFTP |
| [AWS-LC](https://github.com/aws/aws-lc-rs) | ISC、Apache-2.0、BSD-3-Clause 与 MIT，含源自 BoringSSL 与 OpenSSL 的代码 | SSH 加密算法 |
| [curve25519-dalek](https://github.com/dalek-cryptography/curve25519-dalek)、ed25519-dalek、[subtle](https://github.com/dalek-cryptography/subtle) | BSD-3-Clause | Ed25519 与 X25519 |
| [RustCrypto](https://github.com/RustCrypto) 各 crate | MIT / Apache-2.0 | 密钥格式、备份加密与 mosh 加密 |
| [prost](https://github.com/tokio-rs/prost) | Apache-2.0 | mosh 消息 |
| [encoding_rs](https://github.com/hsivonen/encoding_rs) | Apache-2.0 / MIT 与 BSD-3-Clause | Telnet 字符编码 |
| [Tokio](https://github.com/tokio-rs/tokio) | MIT | 异步运行时 |
| [UniFFI](https://github.com/mozilla/uniffi-rs) | MPL-2.0 | Kotlin 绑定 |

其余 crate 与 Rust 标准库均可按 MIT 或 Apache-2.0 使用。其中部分包含他人按 BSD、ISC 等条款提供的代码，许可文本已一并收录。

### 内置网络

| 组件 | 许可 |
|---|---|
| [Tailscale](https://github.com/tailscale/tailscale) | BSD-3-Clause |
| [wireguard-go](https://github.com/tailscale/wireguard-go) | MIT |
| [gVisor](https://github.com/gvisor/gvisor) | Apache-2.0，部分文件为 BSD 或 MIT |
| Go 与 `golang.org/x/*` | BSD-3-Clause |

其余模块采用 BSD、MIT 或 Apache-2.0。

### Android 库

| 组件 | 许可 |
|---|---|
| AndroidX（含 Jetpack Compose 与 Material 3）、Kotlin 与 kotlinx、[OkHttp](https://github.com/square/okhttp) 与 Okio | Apache-2.0 |
| [Material Symbols](https://github.com/google/material-design-icons)，应用图标 | Apache-2.0 |
| [JNA](https://github.com/java-native-access/jna)，含 [libffi](https://github.com/libffi/libffi) | Apache-2.0（Apache-2.0 / LGPL-2.1+ 双许可中选用），libffi 为 MIT |
| Protocol Buffers，随 AndroidX DataStore 打包 | BSD-3-Clause |
| [Public Suffix List](https://publicsuffix.org/)，随 OkHttp 打包 | MPL-2.0 |

### 文件查看器

| 组件 | 许可 |
|---|---|
| [CodeMirror](https://codemirror.net/) 与 [Lezer](https://lezer.codemirror.net/) | MIT |
| [marked](https://github.com/markedjs/marked) | MIT |
| [DOMPurify](https://github.com/cure53/DOMPurify) | Apache-2.0（Apache-2.0 / MPL-2.0 双许可中选用） |

## 字体

### 随 APK 分发

| 字体 | 许可 |
|---|---|
| [JetBrains Mono](https://github.com/JetBrains/JetBrainsMono) | SIL OFL 1.1；官方 v2.304 可变字体，去掉了 ExtraLight 与 ExtraBold 两个命名实例 |
| [Noto Sans Symbols 2](https://github.com/notofonts/symbols) | SIL OFL 1.1；未修改 |
| [Symbols Nerd Font Mono](https://github.com/ryanoasis/nerd-fonts) | MIT；官方 v3.4.0 Regular，未修改。所含图标集另有各自许可，列于 `app.txt` |

### 按需下载

这些字体不在 APK 中，用户可在字体设置中下载，文件存于应用私有目录。具体文件与校验值见 [FontCatalog.kt](app/src/main/java/com/briqt/moke/terminal/FontCatalog.kt)。

| 字体 | 许可 | 获取来源 |
|---|---|---|
| [Maple Mono NF CN](https://github.com/subframe7536/maple-font) | SIL OFL 1.1，图标集另有各自许可 | 官方 Release |
| [Fira Code](https://github.com/tonsky/FiraCode) | SIL OFL 1.1 | 官方 Release |
| [Hack](https://github.com/source-foundry/Hack) | MIT 与 Bitstream Vera License | 官方 Release |
| [DejaVu Sans Mono](https://github.com/dejavu-fonts/dejavu-fonts) | Bitstream Vera License | 官方 Release |
| [JetBrainsMono Nerd Font](https://github.com/ryanoasis/nerd-fonts) | SIL OFL 1.1，图标集另有各自许可 | Nerd Fonts 仓库 |
| [Ubuntu Mono](https://design.ubuntu.com/font) | Ubuntu Font Licence | google/fonts |
| [IBM Plex Mono](https://github.com/IBM/plex)、[Source Code Pro](https://github.com/adobe-fonts/source-code-pro)、[Roboto Mono](https://github.com/googlefonts/RobotoMono)、[Inconsolata](https://github.com/googlefonts/Inconsolata)、[Space Mono](https://github.com/googlefonts/spacemono)、[Anonymous Pro](https://www.marksimonson.com/fonts/view/anonymous-pro)、[Cascadia Code](https://github.com/microsoft/cascadia-code)、[Victor Mono](https://github.com/rubjo/victor-mono) | SIL OFL 1.1 | google/fonts |

用户导入的字体只存于其设备，许可由用户自行负责。

## 构建工具

以下工具只用于构建，不进入 APK：Zig 编译器（MIT）、aro（MIT 与 Unicode-3.0）、Minisign 2.0.1（ISC）、Rust crate cc 1.13.0（MIT / Apache-2.0），以及仓库内的 [Gradle Wrapper](https://github.com/gradle/gradle)（Apache-2.0）。libghostty-vt 的依赖归档还包含 wuffs，构建时会移除，不链接。获取、校验与复建步骤见 [CONTRIBUTING](CONTRIBUTING.zh-CN.md)。

## 分发义务

分发 Moke Terminal 的 APK 或其他二进制时，须按 GPL 条款提供完整的对应源码，包括修改、必要的构建脚本，以及 GPL 要求涵盖的链接依赖源码，并保留版权与许可声明。指向上游仓库或预编译库的链接不能代替这项义务。链接的依赖仍遵守各自许可。Moke Terminal 自身的许可见 [LICENSE](LICENSE) 与 [COPYRIGHT.md](COPYRIGHT.md)。

用当前源码构建的 APK 不含 `libmosh-client.so`，mosh 客户端由 `core/` 实现。此前发布的部分 APK 含有该文件。它由 [mobile-shell/mosh](https://github.com/mobile-shell/mosh) 1.4.0 前端与 [rjyo/mosh-android](https://github.com/rjyo/mosh-android) 的预编译静态库构建，采用 GPLv3，作为独立程序通过 PTY 运行，不与应用链接。构建脚本与当时使用的输入见对应版本标签中的 `scripts/build-mosh-native.sh`。后来移除该文件，不改变这些 APK 的许可与对应源码义务。
