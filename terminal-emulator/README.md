# terminal-emulator

本模块来自 [termux/termux-app](https://github.com/termux/termux-app)，源自 [Android Terminal Emulator](https://github.com/jackpal/Android-Terminal-Emulator)，采用 **Apache License 2.0**。许可全文见 [LICENSE-APACHE-2.0.txt](../LICENSE-APACHE-2.0.txt)。

## 本项目的修改

- `TerminalEngine` 定义会话使用的引擎接口。首次收到尺寸时，由注入的工厂创建引擎，随后启动传输。远端结束后仍可读历史，显式销毁会话时关闭引擎。
- `DrawSource` 提供一次绘制所需的只读窗口、行、簇和样式段。`LegacyEngine` 封装 Java 模拟器，`LegacyDrawSource` 直接借用行数组，合成两种光标相位下的颜色、覆盖和借位资格，`LegacyGlyph` 将码点映射到图元。

- `TerminalSession.java` 与新增的 `TerminalTransport.java`：会话改为传输无关，不再自行启动本地 shell，并移除本地 PTY JNI（子进程 PTY 由顶层 `core/` Rust 内核承载）；远端输出经 `ByteQueue` 与主线程 `Handler` 进入模拟器。保留视图所需的会话 API，分别上报连接失败与会话结束，状态文案由应用层提供。
- `TerminalEmulator.java`、`TerminalRow.java`、`TerminalBuffer.java`：识别 DECSET 1003 鼠标跟踪状态，提供 `isBracketedPasteMode()` 查询，解析 OSC 9 / OSC 777 通知，并在行折行与重排时跟踪宽字符跳格状态及缓冲区代数。
- 新增 `TerminalBufferSearch.java`：跨软折行逻辑行的大小写不敏感子串查找与宽字符列区间映射（无 Android 依赖，由单元测试覆盖）。
- `TerminalOutput.java`、`TerminalSessionClient.java` 与 `TerminalSession.java`：传递终端通知回调，由应用层决定是否提醒用户。

应用层的 SSH / mosh / Telnet 实现位于 `app/`。第三方组件说明见 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)。
