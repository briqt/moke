# 参与 Moke Terminal

[English](CONTRIBUTING.md) · **简体中文**

## 反馈与贡献

欢迎反馈问题、提出建议和提交 Pull Request。

- **问题反馈**：请提供复现步骤、预期与实际表现、Android 版本，以及相关服务器或代理的能力。
- **Pull Request**：每个 PR 聚焦一个问题，说明改动目的、实现方式与验证结果。行为变更请补充或更新测试，并运行下文的相关检查。
- **标签**：Issue 按 `bug`、`enhancement`、`question` 分类。改动随预览版发布后，对应 Issue 标记 `released-in-rc` 并保持开放，待正式版发布或反馈者确认后关闭；不打算实现的需求以「不打算做」（not planned）关闭。

请勿在代码、日志或截图中包含密码、私钥、令牌及其他敏感信息。

## 目录结构

| 路径 | 内容 |
|---|---|
| `app/` | Android 应用：Jetpack Compose 界面、会话宿主，以及文件、通知、Keystore 等系统能力（Kotlin） |
| `terminal-view/` | 终端视图：绘制、手势与文字输入，改自 Termux（Java） |
| `core/` | Rust 工作区，编译为 `libmoke_core.so` |
| `netbridge/` | 内置网络：Tailscale 节点、代理与 mosh 的 UDP 中继（Go） |
| `webviewer/` | 文件预览与文本编辑页面（JavaScript），构建产物已入库，位于 `app/src/main/assets/viewer/` |
| `scripts/` | 构建、校验与巡检脚本 |

`core/crates/` 中的模块：

| 模块 | 内容 |
|---|---|
| `moke-vt` | 终端状态、输入编码、滚屏历史与查找，基于 libghostty-vt |
| `moke-glyph`、`moke-text` | 框线等图形字符的形状；链接与路径识别 |
| `moke-ssh`、`moke-mosh`、`moke-telnet` | 各协议实现，SFTP 在 `moke-ssh` 中 |
| `moke-sync` | 备份加密、恢复规划与版本比较 |
| `moke-domain` | 主机、路由、tmux、文件传输、网络与存储记录的规则 |
| `moke-kernel` | 会话、端口转发、文件传输、存储与网络的运行时 |
| `moke-ffi`、`moke-bindgen` | Kotlin 绑定及其生成器（UniFFI） |

`scripts/verify-core-layering.py` 检查这些模块之间的依赖方向。

## 构建条件

以下命令在仓库根目录执行，需要 Bash 4 及以上、GNU coreutils、Python 3.9 及以上、Git、curl、支持 xz 的 tar 与 unzip。macOS 自带 Bash 3.2，须另装新版，并在 `PATH` 中排在 `/bin` 之前。

- **JDK 25**，与 CI 一致；使用仓库自带的 Gradle wrapper。Gradle、Android Gradle Plugin 与 Kotlin 版本锁定在 `gradle/wrapper/gradle-wrapper.properties` 和 `gradle/libs.versions.toml`。
- **Android SDK 平台 37.2**、锁定的 Android Gradle Plugin 所需的 Build-Tools，以及 **NDK r30（`30.0.16248370`）**。应用支持 Android 11 及以上，仅打包 `arm64-v8a`。
- **Rust**：安装 `core/rust-toolchain.toml` 指定的准确版本并添加 `aarch64-linux-android` 目标；Rust 依赖由 `core/Cargo.toml`、`core/Cargo.lock` 锁定。
- **Go**：安装 `netbridge/go.mod` 指定的准确版本：优先 `toolchain`，未声明时使用 `go` 行。网络构建脚本发现本机版本不符会报错，不会自动下载工具链。Go 依赖与 gomobile/gobind 由 `netbridge/go.mod`、`netbridge/go.sum` 锁定。
- **Node.js 与 npm**：仅修改 `webviewer/` 时需要。

设置 SDK、NDK 路径；若尚无 `local.properties`，创建并填写 SDK 路径：

```bash
export ANDROID_HOME=/path/to/Android/sdk
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/30.0.16248370"
# local.properties: sdk.dir=/path/to/Android/sdk
```

两个 native 构建脚本均接受 `ANDROID_NDK_HOME` 或 `ANDROID_NDK`，前者优先。

## 终端引擎构建输入

宿主支持安装 Xcode 命令行工具的 Apple 芯片 Mac，以及安装 C 编译器的 x86_64 GNU/Linux。Android 目标为 arm64、API 30。Rust 默认启用 `vt`，将 libghostty-vt 静态链入核心库。宿主测试也需要相应的头文件与宿主静态库。

```bash
python3 scripts/vt/native.py fetch
(cd core && cargo fetch --locked)
```

