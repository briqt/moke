package com.termux.terminal;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 传输无关的终端会话：把 {@link TerminalEngine}（解析/渲染状态）与一个 {@link TerminalTransport}
 * （SSH / mosh / 本地 demo）粘合起来。
 *
 * <p><b>来源与修改</b>：改写自 termux/termux-app 的 {@code TerminalSession}（Apache-2.0）。
 * 原类通过 JNI {@code forkpty} 绑定本地 PTY；moke 移除了本地 PTY / JNI 逻辑，改为面向
 * {@link TerminalTransport} 的网络会话。引擎由会话创建者注入，首次确定尺寸后构造，在传输启动前就绪。</p>
 *
 * <p>远端输出由传输的所有者投影给引擎；会话只转发用户输入、尺寸与结束状态，所有回调都在主线程进行。
 */
public class TerminalSession extends TerminalOutput {

    /**
     * [moke] 会话状态行的文案。
     *
     * <p>「连接失败」「会话结束」这两句是 moke 加的（上游只写死一句 {@code [Process completed]}），
     * 而它们会**直接写进终端画面**，属于用户可见文案。这个模块是 vendored 的、拿不到 Android
     * 资源，所以做成注入点：默认英文，app 层在启动时换成按应用内语言取资源的实现。
     *
     * <p>做成 provider 而不是缓存两个字符串，是因为应用内可以随时切语言，缓存会留下旧语言的串。
     */
    public interface StatusText {
        /** 传输启动失败。[reason] 为底层异常消息。 */
        String connectFailed(String reason);

        /** 会话结束。[exitCode] &gt;0=退出码，&lt;0=信号（取负），0=正常结束。 */
        String sessionEnded(int exitCode);
    }

    /**
     * 本会话专用的结束文案（可空）。
     *
     * 全局 {@link #statusText} 说的是"会话结束"这件事本身；但同一件事在不同会话里含义不同——
     * 附加在 tmux 上的会话正常 detach 后，远端程序仍在跑，说"会话结束"就与界面上「已离开 tmux，
     * 远端会话仍在运行」自相矛盾。产品层按会话装一个覆盖实现即可，vendored 层不必知道 tmux。
     */
    public volatile StatusText sessionStatusText;

    /** 默认英文实现；app 层可替换（见 {@link #statusText}）。 */
    public static volatile StatusText statusText = new StatusText() {
        @Override public String connectFailed(String reason) {
            return "[connect failed: " + reason + "]";
        }

        @Override public String sessionEnded(int exitCode) {
            if (exitCode > 0) return "[session ended (code " + exitCode + ")]";
            if (exitCode < 0) return "[session ended (signal " + (-exitCode) + ")]";
            return "[session ended]";
        }
    };

    public final String mHandle = UUID.randomUUID().toString();

    private final TerminalEngine.Factory engineFactory;
    TerminalEngine mEmulator;

    /** 用于把 code point 编码为 UTF-8 再发送。 */
    private final byte[] mUtf8InputBuffer = new byte[5];

    /** 会话回调（标题/文本变化/结束/日志等）。 */
    TerminalSessionClient mClient;

    /** 应用为用户标识设置的会话名（连接名），非终端标题。 */
    public String mSessionName;

    private final TerminalTransport mTransport;
    private final Integer mTranscriptRows;

    /** 传输是否已结束。 */
    private volatile boolean mFinished = false;
    // Only accessed on the main thread, including explicit disposal before EOF.
    private boolean mDisposed;
    private boolean mEngineFailed;
    private boolean mEndNotified;

    /** 结束退出码（>0 退出码，<0 信号或建连失败，0 正常退出）。 */
    private volatile int mExitStatus = 0;

    private static final String LOG_TAG = "TerminalSession";

    /**
     * [moke] 触摸滑过多少个行高发一格滚轮（远端程序收滚轮时用）。与 Termux、触控板一致：每滑过一行发一格。
     * 每格滚 1 行的程序正好跟手；vim 每格 3 行会偏快；tmux 翻历史每格 5 行会更快。
     */
    public static final double DEFAULT_WHEEL_LINE_HEIGHTS = 1.0;

    public TerminalSession(TerminalTransport transport, Integer transcriptRows, TerminalSessionClient client,
                           TerminalEngine.Factory engineFactory) {
        this.engineFactory = engineFactory;
        this.mTransport = transport;
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
    }

