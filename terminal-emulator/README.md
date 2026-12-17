# terminal-emulator

本模块来自 [termux/termux-app](https://github.com/termux/termux-app)，源自 [Android Terminal Emulator](https://github.com/jackpal/Android-Terminal-Emulator)，采用 **Apache License 2.0**。许可全文见 [LICENSE-APACHE-2.0.txt](../LICENSE-APACHE-2.0.txt)。

## 本项目的修改

- `TerminalEngine` 定义会话使用的引擎接口。首次收到尺寸时，由注入的工厂创建引擎，随后启动传输。远端结束后仍可读历史，显式销毁会话时关闭引擎。
- `DrawSource` 提供一次绘制所需的只读窗口、行、簇和样式段。终端解析、缓冲、输入编码、搜索和选区计算由 `core/crates/moke-vt` 承担。
- `TerminalSession` 通过 `TerminalTransport` 启动和关闭传输，借助 `ByteQueue` 将远端输出交给主线程。引擎初始化失败时会话停止，传输不会启动。
- `TerminalOutput` 和 `TerminalSessionClient` 传递标题、响铃、通知、目录与剪贴板事件。配色和日志接口仍由本模块提供。

应用层的传输实现位于 `app/`。第三方组件说明见 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)。