获取脚本只下载缺失文件，默认缓存到 `build/vt-inputs`。将 `MOKE_VT_ROOT` 设置为绝对路径可在多个工作区共享缓存。[输入锁](scripts/vt/inputs.lock.json) 固定 Minisign 2.0.1、Zig 0.17.1、libghostty-vt 1.1.0、依赖包、许可来源与补丁。获取和构建时均先核对 SHA-256，再用锁定的 Minisign 验证 Zig、libghostty-vt 归档与上游校验清单的签名。构建时重新解压，核对 Zig 包哈希和许可元数据，应用补丁后核对修改文件与声明摘要。校验失败时删除受影响的缓存文件和对应签名，再重新获取。更新锁之前须核对上游来源。

构建使用 [simdutf 官方 9.2.1 发布包](https://github.com/simdutf/simdutf/releases/tag/v9.2.1) 覆盖内嵌源码，修复 GHSA-pw55-7mm7-cvhh 和 GHSA-2hcf-vh97-g9vq。该标签和提交未签名，输入锁固定 GitHub 发布页提供的 `singleheader.zip`、`simdutf.cpp`、`simdutf.h` 三项 SHA-256。待 libghostty-vt 内置这两项修复后移除覆盖。

离线复建时保留上述下载文件和 Cargo 缓存。第二条命令使用新项目目录和独立编译目录，逐字节比较 Android 核心库、Kotlin 绑定与声明。

```bash
CARGO_NET_OFFLINE=true bash scripts/build-rust-core.sh
bash scripts/verify-core-distribution.sh rebuild
```

Zig 通过 `--system` 从本地目录解析依赖。macOS 使用 `sandbox-exec` 禁止联网。Linux 允许非特权用户命名空间时使用独立网络命名空间。若系统禁用此功能，脚本会告警，此时只保证离线解析依赖。如需强制断网，请在禁用网络的容器中构建。

## 核心模块、网络桥接与 Debug 构建

每次应用构建都需要 Rust 核心模块与 Go 网络桥接产物。先按[上文](#终端引擎构建输入)获取终端引擎输入，再执行：

```bash
bash scripts/build-rust-core.sh
bash scripts/verify-rust-core.sh check
(cd netbridge && go mod download)
bash scripts/build-netbridge.sh
bash scripts/verify-netbridge.sh check
./gradlew assembleDebug
```

上述脚本分别生成 `app/libs/rust-core` 与 `app/libs/netbridge.aar` 及其内容指纹。已验证且与当前输入一致的产物会直接复用，否则按锁定输入重新构建。Gradle 构建前核对生产源码、依赖锁、构建参数与产物摘要；产物缺失、陈旧或损坏时，须重新运行对应构建脚本，Gradle 不会自动重建。不要只复制产物而遗漏生成的指纹，也不要手工修改指纹。

修改 `webviewer/` 后，须重新构建已入库的产物，并与源码一同提交。产物与源码不符时，Gradle 会拒绝构建。

```bash
bash scripts/build-webviewer.sh
```

Debug APK 位于 `app/build/outputs/apk/debug/`。主字体与符号兜底资源已入库；中文默认使用系统字体，也可在字体管理中下载或导入其他字体。

## Release 构建

```bash
./gradlew assembleRelease
bash scripts/verify-bundled-fonts.sh apk app/build/outputs/apk/release/app-release.apk
bash scripts/verify-core-distribution.sh apk app/build/outputs/apk/release/app-release.apk
bash scripts/verify-elf-alignment.sh apk app/build/outputs/apk/release/app-release.apk
```

APK 字体校验按内容核对随包资源，拒绝缺失、额外或内容不符的字体。另两项分别校验核心库与许可文本，以及全部原生库的 16 KB 对齐。Release APK 位于 `app/build/outputs/apk/release/`。发布签名通过 `MOKE_KEYSTORE`、`MOKE_KEYSTORE_PASSWORD`、`MOKE_KEY_ALIAS`、`MOKE_KEY_PASSWORD` 配置；本地未配置签名时会使用 debug 密钥，不能替代固定签名的公开发布包。

分发时须遵守 [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.zh-CN.md#分发义务) 中的许可与对应源码义务，包括 native 组件及其链接依赖。

## 测试与检查

```bash
./gradlew testDebugUnitTest lintDebug
(cd core && cargo test --workspace --locked)
(cd core && cargo clippy --workspace --all-targets --locked -- -D warnings)
python3 -I scripts/verify-core-layering.py
(cd netbridge && go test -race -count=1 ./...)
bash scripts/test-verify-rust-core.sh
bash scripts/test-verify-netbridge.sh
```

不带模块前缀的 Gradle 任务覆盖全部模块。Rust 测试链接 `scripts/build-rust-core.sh` 构建的宿主库，请先运行该脚本。Clippy 需在 `core/` 中执行 `rustup component add clippy` 安装。Go race 测试需要主机 C 编译器。

CI 并行构建 Rust 核心和 Go 网络桥接，同时执行 Rust 测试、Clippy 与模块依赖方向检查。网络桥接任务包含 Go race 测试。两项构建完成后，CI 组装 Debug APK，执行 JVM 测试与 Android Lint，再校验 APK 的随包字体、16 KB 对齐、核心库和声明文件。

拉取请求只读取构建缓存，只有推送到 `main` 时才写入缓存。推送到 `main` 和发版时还会独立重建核心，逐字节比对 Android 核心库、Kotlin 绑定和声明文件。

Android 仪器测试工作流每周在模拟器上运行一次，也可手动启动。

安全巡检工作流每周检查 Rust、Go 和文件预览模块的依赖漏洞。推送到 `main` 的改动涉及受监测的依赖文件或巡检工作流本身时，也会触发检查。

联网执行 `python3 scripts/audit-vt.py` 可核对原生依赖的上游通告，覆盖 Zig 包和内嵌 C/C++。安全巡检也会执行该命令。遇到新增或修订的通告，请按锁定版本和目标架构评估后再更新 `scripts/vt-advisories.json`。公开通告源可能不完整。

发布工作流会重新执行 Rust 测试，签名 APK，检查包内原生库与字体，并发布构建来源证明。

## 代码约定

- 协议、连接规则、传输与存储数据放在 `core/`。`app/` 负责界面与 Android 系统能力，并实现 `terminal-view/` 的 `TerminalSession`、`TerminalEngine` 与 `DrawSource` 接口。
- 尽量减少对内置 Apache-2.0 模块 `terminal-view/` 的修改，必要改动在模块 README 中说明。
- 构建时会拒绝 `core/` 与 `netbridge/` 引入 GPL、AGPL 或 LGPL 依赖，可选用宽松许可的 Rust crate 除外。改动涉及 [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.zh-CN.md) 所列组件时，同步更新中英两版。
- 随 APK 提供的许可文本由构建脚本从 Rust、Go 与文件查看器依赖的锁定源码中收集。Android 库、字体与 `terminal-view/` 的文本在 `app/src/main/assets/notices/app.txt` 中维护，修改后须对照上游许可核对，并更新 `scripts/app-notices.sha256`。以下情况构建会失败：找不到组件自身的许可；组件没有版权行且未在 `scripts/notices.py` 中注明；其中登记的文件或版权行不见了；没有列出某个 Android 库的组名。这些检查不能发现缺少的每一份文件和上游的全部署名，也看不出已列出的组中新增组件的许可是否不同，新增和升级依赖时须人工核对源码。
- 提交标题用一句简短的英文祈使句说明改动，正文写原因。发版与文档可用 `chore:`、`docs:` 前缀。
- Kotlin 遵循官方代码风格（`kotlin.code.style=official`）。
- 界面文字一律放进 `res/values` 与其他各 `res/values-*`，同一次改动中补齐。不熟悉的语言可用机器翻译。用简短的书面语说明发生了什么、接下来怎么做，不写内部机制和实现限制。

## 翻译

界面文案的英文在 `app/src/main/res/values/`，其他语言各有一个 `values-*` 目录，文件与条目名相同。修正译文直接改对应文件；新增语言还需加入 `LocaleManager.kt` 的 `Language`、`languages.xml` 和 `ResourceConsistencyTest`，后者会检查有无遗漏，以及参数和复数形式是否正确。

- `%1$s` 这类占位符原样保留，可按句子需要调整顺序。
- 协议与产品名称不翻译。
- 同一个词只用一种译法，如主机、会话。

## 发布规范

- 正式版 tag 使用 `vX.Y.Z`，预发布使用 `vX.Y.Z-rc.1` 之类的 SemVer 后缀；`versionName` 等于去掉前导 `v` 的 tag。
- 每个分发的 APK 都必须递增 `versionCode`，同一 `X.Y.Z` 的预发布转正式版也不例外。
- 带 SemVer 后缀的 tag 发布为 GitHub Pre-release，不占用 Latest。应用内默认检查最新正式版，用户可在设置中开启包含预览版。
- 打 tag 前更新 `CHANGELOG.md`，执行上述测试、Debug 构建与 lint。发布工作流校验 tag 与 `versionName`，并随签名 APK 发布对应版本的变更记录。

## 许可

贡献采用 **GPL-3.0-or-later**，见 [LICENSE](LICENSE)。对 `terminal-view/` 的改动按该模块的 **Apache-2.0** 许可提交，见 [LICENSE-APACHE-2.0.txt](LICENSE-APACHE-2.0.txt)。第三方组件保留各自许可。

对代码的实质性贡献，合入前还须接受[贡献者许可协议](CLA.zh-CN.md)。你保留版权，并授予维护者使用和再许可该贡献的永久许可。这意味着 Moke Terminal（包括你的贡献）也可能以 GPL-3.0-or-later 之外的许可条款发布。修正错字和小幅文档改动无需接受协议。协议不适用于你接受之前提交的贡献。

接受方式是在拉取请求中回复以下英文原文，每个协议版本只需一次。

```
I have read and agree to the Moke Terminal Individual Contributor License Agreement, version 1.0.
```
