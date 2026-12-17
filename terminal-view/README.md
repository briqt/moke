# terminal-view (vendored)

复制自 [termux/termux-app](https://github.com/termux/termux-app) 的 `terminal-view` 模块，
许可 **Apache License 2.0**（源自 [Android Terminal Emulator](https://github.com/jackpal/Android-Terminal-Emulator)）。

## moke 的修改

除构建脚本改为Kotlin DSL外，本地修改如下：

- `TerminalRenderer` 从只读 `DrawSource` 借用一帧，先画所有背景、查找高亮和光标，再画文字、图元与装饰。字体测量、定位和缩放保留在视图层。
- 应用注入的 `GlyphPainter` 预取并缓存 `moke-glyph` 生成的矩形和闭合路径，按帧内前景色绘制框线、块元素、盲文和分隔符。
- `GlyphLayout` 处理字形落位、可用宽度内的缩放和新增行距的上下分配。
- `TerminalView`：
  - 新增 `setFontSpacing(lineSpacingMul, letterSpacingEm)`，重建渲染器并重算行列；
  - 全屏程序内的滑动处理：按应用层选择的模式决定滚本地历史、发滚轮事件或发方向键；滚屏位置变化与"无处可滚"回调；`mokeScrollToBottom()` 跳回最新输出；
  - 本地滚屏文本查找与上下处跳转接口；
  - 新增 `dismissTextSelectionMode()` 供预测性返回手势显式立即收起文本选区。
- `MokeScroll` 保留模式与动作常量，`TerminalEngine` 提供滚动路由、输入编码、搜索结果和选区坐标。手势和逐帧取消仍由视图负责。
- `TextSelectionCursorController`：去掉文本选择工具条中的 "More…" 项（本项目未注册上下文菜单，该项无作用）。

其余定制应在 `app/` 或通过 `TerminalTransport` 完成，以便跟进上游。详见根目录 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)。

宿主侧绘制调用比对见 [renderer-check](renderer-check/README.md)。
