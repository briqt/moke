# terminal-view (vendored)

复制自 [termux/termux-app](https://github.com/termux/termux-app) 的 `terminal-view` 模块，
许可 **Apache License 2.0**（源自 [Android Terminal Emulator](https://github.com/jackpal/Android-Terminal-Emulator)）。

## Moke Terminal 的修改

除构建脚本改为 Kotlin DSL 外，本地修改如下：

- `TerminalRenderer` 从只读 `DrawSource` 借用一帧，先画所有背景、查找高亮和光标，再画文字、图元与装饰。字体测量、定位和缩放保留在视图层。
- 应用注入的 `GlyphPainter` 预取并缓存 `moke-glyph` 生成的矩形和闭合路径，按帧内前景色绘制框线、块元素、盲文和分隔符。
- `GlyphLayout` 处理字形落位、可用宽度内的缩放和新增行距的上下分配。
- `TerminalView`：
  - 新增 `setFontSpacing(lineSpacingMul, letterSpacingEm)`，重建渲染器并重算行列；
  - 滑动处理：手势开始时按所选滑动方式向引擎取得去向，再滚动本地历史、发送滚轮事件或方向键；提供滚屏位置变化与“无处可滚”回调；`mokeScrollToBottom()` 跳回最新输出；
  - 本地滚屏文本查找接口：匹配由引擎完成，视图负责定位与上下跳转；
  - 选区可由引擎持有，`SelectionContent` 提供操作项，视图绘制选区与手柄；
  - 新增 `dismissTextSelectionMode()` 供预测性返回手势显式立即收起文本选区。
- `TerminalSession`、`TerminalEngine` 与 `DrawSource` 是视图与应用之间的接口，由 `app/` 实现：会话提供尺寸、输入和运行状态，引擎提供滚动路由、输入发送、搜索结果与可见文本，绘制帧提供只读的窗口、行、簇和样式段。
- `TerminalInputConnection` 保留输入法的组合文本与选区状态，并回报给系统。
- `MokeScroll` 定义滚动模式与动作常量，`ScrollMotion` 与 `ScrollViewport` 负责惯性与本地历史位置。手势和逐帧取消仍由视图负责。
- `TextSelectionCursorController`：去掉文本选择工具条中的“More…”项（本项目未注册上下文菜单，该项无作用）。

其余定制应在 `app/` 完成，经上述接口接入，以便跟进上游。详见根目录 [THIRD_PARTY_NOTICES](../THIRD_PARTY_NOTICES.zh-CN.md)。

宿主侧绘制调用比对见 [renderer-check](renderer-check/README.md)。
