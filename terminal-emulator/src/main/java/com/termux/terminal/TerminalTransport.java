package com.termux.terminal;

/**
 * 传输层抽象：把字节流通道（SSH / mosh / 预览样张）接到 {@link TerminalSession}。
 *
 * <p>{@link com.termux.view.TerminalView} 只绑定 {@link TerminalSession}，底层走 SSH 还是 mosh
 * 由本接口的实现决定；具体实现（SshTransport / MoshTransport / PreviewTransport）位于 app 层。
 *
 * <p>线程约定：
 * <ul>
 *   <li>实现自行管理读线程：从远端读到的字节调用 {@link TerminalSession#processToEmulator(byte[], int)}。</li>
 *   <li>远端关闭/进程退出时调用 {@link TerminalSession#onTransportFinished(int)}。</li>
 *   <li>{@link #write} 可能在 UI 线程被调用，实现需避免阻塞（内部缓冲/独立写线程）。</li>
 * </ul>
 */
public interface TerminalTransport {

    /**
     * 会话就绪、emulator 已按初始尺寸创建后调用一次。实现应在此建立连接并启动 I/O。
     *
     * @param session           回调目标：远端输出 -> {@link TerminalSession#processToEmulator},
     *                          结束 -> {@link TerminalSession#onTransportFinished}
     * @param columns           初始列数
     * @param rows              初始行数
     * @param cellWidthPixels   单元格像素宽
     * @param cellHeightPixels  单元格像素高
     */
    void start(TerminalSession session, int columns, int rows, int cellWidthPixels, int cellHeightPixels) throws Exception;

    /** 用户输入字节 -> 远端。 */
    void write(byte[] data, int offset, int count);

    /** Accept a complete input frame only when ready. Unsupported transports decline without writing. */
    default boolean tryWrite(byte[] data) { return false; }

    /**
     * One complete encoded scroll batch, separate from reliable keyboard/paste/protocol input.
     * Asynchronous transports must retain the token and recheck it immediately before stream I/O,
     * bound both pending scroll input and individual batches, and preserve normal input/resize FIFO.
     * The default keeps synchronous/demo transports compatible; it cannot retract an entered write.
     */
    default void writeScroll(byte[] data, int offset, int count, TerminalScrollToken token) {
        if (token.isValid()) write(data, offset, count);
    }

    /** 终端尺寸变化 -> 通知远端（SSH window-change / mosh resize）。 */
    void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels);

    /**
     * 带外执行一条只读/控制命令并返回其 stdout（用于 tmux 侧通道管理等）。
     * 静默、不占前台 PTY。默认不支持返回 null；不支持或尚未连上/失败时返回 null，跑通但无输出返回空串。
     * [moke] 加法式扩展：SSH 复用现有连接；mosh 可按需建立独立 SSH 控制连接。
     */
    default String exec(String command) { return null; }

    /** 关闭并释放资源。可重复调用。 */
    void close();
}
