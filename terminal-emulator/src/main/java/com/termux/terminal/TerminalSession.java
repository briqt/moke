package com.termux.terminal;

import android.annotation.SuppressLint;
import android.os.Handler;
import android.os.Message;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 传输无关的终端会话：把 {@link TerminalEngine}（解析/渲染状态）与一个 {@link TerminalTransport}
 * （SSH / mosh / 本地 demo）粘合起来。
 *
 * <p><b>来源与修改</b>：改写自 termux/termux-app 的 {@code TerminalSession}（Apache-2.0）。
 * 原类通过 JNI {@code forkpty} 绑定本地 PTY；moke 移除了本地 PTY / JNI 逻辑，改为面向
 * {@link TerminalTransport} 的网络会话。引擎由会话创建者注入，首次确定尺寸后构造，在传输启动前就绪。</p>
 *
 * <p>远端输出经 {@link ByteQueue} + 主线程 {@link Handler} 交给 emulator（沿用 termux 的线程模型：
 * 所有 emulator 操作都在主线程进行）。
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

    private static final int MSG_NEW_INPUT = 1;
    private static final int MSG_TRANSPORT_FINISHED = 4;
    /** {@link #MSG_TRANSPORT_FINISHED} 的 obj：连接建立前就失败（已写过失败说明，不再写结束行）。 */
    private static final Object CONNECT_FAILED = new Object();

    public final String mHandle = UUID.randomUUID().toString();

    private final TerminalEngine.Factory engineFactory;
    TerminalEngine mEmulator;

    /** 远端输出队列：传输读线程写入，主线程读出后喂给 {@link TerminalEngine#append}. */
    // One wakeup drains the entire byte queue. Extra queued messages can otherwise
    // monopolize the main thread well after a burst of terminal output.
    private final AtomicBoolean mInputPending = new AtomicBoolean();
    final ByteQueue mProcessToTerminalIOQueue = new ByteQueue(64 * 1024);

    /** 用于把 code point 编码为 UTF-8 再发送。 */
    private final byte[] mUtf8InputBuffer = new byte[5];

    /** 会话回调（标题/文本变化/结束/日志等）。 */
    TerminalSessionClient mClient;

    /** 应用为用户标识设置的会话名（连接名），非终端标题。 */
    public String mSessionName;

    final Handler mMainThreadHandler = new MainThreadHandler();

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

    /** [moke] 见 {@link TerminalEngine#setMokeIgnoreAltScreen(boolean)}；emulator 惰性创建，先存在会话上。 */
    private boolean mMokeIgnoreAltScreen = false;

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

    /** [moke] mosh 会话专用：忽略备用屏切换。emulator 创建前后调用都生效。 */
    public void setMokeIgnoreAltScreen(boolean ignore) {
        mMokeIgnoreAltScreen = ignore;
        if (mEmulator != null) mEmulator.setMokeIgnoreAltScreen(ignore);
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
        mEmulator.setMokeIgnoreAltScreen(mMokeIgnoreAltScreen);
        if (mEngineFailed) return;
        mEmulator.transportStarted();
        if (mEngineFailed) return;
        try {
            mTransport.start(this, columns, rows, cellWidthPixels, cellHeightPixels);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(mClient, LOG_TAG, "transport start failed", e);
            onTransportConnectFailed(String.valueOf(e.getMessage()));
        }
    }

    /**
     * [moke] 传输在**连接建立之前**失败时调用（任意线程）：写一行连接失败文案并结束会话。
     *
     * <p>与连上之后才断开（{@link #onTransportFinished}）分开上报：产品层据此区分"连不上"
     * 和"会话结束"，前者要给出改配置的出路。异步建连的传输（SSH / mosh 引导都在后台线程里连）
     * 失败时也必须走这里，而不是自己写一句再按普通结束上报。
     *
     * @param reason 失败原因；传 null 表示传输已自行写出更具体的说明，这里只上报、不再追加一行。
     */
    public void onTransportConnectFailed(String reason) {
        StatusText text = sessionStatusText != null ? sessionStatusText : statusText;
        String line = text.connectFailed(reason == null ? "" : reason);
        if (reason != null) {
            byte[] b = ("\r\n" + line + "\r\n").getBytes(StandardCharsets.UTF_8);
            processToEmulator(b, b.length);
        }
        // 连不上不是「会话结束」：不再追加一行「会话结束，退出码 1」（那个退出码不属于任何远端进程）。
        mMainThreadHandler.sendMessage(mMainThreadHandler.obtainMessage(MSG_TRANSPORT_FINISHED, CONNECT_FAILED));
    }

    /** 传输层收到远端字节后调用（任意线程）：入队并通知主线程喂给 emulator。 */
    public void processToEmulator(byte[] buffer, int length) {
        if (length <= 0) return;
        if (mProcessToTerminalIOQueue.write(buffer, 0, length) && mInputPending.compareAndSet(false, true)) {
            mMainThreadHandler.sendEmptyMessage(MSG_NEW_INPUT);
        }
    }

    /** 传输层在远端关闭/进程退出时调用（任意线程）。exitCode>0 视为退出码，<0 视为信号。 */
    public void onTransportFinished(int exitCode) {
        mMainThreadHandler.sendMessage(mMainThreadHandler.obtainMessage(MSG_TRANSPORT_FINISHED, exitCode));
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

    /** True once the input queue accepts this entire paste, without waiting for remote I/O. */
    public boolean tryPaste(String text) {
        if (mFinished || mEmulator == null) return false;
        try {
            String paste = mEmulator.formatPaste(text);
            return paste != null && !mFinished && mTransport.tryWrite(paste.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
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

    /** Input events may arrive between attaching a session and its first size. */
    public void writeCharacter(int codePoint, boolean physical, boolean controlDown, boolean altDown) {
        if (mDisposed || mFinished) return;
        int count;
        if (mEmulator == null) {
            try {
                count = engineFactory.encodeBeforeSize(codePoint, physical, controlDown, altDown, mUtf8InputBuffer);
            } catch (Exception | LinkageError error) {
                onEngineFailure();
                return;
            }
        } else {
            count = mEmulator.encodeCharacter(codePoint, physical, controlDown, altDown, mUtf8InputBuffer);
        }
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

    /** 结束会话：关闭底层传输（幂等）。真正的 finished 状态由 transport 回调 onTransportFinished 置位。 */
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
        mProcessToTerminalIOQueue.close();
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
        mProcessToTerminalIOQueue.close();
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

    @SuppressLint("HandlerLeak")
    class MainThreadHandler extends Handler {

        final byte[] mReceiveBuffer = new byte[64 * 1024];

        @Override
        public void handleMessage(Message msg) {
            if (mEngineFailed) return;
            // Clear before reading so concurrent input can always schedule another drain.
            if (msg.what == MSG_NEW_INPUT) mInputPending.set(false);
            int bytesRead = mProcessToTerminalIOQueue.read(mReceiveBuffer, false);
            if (bytesRead > 0 && mEmulator != null) {
                mEmulator.append(mReceiveBuffer, bytesRead);
                if (mEngineFailed) return;
                notifyScreenUpdate();
            }

            if (msg.what == MSG_TRANSPORT_FINISHED) {
                if (mFinished) return;
                mFinished = true;

                // 刷出队列里剩余的远端字节
                int extra;
                while ((extra = mProcessToTerminalIOQueue.read(mReceiveBuffer, false)) > 0 && mEmulator != null) {
                    mEmulator.append(mReceiveBuffer, extra);
                    if (mEngineFailed) return;
                }

                int exitCode = (msg.obj instanceof Integer) ? (Integer) msg.obj : 0;
                mExitStatus = (msg.obj == CONNECT_FAILED) ? -1 : exitCode;
                StatusText text = sessionStatusText != null ? sessionStatusText : statusText;
                String desc = msg.obj == CONNECT_FAILED ? "" : "\r\n" + text.sessionEnded(exitCode) + "\r\n";
                byte[] b = desc.getBytes(StandardCharsets.UTF_8);
                if (mEmulator != null) {
                    if (b.length > 0) mEmulator.append(b, b.length);
                    if (mEngineFailed) return;
                    mEmulator.endOfInput();
                    if (mEngineFailed) return;
                    notifyScreenUpdate();
                }

                mProcessToTerminalIOQueue.close();
                notifyFinished();
            }
        }
    }
}
