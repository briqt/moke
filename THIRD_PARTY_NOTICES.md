# 第三方组件与许可

以下组件保留各自的版权与许可。本文是组件说明，不替代各项目的完整许可文本。许可文本随 APK 提供，位于 `assets/` 下的 `build/NOTICES.txt`、`notices/` 与 `viewer/NOTICES.txt`。

## 内置终端源码

`terminal-view/` 来自 [termux/termux-app](https://github.com/termux/termux-app)，源自 [Android Terminal Emulator](https://github.com/jackpal/Android-Terminal-Emulator)（Jack Palevich 等），采用 **Apache License 2.0**，全文见 [LICENSE-APACHE-2.0.txt](LICENSE-APACHE-2.0.txt)。上游的版权声明予以保留。

本项目保留了视图代码，修改了输入、排版、绘制与滚动处理。会话由应用实现，终端解析、缓冲和搜索由原生内核负责。具体修改见 [terminal-view/README.md](terminal-view/README.md)。

## 原生终端引擎

`libmoke_core.so` 静态链接 [libghostty-vt](https://github.com/ghostty-org/ghostty) 1.1.0（MIT，Mitchell Hashimoto 与 Ghostty 贡献者）。对应上游提交为 `58deb5fb92503433c9da25047f9e7932b0ef1a2c`。本项目修改了区域指示符宽度、超限链接与八位控制序列处理，并增加了终端动作观察和输入状态读取接口。补丁和校验值见 [scripts/vt](scripts/vt/inputs.lock.json)。许可文本位于 APK 的 `assets/build/NOTICES.txt`。

| 组件 | 许可与用途 |
|---|---|
| Zig 0.17.1 | 编译器为构建工具，运行时采用 MIT，随附 musl 版权及许可文本 |
| Highway 1.2.0 | SIMD 支持，按 BSD-3-Clause 使用 |
| [simdutf 9.2.1](https://github.com/simdutf/simdutf/releases/tag/v9.2.1) | 以官方发布的 C++ 源码覆盖上游内嵌版本，MIT / Apache-2.0，保留所含第三方声明 |
| translate_c 2.0.0 | C 接口转换支持，MIT |
| uucode 0.2.0 | Unicode 数据与文本处理，MIT、Unicode-3.0，含 Björn Höhrmann 许可声明 |
| [Unicode 18.0.0](https://www.unicode.org/Public/18.0.0/ucd/extracted/DerivedGeneralCategory.txt) | VTF1 符号类别表取自 uucode 包内的 `DerivedGeneralCategory.txt`，合并 Co、Sm、Sc、Sk、So 区间后编入二进制。© 2026 Unicode®, Inc.，按 [Unicode-3.0](https://www.unicode.org/license.txt) 使用，许可全文随包提供 |
| RustCrypto base64ct 1.8.3 | Base64 编解码，按 MIT 使用 |

构建与校验工具包括 aro（MIT、Unicode-3.0）、Minisign 2.0.1（ISC）及 Rust cc 1.13.0（MIT / Apache-2.0）。上游依赖归档还包含 wuffs，构建时关闭 Kitty 图形并在校验后移除此包，不链接该编解码器。获取、验签和复建步骤见[贡献指南](CONTRIBUTING.zh-CN.md)。

## 随 APK 分发的字体

字体位于 `app/src/main/res/font/`。

| 字体 | 文件 | 许可与修改 |
|---|---|---|
| [JetBrains Mono](https://github.com/JetBrains/JetBrainsMono) | `jetbrains_mono.ttf` | SIL OFL 1.1；与官方 v2.304 可变字体相比，仅少 ExtraLight 与 ExtraBold 两个命名实例 |
| [Noto Sans Symbols 2](https://github.com/notofonts/symbols) | `noto_sans_symbols2.ttf` | SIL OFL 1.1，未修改；符号回退 |
| [Symbols Nerd Font Mono](https://github.com/ryanoasis/nerd-fonts) | `symbols_nerd_font.ttf` | nerd-fonts 项目为 MIT，所含图标集另有各自许可；取官方 v3.4.0 Regular，未修改 |

含 Nerd 图标的字体还须遵守上游列明的图标集许可，见 [nerd-fonts LICENSE](https://github.com/ryanoasis/nerd-fonts/blob/master/LICENSE)。

## 按需下载的字体

这些字体不随 APK 分发，用户可在字体设置中下载，文件存于应用私有目录。下载来源包括项目官方仓库、GitHub Releases 和 `google/fonts`；具体文件与校验值见 [FontCatalog.kt](app/src/main/java/com/briqt/moke/terminal/FontCatalog.kt)。

| 字体 | 许可 | 获取来源 |
|---|---|---|
| [Maple Mono NF CN](https://github.com/subframe7536/maple-font) | SIL OFL 1.1；图标集许可另见上游 | 官方 Release |
| [Fira Code](https://github.com/tonsky/FiraCode) | SIL OFL 1.1 | 官方 Release |
| [Hack](https://github.com/source-foundry/Hack) | MIT 与 Bitstream Vera License | 官方 Release |
| [IBM Plex Mono](https://github.com/IBM/plex) | SIL OFL 1.1 | google/fonts |
| [Source Code Pro](https://github.com/adobe-fonts/source-code-pro) | SIL OFL 1.1 | google/fonts |
| [Roboto Mono](https://github.com/googlefonts/RobotoMono) | [SIL OFL 1.1](https://github.com/google/fonts/blob/main/ofl/robotomono/OFL.txt) | google/fonts |
| [Ubuntu Mono](https://design.ubuntu.com/font) | Ubuntu Font Licence（UFL） | google/fonts |
| [Inconsolata](https://github.com/googlefonts/Inconsolata) | SIL OFL 1.1 | google/fonts |
| [Space Mono](https://github.com/googlefonts/spacemono) | SIL OFL 1.1 | google/fonts |
| [Anonymous Pro](https://www.marksimonson.com/fonts/view/anonymous-pro) | SIL OFL 1.1 | google/fonts |
| [Cascadia Code](https://github.com/microsoft/cascadia-code) | SIL OFL 1.1 | google/fonts |
| [JetBrainsMono Nerd Font](https://github.com/ryanoasis/nerd-fonts) | SIL OFL 1.1；图标集许可另见上游 | nerd-fonts 官方仓库 |
| [Victor Mono](https://github.com/rubjo/victor-mono) | SIL OFL 1.1 | google/fonts |
| [DejaVu Sans Mono](https://github.com/dejavu-fonts/dejavu-fonts) | Bitstream Vera License | 官方 Release |

用户导入的 TTF / OTF 仅存于设备本地，不随 APK 分发；其许可由用户自行负责。

## 应用依赖

### Rust 核心

以下 crate 编入 `libmoke_core.so`。版本与校验值见 `core/Cargo.toml` 与 `core/Cargo.lock`。

| 组件 | 许可 | 用途 |
|---|---|---|
| [russh](https://github.com/warp-tech/russh)（`russh`、`russh-cryptovec`、`russh-util`） | Apache-2.0 | SSH 协议客户端 |
| [russh-sftp](https://github.com/AspectUnk/russh-sftp) | Apache-2.0 | SFTP 客户端 |
| [AWS-LC](https://github.com/aws/aws-lc-rs)（`aws-lc-rs`、`aws-lc-sys`） | ISC、Apache-2.0、BSD-3-Clause、MIT，含源自 BoringSSL 与 OpenSSL 的代码 | SSH 加密算法 |
| [curve25519-dalek](https://github.com/dalek-cryptography/curve25519-dalek)（`curve25519-dalek`、`ed25519-dalek`）与 [subtle](https://github.com/dalek-cryptography/subtle) | BSD-3-Clause | Ed25519 / X25519 与常量时间运算 |
| [RustCrypto](https://github.com/RustCrypto)（`ssh-key`、`ml-kem`、`p256`、`rsa` 等） | MIT / Apache-2.0 | SSH 密钥格式与密钥交换 |
| [RustCrypto](https://github.com/RustCrypto)（`argon2`、`aes-gcm`、`zeroize`） | MIT / Apache-2.0 | 备份快照密钥派生与认证加密 |
| [RustCrypto](https://github.com/RustCrypto)（`aes`、`ocb3`、`dbl`） | MIT / Apache-2.0 | mosh 数据报认证加密 |
| [prost](https://github.com/tokio-rs/prost) | Apache-2.0 | mosh 状态同步消息编解码 |
| [flate2](https://github.com/rust-lang/flate2-rs)、[miniz_oxide](https://github.com/Frommi/miniz_oxide) | MIT / Apache-2.0 | mosh 状态差量与 SSH 传输压缩 |
| [encoding_rs](https://github.com/hsivonen/encoding_rs) | Apache-2.0 / MIT 与 BSD-3-Clause | Telnet 字符编码流式转换 |
| [Tokio](https://github.com/tokio-rs/tokio) | MIT | 异步运行时 |
| [serde_json](https://github.com/serde-rs/json) | MIT / Apache-2.0 | 存储记录的 JSON 读写 |
| [UniFFI](https://github.com/mozilla/uniffi-rs)（`uniffi` 及其组件） | MPL-2.0 | Rust 与 Kotlin 跨语言绑定 |
| Rust 标准库与其余传递 crate | 均可按 MIT 或 Apache-2.0 使用 | 核心引擎运行时 |

### 网络桥接

以下 Go 模块编入 `libgojni.so`。选定版本见 `netbridge/go.mod`，校验值见 `netbridge/go.sum`。

| 组件 | 许可 | 用途 |
|---|---|---|
| [Tailscale](https://github.com/tailscale/tailscale)（`tailscale.com`） | BSD-3-Clause | 用户态 tailnet 节点 |
| [gVisor](https://github.com/gvisor/gvisor)（`gvisor.dev/gvisor`） | Apache-2.0，部分文件为 BSD 或 MIT | 用户态网络协议栈 |
| [wireguard-go](https://github.com/tailscale/wireguard-go)（`github.com/tailscale/wireguard-go`） | MIT | 用户态 WireGuard |
| Go 运行时与 `golang.org/x/*` | BSD-3-Clause | 运行时、网络与加密 |
| `github.com/klauspost/compress` | BSD-3-Clause，其中 `xxhash` 为 MIT | 压缩 |
| `filippo.io/edwards25519`、`github.com/go-json-experiment/json`、`github.com/hdevalence/ed25519consensus`、`github.com/tailscale/peercred`、`go4.org/netipx` | BSD-3-Clause | 传递依赖 |
| `github.com/creachadair/msync`、`github.com/huin/goupnp` | BSD-2-Clause | 传递依赖 |
| `github.com/fxamacker/cbor/v2`、`github.com/gaissmai/bart`、`github.com/mdlayher/socket`、`github.com/x448/float16` | MIT | 传递依赖 |
| `github.com/golang/groupcache`、`github.com/google/btree`、`github.com/pires/go-proxyproto`、`go4.org/mem` | Apache-2.0 | 传递依赖 |

`netbridge/go.mod` 中的其余模块不在 Android 构建的依赖图内，不编入 APK。

### Android

版本见 `gradle/libs.versions.toml`，校验值见 `gradle/verification-metadata.xml`。

| 组件 | 许可 | 用途 |
|---|---|---|
| AndroidX / Jetpack Compose / Material3（含 AndroidX Browser） | Apache-2.0 | Android 界面与浏览器登录 |
| Protocol Buffers（随 AndroidX DataStore 打包） | BSD-3-Clause | 偏好设置存储 |
| Kotlin 标准库、协程、`kotlinx-serialization` 与 `atomicfu` | Apache-2.0 | 语言运行时 |
| [OkHttp](https://github.com/square/okhttp)（含 Okio） | Apache-2.0 | WebDAV 备份与崩溃报告的 HTTP 客户端 |
| [Public Suffix List](https://publicsuffix.org/)（随 OkHttp 打包） | MPL-2.0 | 域名后缀数据 |
| [Java Native Access (JNA)](https://github.com/java-native-access/jna) | Apache-2.0（Apache-2.0 / LGPL-2.1+ 双许可，按 Apache-2.0 使用），含 [libffi](https://github.com/libffi/libffi)（MIT） | 原生动态库加载桥接 |
| JSpecify、JetBrains Annotations、Guava ListenableFuture | Apache-2.0 | 传递依赖 |

### 文件查看器

以下组件打包进 `app/src/main/assets/viewer/viewer.js`。版本与校验值见 `webviewer/package.json` 与 `webviewer/package-lock.json`。

| 组件 | 许可 | 用途 |
|---|---|---|
| [CodeMirror 6](https://codemirror.net/)（含 [Lezer](https://lezer.codemirror.net/)、`style-mod`、`w3c-keyname`、`crelt` 与 `@marijn/find-cluster-break`） | MIT | 内置文件查看与编辑 |
| [marked](https://github.com/markedjs/marked) | MIT | Markdown 离线渲染 |
| [DOMPurify](https://github.com/cure53/DOMPurify) | Apache-2.0（Apache-2.0 / MPL-2.0 双许可，按 Apache-2.0 使用） | HTML 净化 |

### 仓库内的构建工具

[Gradle Wrapper](https://github.com/gradle/gradle)（`gradlew`、`gradlew.bat` 与 `gradle/wrapper/`）采用 Apache-2.0，仅用于构建。

## 分发义务

当前源码构建的 APK 不含 `libmosh-client.so`，mosh 客户端由 `core/` 实现。

此前发布的部分 APK 仍含该文件。它来自 [mobile-shell/mosh](https://github.com/mobile-shell/mosh) 1.4.0 前端与 [rjyo/mosh-android](https://github.com/rjyo/mosh-android) 预编译静态库，采用 **GPLv3**，是通过 PTY 运行的独立可执行文件，不与应用产品层链接。构建脚本及当时使用的输入说明见对应版本标签中的 `scripts/build-mosh-native.sh`。这些 APK 的许可与对应源码义务，不因后续版本移除该文件而改变。

分发含 GPL 组件的 APK 或其他二进制时，须按适用 GPL 条款提供与所分发产物对应的完整源码，包括修改、必要构建脚本及 GPL 要求涵盖的链接依赖源码，并保留版权和许可通知。引用上游仓库或提供预编译库下载地址，不能代替对应源码义务；链接依赖仍须遵守各自许可。产品层的许可另见 [LICENSE](LICENSE) 与 [COPYRIGHT.md](COPYRIGHT.md)。
