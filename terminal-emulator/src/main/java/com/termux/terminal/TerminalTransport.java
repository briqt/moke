package com.termux.terminal;

/**
 * Session lifecycle adapter: starts, sizes, writes to and closes a transport. Its owner projects
 * remote output to the engine and reports the end to the session. Writes must return without
 * waiting on remote I/O.
 */
public interface TerminalTransport {

    /**
     * 会话就绪、emulator 已按初始尺寸创建后调用一次。实现应在此建立连接并启动 I/O。
     *
     * @param session           所属会话：结束时由传输的所有者调用 {@link TerminalSession#onProjectedEnd}
     * @param columns           初始列数
     * @param rows              初始行数
     * @param cellWidthPixels   单元格像素宽
     * @param cellHeightPixels  单元格像素高
     */
    void start(TerminalSession session, int columns, int rows, int cellWidthPixels, int cellHeightPixels) throws Exception;

    /** 用户输入字节 -> 远端。 */
    void write(byte[] data, int offset, int count);

    /** 终端尺寸变化 -> 通知远端（SSH window-change / mosh resize）。 */
    void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels);

    /** 关闭并释放资源。可重复调用。 */
    void close();
}