    public double getMokeWheelLineHeights() { return DEFAULT_WHEEL_LINE_HEIGHTS; }

    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient = client;
        if (mEmulator != null) mEmulator.updateTerminalSessionClient(client);
    }

    /** 首次调用时初始化 emulator 并启动传输；之后调用则 resize 并通知远端。 */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mDisposed) return;
        if (mEmulator == null) {
            initializeEmulator(columns, rows, cellWidthPixels, cellHeightPixels);
        } else {
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
            if (!mFinished) {
                try {
                    mTransport.updateSize(columns, rows, cellWidthPixels, cellHeightPixels);
                } catch (Exception e) {
                    Logger.logStackTraceWithMessage(mClient, LOG_TAG, "transport updateSize error", e);
                }
            }
        }
    }

    /** 终端标题（通过转义序列设置），未设置则为 null。 */
    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    /** 创建 emulator 并启动底层传输。 */
    public void initializeEmulator(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mDisposed || mEngineFailed || mEmulator != null) return;
        try {
            mEmulator = engineFactory.create(this, columns, rows, cellWidthPixels, cellHeightPixels, mTranscriptRows, mClient);
        } catch (Exception | LinkageError error) {
            onEngineFailure();
            return;
        }
        mEmulator.transportStarted();
        if (mEngineFailed) return;
        try {
            mTransport.start(this, columns, rows, cellWidthPixels, cellHeightPixels);
        } catch (Exception e) {
            // Transports report their own failures; one that throws ends the session once.
            Logger.logStackTraceWithMessage(mClient, LOG_TAG, "transport start failed", e);
            onEngineFailure();
        }
    }

    /** 用户输入字节 -> 传输层（发往远端）。 */
    @Override
    public void write(byte[] data, int offset, int count) {
        if (mFinished) return;
        try {
            mTransport.write(data, offset, count);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(mClient, LOG_TAG, "transport write error", e);
        }
    }

    /** Scroll-only input: retain its cancellation identity all the way to the transport writer. */
    public void writeScroll(byte[] data, int offset, int count, TerminalScrollToken token) {
        if (mFinished || !token.isValid()) return;
        try {
            mTransport.writeScroll(data, offset, count, token);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(mClient, LOG_TAG, "transport scroll write error", e);
        }
    }

    /** Write one complete UTF-8 scroll batch without passing through ordinary input. */
    public void writeScroll(String data, TerminalScrollToken token) {
        if (data == null || mFinished || !token.isValid()) return;
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        writeScroll(bytes, 0, bytes.length, token);
    }

    /** Input events may arrive between attaching a session and its first size; those are dropped. */
    public void writeCharacter(int codePoint, boolean physical, boolean controlDown, boolean altDown) {
        if (mDisposed || mFinished || mEmulator == null) return;
        int count = mEmulator.encodeCharacter(codePoint, physical, controlDown, altDown, mUtf8InputBuffer);
        if (count > 0) write(mUtf8InputBuffer, 0, count);
    }

    public TerminalEngine getEmulator() {
        return mEmulator;
    }

    /** 通知客户端屏幕已更新。 */
    protected void notifyScreenUpdate() {
        if (mClient != null) mClient.onTextChanged(this);
    }

    /** 重置终端状态。 */
    public void reset() {
        if (mEmulator != null) {
            mEmulator.reset();
            notifyScreenUpdate();
        }
    }

    /** 结束会话：关闭底层传输（幂等）。真正的结束状态由传输的所有者经 {@link #onProjectedEnd} 置位。 */
    public void finishIfRunning() {
        if (!mFinished) {
            try {
                mTransport.close();
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(mClient, LOG_TAG, "transport close error", e);
            }
        }
    }

    /** Explicit owner disposal, including previews whose transport never signals EOF. */
    public void dispose() {
        if (mDisposed) return;
        mDisposed = true;
        finishIfRunning();
        if (mEmulator != null) {
            mEmulator.close();
            mEmulator = null;
        }
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        if (mClient != null) mClient.onTitleChanged(this);
    }

    public synchronized boolean isRunning() {
        return !mFinished;
    }

    public int getExitStatus() {
        return mExitStatus;
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        if (mClient != null) mClient.onCopyTextToClipboard(this, text);
    }

    @Override
    public void onRemoteCopyTextToClipboard(String text) {
        if (mClient != null) mClient.onRemoteCopyTextToClipboard(this, text);
    }

    @Override
    public void onPasteTextFromClipboard() {
        if (mClient != null) mClient.onPasteTextFromClipboard(this);
    }

    @Override
    public void onBell() {
        if (mClient != null) mClient.onBell(this);
    }

    @Override
    public void onNotification(String title, String body) {
        if (mClient != null) mClient.onNotification(this, title, body);
    }

    @Override
    public void onControl(TerminalEngine.Control control, int id, boolean enabled) {
        if (mClient != null) mClient.onControl(this, control, id, enabled);
    }

    @Override
    public void onDirectoryAt(String uri, int row, int column, boolean alternate,
                              long epoch, long generation, long shift) {
        if (mClient != null) mClient.onDirectoryAt(this, uri, row, column, alternate, epoch, generation, shift);
    }

    @Override
    public void onEngineFailure() {
        if (mDisposed || mEngineFailed) return;
        mEngineFailed = true;
        mFinished = true;
        mExitStatus = -1;
        try {
            mTransport.close();
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(mClient, LOG_TAG, "transport close error", e);
        }
        if (mClient != null) {
            mClient.onEngineFailure(this);
            notifyFinished();
        }
    }

    /** The owner already drained the stream and committed the end of input. */
    public void onProjectedEnd(int code) {
        if (mDisposed || mFinished) return;
        mFinished = true;
        mExitStatus = code;
        if (code < 0 && sessionStatusText != null) sessionStatusText.connectFailed("");
        notifyFinished();
    }

    private void notifyFinished() {
        if (mEndNotified) return;
        mEndNotified = true;
        if (mClient != null) mClient.onSessionFinished(this);
    }

    @Override
    public void onColorsChanged() {
        if (mClient != null) mClient.onColorsChanged(this);
    }
}
