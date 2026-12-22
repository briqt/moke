# terminal-emulator

本模块来自 [termux/termux-app](https://github.com/termux/termux-app)，源自 [Android Terminal Emulator](https://github.com/jackpal/Android-Terminal-Emulator)，采用 **Apache License 2.0**。许可全文见 [LICENSE-APACHE-2.0.txt](../LICENSE-APACHE-2.0.txt)。

## 本项目的修改

- 上游的终端解析、缓冲、本地 PTY 与会话类已移除，本模块目前不含源码。解析、缓冲、输入编码、搜索和选区计算由 `core/crates/moke-vt` 承担。
- 视图使用的会话、引擎与绘制帧接口位于 [terminal-view](../terminal-view/README.md)，由 `app/` 实现。

第三方组件说明见 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)。
