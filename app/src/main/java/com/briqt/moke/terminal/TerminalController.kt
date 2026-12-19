package com.briqt.moke.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.ViewTreeObserver
import android.net.Uri
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import com.briqt.moke.R
import com.briqt.moke.localized
import com.briqt.moke.core.uniffi.DirectoryEvidence
import com.briqt.moke.core.uniffi.PaneLines
import com.briqt.moke.core.uniffi.SelectionCaps
import com.briqt.moke.core.uniffi.TextAction
import com.briqt.moke.core.uniffi.TextEntity
import com.briqt.moke.core.uniffi.VtAct
import com.briqt.moke.core.uniffi.VtCopy
import com.briqt.moke.core.uniffi.VtPress
import com.briqt.moke.core.uniffi.VtReject
import com.briqt.moke.core.uniffi.freeSelectionActions
import com.termux.terminal.DrawSource
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.terminal.attach.Attachments
import com.briqt.moke.terminal.attach.ClipPaste
import com.termux.terminal.TerminalEngine
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import com.termux.view.textselection.SelectionContent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 同时实现 {@link TerminalSessionClient}（会话回调）与 {@link TerminalViewClient}（视图/输入回调）。
 * 附加键的粘滞修饰状态（Ctrl/Alt）由 UI 层设置，经 read*Key() 反馈给 TerminalView。
 */
class TerminalController(
    context: Context,
    private val onFinished: (Int) -> Unit = {},
    private val onTitle: (String?) -> Unit = {},
    private val onDirectory: (String) -> Unit = {},
) : TerminalViewClient, TerminalSessionClient {

    /** 有终端输出/屏幕更新时回调（供上层刷新会话"最后活动时间"）。 */
    var onActivity: (() -> Unit)? = null

    private val appContext = context.applicationContext
    private val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val clipGeneration = java.util.concurrent.atomic.AtomicLong(1L)
    private val _clipboardVersion = MutableStateFlow(1L)
    internal val clipboardVersion: StateFlow<Long> = _clipboardVersion.asStateFlow()

    private class WeakClipListener(
        private val manager: ClipboardManager,
        owner: TerminalController,
    ) : ClipboardManager.OnPrimaryClipChangedListener {
        private val ref = java.lang.ref.WeakReference(owner)
        override fun onPrimaryClipChanged() {
            val controller = ref.get()
            if (controller != null) {
                controller.noteClipboardChanged()
            } else {
                try { manager.removePrimaryClipChangedListener(this) } catch (_: Throwable) {}
            }
        }
    }

    private val appClipListener = WeakClipListener(clipboard, this)
    private val contextClipListener: WeakClipListener?
    private val clipListenerRegistered: Boolean

    init {
        var ok = runCatching {
            clipboard.addPrimaryClipChangedListener(appClipListener)
            true
        }.getOrDefault(false)
        val ctxClipboard = runCatching {
            context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        }.getOrNull()
        contextClipListener = if (ctxClipboard != null && ctxClipboard !== clipboard) {
            WeakClipListener(ctxClipboard, this).also { listener ->
                ok = runCatching {
                    ctxClipboard.addPrimaryClipChangedListener(listener)
                    true
                }.getOrDefault(false) || ok
            }
        } else null
        clipListenerRegistered = ok
    }

    private fun noteClipboardChanged() {
        val next = clipGeneration.incrementAndGet()
        _clipboardVersion.value = next
    }

    var view: TerminalView? = null
        set(value) {
            if (field === value) return
            val old = field
            field = value
            // Selections shown by the view that went away end with it, and stop following its frames.
            if (old != null) helds.filter { it.view === old }.forEach { end(it, release = true) }
            visibilityListener?.run()
        }

    @Volatile var ctrlActive = false
    @Volatile var altActive = false
    /** 修饰键是否处于锁定态：锁定时不被单次输入消费（连发 Ctrl+C / 连走光标）。 */
    @Volatile var ctrlLocked = false
    @Volatile var altLocked = false
    /** 粘滞修饰键被一次输入消费后回调（让 UI 熄灭 Ctrl/Alt 高亮）——实现 one-shot「用一次即取消」。 */
    var onModifiersConsumed: (() -> Unit)? = null

    /** 当前字号（sp），由 UI 初始化；捏合缩放时按 sp 步进，回调 [onFontSizeSp] 让上层持久化。 */
    var fontSizeSp: Float = DEFAULT_FONT_SIZE_SP
    /** 捏合缩放后回报新字号（sp），上层据此持久化 + 显示缩放提示。 */
    var onFontSizeSp: ((Float) -> Unit)? = null

    /** 光标样式（0=方块 1=下划线 2=竖线）与是否闪烁，由 UI 设置。 */
    @Volatile var cursorStyle: Int = 0
    @Volatile var cursorBlink: Boolean = false

    /** 软键盘模式（见 [KeyboardMode]）；改动后须 [restartInput] 让输入法重新取 EditorInfo。 */
    @Volatile var keyboardMode: KeyboardMode = KeyboardMode.SECURE

    // ---------- TerminalSessionClient ----------
    internal var engineId: String? = null
    private var visibilityListener: Runnable? = null
    override fun engineSessionId() = engineId ?: selectionSessionId
    override fun activeTerminalId() = TerminalAlerts.visibleSessionId
    override fun terminalVisible() = view?.isAttachedToWindow == true && isForegroundVisible()
    override fun observeTerminalVisibility(callback: Runnable?) {
        visibilityListener?.let { TerminalAlerts.observeVisibility(it, false) }
        visibilityListener = callback
        callback?.let { TerminalAlerts.observeVisibility(it, true) }
    }

    private val _engineFailed = MutableStateFlow(false)
    internal val engineFailed = _engineFailed.asStateFlow()
    private val _staticNotice = MutableStateFlow<String?>(null)
    /** A line shown in place of the screen when the terminal never had one. */
    internal val staticNotice = _staticNotice.asStateFlow()
    internal fun showStaticNotice(text: String) { _staticNotice.value = text }

    override fun onEngineFailure(session: TerminalSession) {
        _engineFailed.value = true
        view?.mokeCancelScroll()
        toast(R.string.terminal_engine_error)
    }

    override fun onControl(session: TerminalSession, control: TerminalEngine.Control, id: Int, enabled: Boolean) {
        view?.onEngineControl(control)
    }

    override fun onTextChanged(changedSession: TerminalSession) { onActivity?.invoke(); view?.onScreenUpdated() }
    override fun onTitleChanged(changedSession: TerminalSession) { onTitle(changedSession.title) }
    override fun onDirectoryAt(session: TerminalSession, uri: String, row: Int, column: Int, alternate: Boolean,
                               epoch: Long, generation: Long, shift: Long) {
        val engine = session.emulator ?: return
        if (column < 0) {
            reports.removeAll { it.alternate == alternate }
            reportsVersion++
        } else {
            val path = OscDirectoryReport.parse(uri)?.takeIf(directoryReportFromTarget)?.path
            noteDirectoryReport(path, DirectoryAnchor(path, engine, row, shift, generation, alternate, epoch))
        }
        onDirectory(uri)
    }

    internal fun invalidateDirectoryEvidence() {
        reports.clear()
        reportsVersion++
        forgetPaneDirectory()
    }

    private fun noteDirectoryReport(path: String?, anchor: DirectoryAnchor) {
        val row = anchor.atReport(anchor) ?: return
        var barrier = false
        // An earlier report below this row is from a screen that was cleared or redrawn since; another report on
        // this same row that disagrees with [path] is an observed conflict. Either seals everything above [row] so
        // an older report never pairs across a conflict or redraw.
        reports.retainAll { existing ->
            if (existing.alternate != anchor.alternate) return@retainAll true
            val r = existing.atReport(anchor)
            if (r == null) {
                false
            } else if (r < row) {
                true
            } else {
                if (r > row || existing.key == null || existing.key != path) barrier = true
                false
            }
        }
        if (barrier && path != null && reports.lastOrNull { it.alternate == anchor.alternate }?.key != null) {
            reports.add(anchor.barrier())
        }
        if (path != null || reports.lastOrNull { it.alternate == anchor.alternate }?.key != null) {
            reports.add(anchor)
        }
        while (reports.size > MAX_REPORTS) reports.removeAt(0)
        reportsVersion++
    }

    /**
     * Rows each directory report vouches for: from the report up to the next report, when that one names the
     * same directory on the same machine. Output after the latest report belongs to a command still running
     * (possibly a login elsewhere) and has no directory yet; output ended by another machine's report, or an
     * invalid one, may already come from there; output between reports of two directories may belong to
     * either (`cd b && make` and output before `cd b` look the same). A later report never changes what an
     * earlier pair vouches for. Changes no report shows, such as a login elsewhere that reports nothing or a
     * subshell changing directory, are not detected.
     */
    private fun reportedDirectories(emulator: TerminalEngine): List<DirectoryEvidence> =
        reports.filter { it.alternate == emulator.isAlternateBufferActive }.zipWithNext().mapNotNull { (from, until) ->
            val path = from.key ?: return@mapNotNull null
            if (until.key != path) return@mapNotNull null
            val start = from.row(emulator) ?: return@mapNotNull null
            val end = until.row(emulator) ?: return@mapNotNull null
            DirectoryEvidence(path, start, end, false).takeIf { start < end }
        }
    override fun onSessionFinished(finishedSession: TerminalSession) { onFinished(finishedSession.exitStatus) }

    /** Whether this session is the one the user is looking at; remote clipboard writes count only then. */
    var isForegroundVisible: () -> Boolean = { false }

    override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
        setClipboard(text)
    }

    /** OSC 52: only the visible foreground session may write; background requests are dropped, not queued. */
    override fun onRemoteCopyTextToClipboard(session: TerminalSession, text: String?) {
        if (isForegroundVisible()) setClipboard(text, remote = true)
    }

    private fun setClipboard(text: String?, remote: Boolean = false) {
        val written = !text.isNullOrEmpty() && runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText("moke", text))
        }.isSuccess
        if (!written && !remote) toast(R.string.terminal_copy_failed)
    }

    /**
     * Files pasted into this session go to its host. The flag says whether the menu the user tapped announced
     * an upload; null when the session cannot take files.
     */
    internal var onAttachments: ((List<Uri>, Boolean) -> Unit)? = null
    internal var canUploadAttachments: () -> Boolean = { false }

    override fun onPasteTextFromClipboard(session: TerminalSession?) =
        paste(session, expectedUpload = false, token = null)

    private fun paste(
        session: TerminalSession?,
        expectedUpload: Boolean,
        token: PasteConsentToken?,
    ) {
        session?.emulator ?: return
        val genBefore = clipGeneration.get()
        val clip = clipboard.primaryClip ?: return
        val genAfter = clipGeneration.get()
        val desc = clip.description
        val announcedUpload = expectedUpload &&
            token != null &&
            clipListenerRegistered &&
            canUploadAttachments() &&
            genBefore == token.generation &&
            genAfter == token.generation &&
            desc != null &&
            Attachments.clipLooksLikeFiles(desc) &&
            desc.timestamp == token.timestamp &&
            desc.label?.toString() == token.label &&
            List(desc.mimeTypeCount) { desc.getMimeType(it) } == token.mimeTypes
        when (val paste = Attachments.fromClip(appContext, clip)) {
            is ClipPaste.Files ->
                onAttachments?.invoke(paste.uris, announcedUpload) ?: toast(R.string.attach_telnet)
            // Never paste a content:// address as text: it means nothing on the remote side.
            ClipPaste.Unsupported -> toast(R.string.attach_unreadable)
            // Text only: a file in the clip is never read into the terminal as its contents.
            // When the user tapped an "Upload and paste" item, a swap to plain text must never inject text.
            ClipPaste.Text -> {
                if (expectedUpload) return
                Attachments.clipText(appContext, clip)?.takeIf { it.isNotEmpty() }?.let { pasteText(session, it) }
            }
        }
    }

    /** Types [text] into [session] as a paste (bracketed when the program asked for it), without Enter. */
    private fun pasteText(session: TerminalSession, text: String) {
        val emulator = session.emulator ?: return
        view?.mokePrepareForUserInput()
        emulator.paste(text)
    }

    internal fun tryPasteText(session: TerminalSession, text: String): Boolean {
        if (!session.tryPaste(text)) return false
        view?.mokePrepareForUserInput()
        return true
    }

    private fun toast(text: Int) {
        android.widget.Toast.makeText(appContext, appContext.localized(text), android.widget.Toast.LENGTH_SHORT).show()
    }

    /** 远端响铃（title/body 为 null）或 OSC 9 / 777 通知：交给 [TerminalAlerts] 决定是否提醒。 */
    var onAlert: ((title: String?, body: String?) -> Unit)? = null

    override fun onBell(session: TerminalSession) { onAlert?.invoke(null, null) }

    override fun onNotification(session: TerminalSession, title: String?, body: String?) { onAlert?.invoke(title, body) }
    override fun onColorsChanged(session: TerminalSession) {
        view?.invalidate()
    }
    override fun getTerminalCursorStyle(): Int = cursorStyle

    // ---------- TerminalViewClient ----------
    override fun onScale(scale: Float): Float {
        // TerminalView 传入的是累积缩放因子；超过阈值就调一档字号（±0.5sp，与设置页一致）并把因子复位为 1。
        if (scale < 0.9f || scale > 1.1f) {
            val v = view ?: return 1.0f
            val next = (if (scale > 1f) fontSizeSp + FONT_SIZE_STEP else fontSizeSp - FONT_SIZE_STEP)
                .coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)
            if (next != fontSizeSp) {
                fontSizeSp = next
                v.setTextSize(Math.round(next * appContext.resources.displayMetrics.density))
                onFontSizeSp?.invoke(next)  // 让 UI 持久化 + 弹缩放提示
            }
            return 1.0f
        }
        return scale
    }

    internal var onLinkTapped: ((ContentSelection) -> Unit)? = null
    /** A long press selected a link or path; its menu is shown by the page while the selection lasts. */
    internal var onEntitySelected: ((ContentSelection) -> Unit)? = null
    /** The selection stopped being that entity (handles moved): its menu goes away. */
    internal var onEntityReleased: ((ContentSelection) -> Unit)? = null
    internal var onContentAction: ((TextAction, ContentSelection, LinkChoice?) -> Unit)? = null
    internal var selectionSessionId: String? = null
    internal var canForwardLink: () -> Boolean = { false }
    internal var canPreviewPath: () -> Boolean = { false }
    /** Working directory the session can vouch for right now, or null. */
    internal var directoryEvidence: () -> TerminalDirectory? = { null }
    /** Whether a directory report names the machine this session connects to. */
    internal var directoryReportFromTarget: (OscDirectoryReport) -> Boolean = { false }
    private val reports = ArrayList<DirectoryAnchor>()
    private var reportsVersion = 0L

    /** Where output under a pane directory begins, and the invalidation and observation generation it came from. */
    private class PaneAnchor(val anchor: DirectoryAnchor, val invalidation: Long, val generation: Long)
    private val paneLock = Any()
    private var paneAnchor: PaneAnchor? = null
    /** No anchor is taken from an observation at or before this generation; the screen or page changed since. */
    private var paneReanchorAfter = 0L
    /** The engine sample in flight for one pane observation; republishing it waits for this one. */
    private var paneSampling: PaneSampling? = null
    private var publishedPaneKey: String? = null
    private var publishedPaneGeneration = 0L
    private var paneInvalidations = 0L
    private var panePublications = 0L
    private val panePublicationsState = MutableStateFlow(0L)
    /** Counts multiplexer state publications, so the page sees every revocation and every new observation. */
    internal val panePublished: StateFlow<Long> = panePublicationsState.asStateFlow()

    /**
     * Every multiplexer state as it is published, on any thread: [key] is the pane directory key the state can
     * vouch for, with the [generation] of the successful observation it comes from, or null when the state cannot
     * vouch (several panes, a mode, another program, no current pane). Any ineligible state or change of key
     * revokes the current anchor for good; re-publishing the same observation generation (for example when
     * toggling `refreshing` or updating routes) never counts as a newer observation.
     */
    internal fun notePanePublished(key: String?, generation: Long) = synchronized(paneLock) {
        val usable = key?.takeIf { generation > 0L }
        if (usable == null || usable != publishedPaneKey || generation < publishedPaneGeneration) {
            paneInvalidations++
            paneReanchorAfter = maxOf(paneReanchorAfter, publishedPaneGeneration)
        }
        publishedPaneKey = usable
        if (usable != null && generation >= publishedPaneGeneration) {
            publishedPaneGeneration = generation
        }
        panePublicationsState.value = ++panePublications
    }

    /**
     * The multiplexer's active pane directory as the page last saw it ([key] null when there is none). Output
     * below the cursor position when a directory is first seen, while the observation can vouch for the screen,
     * is taken to be written under it, until an observation invalidates it. Rebuilding an anchor after a screen
     * rebuild, leaving the page or an invalidating state requires a strictly newer observation [generation].
     */
    internal fun notePaneDirectory(key: String?, ready: Boolean, generation: Long) {
        val emulator = view?.mEmulator
        synchronized(paneLock) {
            val held = currentPaneAnchorLocked(emulator)
            // Seen again unchanged: output since the anchor stays under it.
            if (held != null && ready && key == held.anchor.key) return
            val eligible = key != null && ready && emulator != null &&
                key == publishedPaneKey && generation == publishedPaneGeneration && generation > paneReanchorAfter
            paneAnchor = if (eligible && emulator !is KernelScreen) {
                PaneAnchor(DirectoryAnchor.at(key, emulator!!), paneInvalidations, generation)
            } else {
                null
            }
            if (!eligible || emulator !is KernelScreen) return
            // The engine samples the cursor row with its basis; until then nothing is anchored.
            val invalidation = paneInvalidations
            val alternate = emulator.isAlternateBufferActive
            val screenEpoch = emulator.screenEpoch
            val history = emulator.screen.historyGeneration
            val mine = PaneSampling(key!!, generation, invalidation, alternate, screenEpoch, history)
            when (paneStep(paneSampling, mine)) {
                PaneStep.WAIT -> return
                PaneStep.SPENT -> {
                    // The screen changed while this observation was being sampled: only a newer one may anchor.
                    paneSampling = null
                    paneReanchorAfter = maxOf(paneReanchorAfter, generation)
                    return
                }
                PaneStep.START -> paneSampling = mine
            }
            emulator.gridAnchor { sample ->
                synchronized(paneLock) {
                    if (paneSampling !== mine) return@gridAnchor
                    paneSampling = null
                    if (sample == null || view?.mEmulator !== emulator || paneAnchor != null ||
                        key != publishedPaneKey || generation != publishedPaneGeneration ||
                        generation <= paneReanchorAfter || invalidation != paneInvalidations
                    ) return@gridAnchor
                    if (!DirectoryAnchor.sampleHolds(alternate, screenEpoch, history, sample, emulator)) {
                        // The screen changed under this observation: only a newer one may anchor.
                        paneReanchorAfter = maxOf(paneReanchorAfter, generation)
                        return@gridAnchor
                    }
                    paneAnchor = PaneAnchor(DirectoryAnchor.sampled(key, emulator, sample), invalidation, generation)
                }
            }
        }
    }

    /** The pane anchor while it holds; an invalidated anchor, or one from a rebuilt screen, is dropped for good. */
    private fun currentPaneAnchor(emulator: TerminalEngine?): PaneAnchor? = synchronized(paneLock) {
        currentPaneAnchorLocked(emulator)
    }

    private fun currentPaneAnchorLocked(emulator: TerminalEngine?): PaneAnchor? {
        val held = paneAnchor ?: return null
        if (held.invalidation == paneInvalidations && emulator != null && held.anchor.row(emulator) != null) return held
        paneAnchor = null
        // A resize or another screen: anchor again only from a strictly newer successful observation.
        if (held.invalidation == paneInvalidations) {
            paneReanchorAfter = maxOf(paneReanchorAfter, publishedPaneGeneration, held.generation)
        }
        return null
    }

    /** The page went away: directory anchors and cached evidence are rebuilt only from newer observations. */
    internal fun forgetPaneDirectory() {
        synchronized(paneLock) {
            paneAnchor = null
            paneSampling = null
            paneReanchorAfter = maxOf(paneReanchorAfter, publishedPaneGeneration)
        }
        evidenceCache = null
    }

    /** Whether the pane anchor a selection's evidence was measured from still holds. */
    internal fun anchorHolds(evidence: SelectionEvidence): Boolean =
        evidence.anchor != null && currentPaneAnchor(view?.mEmulator) === evidence.anchor

    /**
     * A seam for the pane's own logical lines (for example the multiplexer's joined capture of the visible pane).
     * Nothing supplies them yet, so rows are joined by wrap markers and inference only. When supplied and
     * matching the screen, they would confirm which rows continue each other.
     */
    internal var paneLines: () -> PaneLines? = { null }
    private val freeActions by lazy { freeSelectionActions() }

    private fun caps() = SelectionCaps(onContentAction != null, canForwardLink(), canPreviewPath())
    private var evidenceCache: Pair<List<Any?>, SelectionEvidence>? = null

    /** Recomputed when the screen content, the history position or generation, or a directory anchor changes. */
    private fun evidence(emulator: TerminalEngine?): SelectionEvidence {
        val source = directoryEvidence()
        val anchor = currentPaneAnchor(emulator)
        val key = listOf(emulator, emulator?.contentVersion, emulator?.screen?.historyShift,
            emulator?.screen?.historyGeneration, emulator?.screenEpoch, emulator?.isAlternateBufferActive,
            reportsVersion, anchor, source)
        evidenceCache?.let { (cached, value) -> if (cached == key) return value }
        val directories = when {
            emulator == null || source == null || !source.ready -> emptyList()
            source.pane -> anchor?.anchor?.takeIf { it.key == source.key }?.row(emulator)
                ?.let { listOf(DirectoryEvidence(source.path, it, Int.MAX_VALUE, true)) }.orEmpty()
            else -> reportedDirectories(emulator)
        }
        return SelectionEvidence(directories, paneLines(), source.takeIf { directories.isNotEmpty() },
            anchor.takeIf { source?.pane == true && directories.isNotEmpty() },
            (emulator as? KernelScreen)?.projectionBasis())
            .also { evidenceCache = key to it }
    }
    private fun sessionId(v: TerminalView) = selectionSessionId ?: engineId ?: v.currentSession?.mHandle

    private fun recheck(v: TerminalView, engine: TerminalEngine?, binding: Long): () -> SelectionEvidence? = {
        if (view !== v || v.bindingGeneration != binding || v.mEmulator !== engine) null else evidence(engine)
    }

    private fun selection(v: TerminalView, col: Int, row: Int): ContentSelection? {
        val emulator = v.mEmulator ?: return null
        val id = sessionId(v) ?: return null
        val capabilities = caps()
        val known = evidence(emulator)
        val hit = TerminalLinks.hit(emulator, col, row, id, v.bindingGeneration, capabilities, known,
            recheck(v, emulator, v.bindingGeneration)) ?: return null
        return ContentSelection(emulator, col, row, hit, capabilities, known)
    }

    internal fun current(link: ContentSelection): Boolean {
        val v = view ?: return false
        return link.refresh(v.mEmulator, sessionId(v), v.bindingGeneration, caps(), evidence(v.mEmulator),
            recheck(v, v.mEmulator, v.bindingGeneration))
    }

    /** Only index `0` (the primary recognized address displayed in the action card) may be executed. */
    internal fun performContentAction(action: TextAction, link: ContentSelection, choice: Int = 0) {
        if (choice != 0) return
        link.held?.let { held -> return heldAction(held, action, card = true) }
        if (!current(link)) return
        val target = link.hit.linkChoices.firstOrNull()
        if (link.hit.url != null && target == null) return
        if (action !in (target?.actions ?: link.hit.actions)) return
        link.consume()
        when (action) {
            TextAction.COPY_LINK -> setClipboard(target?.url)
            TextAction.COPY -> setClipboard(link.hit.copyText)
            else -> onContentAction?.invoke(action, link, target)
        }
    }

    /** Binds an "Upload and paste" menu label to the exact clipboard generation and description shown to the user. */
    internal data class PasteConsentToken(
        val generation: Long,
        val timestamp: Long,
        val label: String?,
        val mimeTypes: List<String>,
    )

    internal data class SelectionPasteState(
        val canPaste: Boolean,
        val announcesUpload: Boolean,
        val token: PasteConsentToken? = null,
    )

    internal fun selectionPasteState(mintConsentToken: Boolean = true): SelectionPasteState {
        val genBefore = clipGeneration.get()
        val desc = clipboard.primaryClipDescription
        val canPaste = desc != null || clipboard.hasPrimaryClip()
        val genAfter = clipGeneration.get()
        val announcesUpload = canPaste && canUploadAttachments() && Attachments.clipLooksLikeFiles(desc)
        val token = if (mintConsentToken && announcesUpload && clipListenerRegistered && desc != null && genBefore == genAfter) {
            PasteConsentToken(
                generation = genBefore,
                timestamp = desc.timestamp,
                label = desc.label?.toString(),
                mimeTypes = List(desc.mimeTypeCount) { desc.getMimeType(it) },
            )
        } else null
        return SelectionPasteState(canPaste = canPaste, announcesUpload = announcesUpload, token = token)
    }

    /**
     * Mints at most one [PasteConsentToken] for the lifetime of a single menu open cycle (and only if
     * the host window had focus when that menu opened). When [awaitPopupFocus] is true (for focusable
     * `DropdownMenu` popups), minting is deferred until the popup window first acquires focus while
     * keeping the clipboard generation pinned to menu open, so the normal Activity -> Popup focus
     * handoff does not self-revoke while any subsequent focus loss or clipboard mutation permanently
     * revokes upload consent.
     */
    internal class BoundPasteSession(
        private val controller: TerminalController,
        private val bound: Boolean,
        initiallyFocused: Boolean,
        private val awaitPopupFocus: Boolean = false,
    ) {
        private val openGeneration: Long = controller.clipGeneration.get()
        private var consentRevoked: Boolean = !bound || !initiallyFocused
        private var mintAttempted: Boolean = !bound || !initiallyFocused
        private var popupFocusObserved: Boolean = false
        private var hostLostFocusSinceOpen: Boolean = !initiallyFocused
        private var mintedToken: PasteConsentToken? = null

        init {
            if (!awaitPopupFocus && bound && initiallyFocused) {
                tryMintOnce()
            }
        }

        private fun tryMintOnce() {
            if (mintAttempted || consentRevoked) return
            mintAttempted = true
            if (controller.clipGeneration.get() != openGeneration) {
                consentRevoked = true
                return
            }
            val minted = controller.selectionPasteState(mintConsentToken = true).token
            if (minted != null && minted.generation == openGeneration) {
                mintedToken = minted
            } else {
                consentRevoked = true
            }
        }

        fun onPopupFocusChanged(focused: Boolean) {
            if (!awaitPopupFocus) {
                if (!focused) consentRevoked = true
                return
            }
            if (focused) {
                if (!popupFocusObserved) {
                    popupFocusObserved = true
                    tryMintOnce()
                }
            } else if (popupFocusObserved) {
                consentRevoked = true
            }
        }

        fun onHostFocusChanged(focused: Boolean) {
            if (!focused) {
                hostLostFocusSinceOpen = true
            } else if (hostLostFocusSinceOpen || (awaitPopupFocus && popupFocusObserved)) {
                consentRevoked = true
            }
        }

        fun revoke() {
            consentRevoked = true
        }

        fun activeToken(popupFocused: Boolean): PasteConsentToken? {
            if (!awaitPopupFocus) {
                if (!popupFocused) {
                    consentRevoked = true
                    return null
                }
            } else if (popupFocusObserved) {
                if (!popupFocused) {
                    consentRevoked = true
                    return null
                }
            } else if (popupFocused) {
                onPopupFocusChanged(true)
            } else {
                consentRevoked = true
                return null
            }
            if (!bound || consentRevoked) return null
            val token = mintedToken ?: return null
            if (token.generation != controller.clipGeneration.get()) {
                consentRevoked = true
                return null
            }
            return token
        }

        fun currentState(windowFocused: Boolean, clipVersion: Long): SelectionPasteState {
            if (!bound) return SelectionPasteState(canPaste = false, announcesUpload = false, token = null)
            if (awaitPopupFocus && !popupFocusObserved) {
                if (clipVersion != openGeneration) {
                    consentRevoked = true
                }
                return controller.selectionPasteState(mintConsentToken = false)
            }
            if (!windowFocused) {
                consentRevoked = true
            }
            val token = mintedToken
            if (!consentRevoked && token != null && token.generation == clipVersion) {
                val live = controller.selectionPasteState(mintConsentToken = false)
                if (live.announcesUpload) {
                    return SelectionPasteState(canPaste = live.canPaste, announcesUpload = true, token = token)
                }
                consentRevoked = true
                return live
            }
            consentRevoked = true
            return controller.selectionPasteState(mintConsentToken = false)
        }
    }

    internal fun createBoundPasteSession(
        bound: Boolean,
        initiallyFocused: Boolean = true,
        awaitPopupFocus: Boolean = false,
    ): BoundPasteSession = BoundPasteSession(
        this,
        bound = bound,
        initiallyFocused = initiallyFocused,
        awaitPopupFocus = awaitPopupFocus,
    )

    /** Pastes from an interactive menu item bound to [session], [expectedUpload], and [token]. */
    internal fun pasteFromMenu(
        session: TerminalSession?,
        expectedUpload: Boolean,
        token: PasteConsentToken? = null,
    ) {
        val v = view ?: return
        if (v.currentSession !== session) return
        paste(session, expectedUpload = expectedUpload, token = token)
    }


    /** Synchronizes the highlighted per-row spans and selection handles for the primary recognized target (`choice == 0`). */
    internal fun updateEntitySelection(link: ContentSelection, choice: Int) {
        if (choice != 0 || link.held != null) return
        val v = view ?: return
        if (!current(link)) return
        val target = link.hit.linkChoices.firstOrNull()
        val spans = target?.spans ?: link.hit.spans
        val first = spans.firstOrNull() ?: return
        val last = spans.lastOrNull() ?: return
        v.updateEntitySelection(
            first.row,
            first.startCol,
            last.row,
            (last.endCol - 1).coerceAtLeast(last.startCol),
            spans.toRowSpans(),
            link.hit.copyText,
        )
    }

    override fun onSingleTapUp(e: MotionEvent?) {
        val v = view ?: return
        val link = if (e != null && v.isGridTouch(e)) {
            val point = v.getColumnAndRow(e, true)
            val screen = v.mEmulator as? KernelScreen
            if (screen != null) {
                if (!press(v, screen, e, hold = false)) showKeyboard()
                return
            }
            selection(v, point[0], point[1])
        } else null
        // A tap on a link only ever shows its menu; it never raises the keyboard.
        if (link?.hit?.url != null) onLinkTapped?.invoke(link) else showKeyboard()
    }

    override fun onMouseTap(e: MotionEvent?) { showKeyboard() }

    override fun selectText(view: TerminalView, column: Int, row: Int): SelectionContent =
        selectionContent(view, column, row, selection(view, column, row), null)

    /** The selection menu for a local selection, or for an engine-held one when [held] is set. */
    private fun selectionContent(view: TerminalView, column: Int, row: Int, selected: ContentSelection?,
                                 held: HeldSelection?): SelectionContent {
        val plain = selected == null && view.mEmulator is KernelScreen
        val binding = view.bindingGeneration
        val hit = selected?.hit
        val first = hit?.spans?.firstOrNull()
        val last = hit?.spans?.lastOrNull()
        val session = view.currentSession
        val entity = hit?.takeUnless { it.entity == TextEntity.TEXT }
        val entityMenu = selected != null && entity != null && onEntitySelected != null
        // Only plain-text selections can offer Paste; entity hits avoid reading clipboard description or minting tokens.
        val pasteSession = if (!entityMenu && selected != null && TextAction.PASTE in selected.hit.actions) {
            createBoundPasteSession(bound = true, initiallyFocused = view.hasWindowFocus())
        } else {
            null
        }
        var focusListenerRegistered = false
        val focusListener = pasteSession?.let { boundPaste ->
            ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                if (!focused) boundPaste.revoke()
            }
        }
        if (focusListener != null && view.viewTreeObserver.isAlive) {
            view.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
            focusListenerRegistered = true
        }
        fun detachFocusListener() {
            if (focusListenerRegistered && focusListener != null) {
                focusListenerRegistered = false
                if (view.viewTreeObserver.isAlive) {
                    view.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
                }
            }
        }
        val staticItems = mapOf(
            TextAction.PREVIEW to R.string.viewer_mode_preview,
            TextAction.OPEN to R.string.link_open,
            TextAction.FORWARD_OPEN to R.string.link_forward_open,
            TextAction.COPY_LINK to R.string.link_copy,
            TextAction.COPY to R.string.copy_text,
        ).mapValues { (action, titleRes) ->
            SelectionContent.Item(
                action.ordinal + 1,
                view.context.getString(titleRes),
                false,
                action == TextAction.COPY,
            )
        }
        fun itemFor(action: TextAction): SelectionContent.Item {
            if (action != TextAction.PASTE) return staticItems.getValue(action)
            val pasteState = pasteSession?.currentState(
                windowFocused = view.hasWindowFocus(),
                clipVersion = clipboardVersion.value,
            ) ?: selectionPasteState(mintConsentToken = false)
            val itemId = if (pasteState.announcesUpload) ITEM_PASTE_UPLOAD else ITEM_PASTE_PLAIN
            val titleRes = if (pasteState.announcesUpload) R.string.attach_paste_upload else R.string.paste_text
            return SelectionContent.Item(
                itemId,
                view.context.getString(titleRes),
                true,
                false,
            )
        }
        if (entityMenu && held == null) onEntitySelected?.invoke(selected)
        val entitySpans = if (held != null) null else entity?.spans?.toRowSpans()
        var handleMoved = false
        return object : SelectionContent(
            first?.row ?: row,
            first?.startCol ?: column,
            last?.row ?: row,
            last?.endCol?.minus(1)?.coerceAtLeast(last.startCol) ?: column,
            entity?.copyText,
        ) {
            override fun hostShowsActions() = entityMenu
            override fun rowSpans() = entitySpans
            override fun isCurrent() = if (held != null) {
                !held.ended && this@TerminalController.view === view && view.bindingGeneration == binding &&
                    !held.screen.lost(held.held)
            } else if (plain) {
                this@TerminalController.view === view && view.currentSession === session && view.bindingGeneration == binding
            } else selected != null && current(selected)
            override fun onFreeSelection() {
                handleMoved = true
                detachFocusListener()
                pasteSession?.revoke()
                if (entityMenu) onEntityReleased?.invoke(selected)
            }

            override fun onDismiss() {
                detachFocusListener()
                if (held != null) end(held, release = true)
            }

            override fun onHandleDragged(start: Boolean, x: Float, y: Float, scrolled: Boolean) {
                if (held != null) drag(held, start, x, y, scrolled)
            }

            private val menu = held?.let { owner ->
                HeldMenu(
                    allowed = { free ->
                        if (this@TerminalController.view === view && view.currentSession === session) allowedActions(free)
                        else emptyList()
                    },
                    close = { if (view.isSelectingText) view.dismissTextSelectionMode() },
                    paste = { upload ->
                        val token = if (upload) pasteSession?.activeToken(view.hasWindowFocus()) else null
                        Runnable { paste(session, expectedUpload = upload, token = token) }
                    },
                    act = { action -> heldAction(owner, action, card = false) },
                )
            }

            override fun click(id: Int, free: Boolean): Boolean {
                menu?.click(id, free) ?: return false
                return true
            }

            private fun allowedActions(free: Boolean): List<TextAction> = when {
                free || handleMoved || plain -> freeActions
                selected == null -> emptyList()
                held != null && !isCurrent() -> emptyList()
                held == null && !current(selected) -> emptyList()
                entityMenu -> emptyList()
                selected.hit.url != null && selected.hit.mayBeCut ->
                    selected.hit.actions.filter { it == TextAction.COPY_LINK || it == TextAction.COPY }
                else -> selected.hit.actions
            }

            override fun actions(free: Boolean): List<SelectionContent.Item> =
                allowedActions(free).map(::itemFor)

            override fun perform(id: Int, free: Boolean, selectedText: String) {
                if (this@TerminalController.view !== view || view.currentSession !== session) return
                val allowed = allowedActions(free)
                if (id == ITEM_PASTE_PLAIN || id == ITEM_PASTE_UPLOAD) {
                    if (TextAction.PASTE !in allowed) return
                    val expectedUpload = id == ITEM_PASTE_UPLOAD
                    paste(
                        session,
                        expectedUpload = expectedUpload,
                        token = if (expectedUpload) pasteSession?.activeToken(view.hasWindowFocus()) else null,
                    )
                    return
                }
                val action = TextAction.entries.getOrNull(id - 1) ?: return
                if (action !in allowed || action == TextAction.PASTE) return
                if (held != null) return heldAction(held, action, card = false)
                when (action) {
                    TextAction.COPY -> setClipboard(selectedText)
                    TextAction.COPY_LINK -> if (selected != null) {
                        performContentAction(TextAction.COPY_LINK, selected, choice = 0)
                    }
                    else -> if (selected != null) {
                        if (selected.hit.url != null && selected.hit.mayBeCut) return
                        performContentAction(action, selected, choice = 0)
                    }
                }
            }
        }
    }

    /** 请求显示软键盘前的门控；返回 false 时本次请求不再继续。 */
    var onKeyboardRequest: (() -> Boolean)? = null

    /** 聚焦终端并弹出软键盘（点击终端 / 工具栏键盘键调用）。用自身 [view]，故会话跨页重建 View 也不失效。 */
    fun showKeyboard() {
        if (onKeyboardRequest?.invoke() == false) return
        val v = view ?: return
        v.requestFocus()
        val imm = v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(v, 0)
    }
    /** 跳回最新输出：翻到历史深处后不必反复滑动，也不必靠"随便敲个键"（那会真的发字节给远端）。 */
    fun scrollToBottom() {
        view?.mokeScrollToBottom()
    }

    /**
     * 键盘模式变更后重新协商输入连接：不 restart 的话输入法仍按旧 EditorInfo 工作，
     * 要退出会话再进来才生效。
     */
    fun restartInput() {
        val v = view ?: return
        val imm = v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.restartInput(v)
    }

    override fun shouldBackButtonBeMappedToEscape(): Boolean = false
    /** 仅「字符模式」上报密码变体 inputType（逐字符、不学习不纠错）。 */
    override fun shouldEnforceCharBasedInput(): Boolean = keyboardMode == KeyboardMode.SECURE
    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
    /**
     * 「输入法优先」模式下故意上报 false —— 上游据此把 inputType 设为普通文本框
     * （`TYPE_CLASS_TEXT`），中文候选词/联想才可用。该回调在 vendored 层只被
     * `onCreateInputConnection` 读取一处，无其它副作用。
     */
    override fun isTerminalViewSelected(): Boolean = keyboardMode != KeyboardMode.IME
    /** 终端文本选区开启/结束时通知界面，确保 Android 16+ 预测性返回手势优先取消选区而不直接退出会话。 */
    var onCopyModeChanged: ((Boolean) -> Unit)? = null

    override fun copyModeChanged(copyMode: Boolean) {
        onCopyModeChanged?.invoke(copyMode)
    }
    override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?): Boolean {
        // 退格、回车、方向这类键由引擎直接编码，不经过 onCodePoint，一次性修饰就不会被用掉：
        // 按了 Ctrl 再退格，Ctrl 会一直亮着、作用到下一个字上。TerminalView 在本方法返回后同步读取修饰，
        // 所以复位要排到这次按键处理完之后。
        if (e != null && !e.isSystem && !KeyEvent.isModifierKey(keyCode) &&
            ((ctrlActive && !ctrlLocked) || (altActive && !altLocked))
        ) {
            view?.post { consumeOnceModifiers() }
        }
        return false
    }
    override fun onKeyUp(keyCode: Int, e: KeyEvent?): Boolean = false
    override fun onLongPress(event: MotionEvent?): Boolean {
        val v = view ?: return false
        val screen = v.mEmulator as? KernelScreen ?: return false
        if (event == null || v.isSelectingText) return false
        // The engine holds the selection; a press that cannot be sent yet selects nothing.
        press(v, screen, event, hold = true)
        return true
    }

    /** Where a card for an engine-held selection should sit, from the frame last drawn. */
    internal data class HeldPlacement(val selection: ContentSelection, val anchorsTop: Boolean)
    /** Whether a card for spans drawn below a frame's first row, of so many rows, goes to the top. */
    internal var cardAnchorsTop: (List<com.briqt.moke.core.uniffi.GridSpan>, Int, Int) -> Boolean = { _, _, _ -> false }
    private val heldPlacementState = MutableStateFlow<HeldPlacement?>(null)
    internal val heldPlacement: StateFlow<HeldPlacement?> = heldPlacementState.asStateFlow()

    /** Engine-held selections still shown by a card, handles, or about to be. */
    private val helds = mutableListOf<HeldSelection>()
    /** The one shown, or about to be shown, with handles. */
    private var handles: HeldSelection? = null
    /** Called after the selection ended, for its card to close. */
    internal var onHeldEnded: ((ContentSelection) -> Unit)? = null

    /** A card for [link] closed: the selection ends with it unless a drag made it a plain range with handles. */
    internal fun cardClosed(link: ContentSelection) {
        val held = link.held ?: return
        if (!held.free) end(held, release = true)
    }

    /** A cell of the frame on screen, in that frame's own rows and columns. */
    private fun cell(v: TerminalView, frame: DrawSource, x: Float, y: Float): IntArray = intArrayOf(
        v.frameRowAt(frame, y).coerceIn(frame.firstRow(), frame.firstRow() + frame.rowCount() - 1),
        v.getCursorX(x).coerceIn(0, frame.columns() - 1),
    )

    /** Sends a tap or long press on the drawn frame. False if nothing was sent. */
    private fun press(v: TerminalView, screen: KernelScreen, e: MotionEvent, hold: Boolean): Boolean {
        val frame = screen.drawn ?: return false
        val (row, col) = cell(v, frame, e.x, e.y)
        val binding = v.bindingGeneration
        val capabilities = caps()
        val known = evidence(screen)
        return screen.press(row, col, hold, capabilities, known) { result ->
            if (view !== v || v.mEmulator !== screen || v.bindingGeneration != binding) return@press
            val selected = result as? VtPress.Selected
            val held = screen.held?.takeIf { selected != null && it.id == selected.held.id }
            val link = selected?.hit?.takeIf { held != null }?.let { ContentSelection(screen, col, row, it, capabilities, known) }
            val shown = held?.let { HeldSelection(v, screen, it, link, hold) }
            if (shown != null) {
                link?.held = shown
                helds += shown
                screen.onHeldFrame = ::heldFrames
            }
            if (!hold) {
                if (shown != null && link?.hit?.url != null && onLinkTapped != null) {
                    onLinkTapped?.invoke(link)
                } else {
                    shown?.let { end(it, release = true) }
                    showKeyboard()
                }
                return@press
            }
            if (shown == null) return@press
            if (v.isSelectingText) return@press end(shown, release = true)
            handles?.let { end(it, release = false) }
            handles = shown
            // The entity card may appear now; its actions wait for a drawn frame with this selection.
            val entity = link?.takeUnless { it.hit.entity == TextEntity.TEXT }
            if (entity != null && onEntitySelected != null) onEntitySelected?.invoke(entity)
        }
    }

    /** After each drawn frame: end what is gone, place cards, start and move handles. */
    private fun heldFrames() {
        for (held in helds.toList()) {
            if (held.ended) continue
            val v = held.view
            val screen = held.screen
            if (view !== v || v.mEmulator !== screen || v.bindingGeneration != held.binding || screen.lost(held.held)) {
                end(held, release = true)
                continue
            }
            val frame = screen.drawnRecord(held.held) ?: continue
            held.link?.let { link ->
                val ends = listOf(
                    com.briqt.moke.core.uniffi.GridSpan(frame.selectionStartRow(), frame.selectionStartColumn(), frame.selectionStartColumn() + 1),
                    com.briqt.moke.core.uniffi.GridSpan(frame.selectionEndRow(), frame.selectionEndColumn(), frame.selectionEndColumn() + 1),
                )
                val placement = HeldPlacement(link, cardAnchorsTop(ends, frame.firstRow(), frame.terminalRows()))
                if (heldPlacementState.value != placement) heldPlacementState.value = placement
            }
            if (!held.hold || handles !== held) continue
            val content = held.content
            if (content == null) {
                if (!held.starting && frame.selectionRevision() == held.held.revision) {
                    held.starting = true
                    v.post { startHandles(held) }
                }
                continue
            }
            v.updateHeldSelection(frame, frame.selectionStartRow(), frame.selectionStartColumn(),
                frame.selectionEndRow(), frame.selectionEndColumn())
            // Becoming a plain range may start a toolbar and close the entity card: not during a draw.
            if (frame.selectionKind() == 1 && !held.free) {
                held.free = true
                v.post { if (!held.ended && handles === held) v.freeHeldSelection() }
            }
            // The viewport moved under a handle: report it again once a frame is drawn at the viewport it moved to.
            val target = held.dragTarget
            val again = held.dragAgain
            if (target != null && again != null && dragTargetDrawn(target.first, target.second, frame.firstRow(), frame.fraction())) {
                held.dragTarget = null
                held.dragAgain = null
                drag(held, again.first, again.second, again.third, scrolled = false)
            }
        }
    }

    /** Shows handles once the drawn frame carries the selection, outside the draw that found it. */
    private fun startHandles(held: HeldSelection) {
        held.starting = false
        val v = held.view
        val screen = held.screen
        if (held.ended || handles !== held || view !== v) return
        if (v.bindingGeneration != held.binding || screen.lost(held.held) || v.isSelectingText) {
            return end(held, release = true)
        }
        val frame = screen.drawnRecord(held.held)?.takeIf { it.selectionRevision() == held.held.revision } ?: return
        val content = selectionContent(v, frame.selectionStartColumn(), frame.selectionStartRow(), held.link, held)
        held.content = content
        v.startHeldSelection(content, frame, frame.selectionStartRow(), frame.selectionStartColumn(),
            frame.selectionEndRow(), frame.selectionEndColumn())
        if (!v.isSelectingText) end(held, release = true)
    }

    private fun drag(held: HeldSelection, start: Boolean, x: Float, y: Float, scrolled: Boolean) {
        val v = held.view
        val screen = held.screen
        if (held.ended || view !== v || v.bindingGeneration != held.binding) return
        val frame = screen.drawn ?: return
        val (r, c) = cell(v, frame, x, y)
        screen.drag(start, r, c)
        // While a scrolled viewport is still to be drawn, keep the latest touch to report there.
        if (scrolled) held.dragTarget = v.topRow to v.viewportFraction()
        held.dragAgain = if (held.dragTarget != null) Triple(start, x, y) else null
    }

    /**
     * Ends [held] once, from whichever path: its own action ([release] false, already cleared), the user or a lost
     * selection. Any copy or action in flight is disowned and the parts still shown close.
     */
    private fun end(held: HeldSelection, release: Boolean) {
        if (held.ended) return
        held.ended = true
        held.operation = null
        helds.remove(held)
        if (handles === held) handles = null
        if (helds.isEmpty() && held.screen.onHeldFrame == ::heldFrames) held.screen.onHeldFrame = null
        if (heldPlacementState.value?.selection?.held === held) heldPlacementState.value = null
        if (release) held.screen.release(held.held)
        val v = held.view
        if (held.content != null && v.isSelectingText && v.heldSelectionContent() === held.content) {
            v.dismissTextSelectionMode()
        }
        held.link?.let { onHeldEnded?.invoke(it) }
    }

    /**
     * Copy or act on an engine-held selection: read from the engine first, then act and clear only if the result
     * still belongs to this selection and no other gesture came in between. Ranges copy their cells; hits copy
     * or act on the same hit recognized again.
     */
    private fun heldAction(held: HeldSelection, action: TextAction, card: Boolean) {
        val v = held.view
        val screen = held.screen
        if (held.ended || held.operation != null) return
        if (view !== v || v.mEmulator !== screen || v.bindingGeneration != held.binding) return
        val route = heldRoute(card, action, screen.drawnRecord(held.held)?.selectionKind() ?: 0, held.free)
        if (route == HeldRoute.NONE) return
        val known = evidence(screen)
        val copying = action == TextAction.COPY || action == TextAction.COPY_LINK
        val operation = Any()
        fun owned(current: Boolean): Boolean {
            if (held.operation !== operation) return false
            held.operation = null
            return current && !held.ended && view === v && v.bindingGeneration == held.binding
        }
        fun finish() {
            screen.release(held.held)
            end(held, release = false)
        }
        val started = if (route == HeldRoute.RANGE) {
            screen.copyRange(held.held) { result, current ->
                if (!owned(current)) return@copyRange
                when {
                    result is VtCopy.Text -> { setClipboard(result.text); finish() }
                    result is VtCopy.Rejected && result.reason == VtReject.SUPERSEDED -> Unit
                    else -> { setClipboard(null); finish() }
                }
            }
        } else {
            screen.actOn(held.held, caps(), known) { result, current ->
                if (!owned(current)) return@actOn
                if (result is VtAct.Rejected && result.reason == VtReject.SUPERSEDED) return@actOn
                val hit = (result as? VtAct.Hit)?.hit
                val target = hit?.linkChoices?.firstOrNull()
                val allowed = hit != null && (hit.url == null || target != null) &&
                    action in (target?.actions ?: hit.actions)
                when {
                    !allowed -> if (copying) setClipboard(null)
                    action == TextAction.COPY -> setClipboard(hit!!.copyText)
                    action == TextAction.COPY_LINK -> setClipboard(target?.url)
                    else -> onContentAction?.invoke(action, ContentSelection(screen, 0, 0, hit!!, caps(), known), target)
                }
                finish()
            }
        }
        if (started) held.operation = operation
    }
    override fun readControlKey(): Boolean = ctrlActive
    override fun readAltKey(): Boolean = altActive
    override fun readShiftKey(): Boolean = false
    override fun readFnKey(): Boolean = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean {
        // one-shot 粘滞修饰：本次按键的 ctrl/alt 已在 TerminalView 内读入本地变量并会照常应用，
        // 这里把吸附状态复位（下次按键不再带修饰）并通知 UI 熄灭高亮。返回 false 不拦截本次输入。
        // 锁定态不复位——那正是"按住不放"的语义。
        consumeOnceModifiers()
        return false
    }

    private fun consumeOnceModifiers() {
        val consumable = (ctrlActive && !ctrlLocked) || (altActive && !altLocked)
        if (consumable) {
            if (!ctrlLocked) ctrlActive = false
            if (!altLocked) altActive = false
            onModifiersConsumed?.invoke()
        }
    }
    override fun onEmulatorSet() { view?.setTerminalCursorBlinkerState(cursorBlink, false) }

    // ---------- 日志（两个接口共用同签名，单实现即可）----------
    override fun logError(tag: String?, message: String?) { Log.e(tag ?: TAG, message ?: "") }
    override fun logWarn(tag: String?, message: String?) { Log.w(tag ?: TAG, message ?: "") }
    override fun logInfo(tag: String?, message: String?) { Log.i(tag ?: TAG, message ?: "") }
    override fun logDebug(tag: String?, message: String?) { Log.d(tag ?: TAG, message ?: "") }
    override fun logVerbose(tag: String?, message: String?) { Log.v(tag ?: TAG, message ?: "") }
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) { Log.e(tag ?: TAG, message ?: "", e) }
    override fun logStackTrace(tag: String?, e: Exception?) { Log.e(tag ?: TAG, "", e) }

    companion object {
        internal val ITEM_PASTE_PLAIN: Int = TextAction.PASTE.ordinal + 1
        internal val ITEM_PASTE_UPLOAD: Int = TextAction.entries.size + 1
        private const val TAG = "moke"
        /** Directory reports kept for the rows on screen and in scrollback. */
        private const val MAX_REPORTS = 512
        // 与 SettingsStore 的字号范围/默认保持一致（避免耦合，此处复述常量）。
        const val DEFAULT_FONT_SIZE_SP = 11.5f
        const val FONT_SIZE_STEP = 0.5f
        const val MIN_FONT_SIZE_SP = 8f
        const val MAX_FONT_SIZE_SP = 24f
    }
}

/** A selection the engine holds for one press, and what shows it: a card, handles, or both. */
internal class HeldSelection(
    val view: TerminalView,
    val screen: KernelScreen,
    val held: KernelScreen.Held,
    /** The recognized hit, for cards and for acting on it. */
    val link: ContentSelection?,
    /** A long press, shown with handles. */
    val hold: Boolean,
) {
    val binding = view.bindingGeneration
    /** Handles and toolbar, once a drawn frame carried the selection. */
    var content: SelectionContent? = null
    var starting = false
    /** A drag made it a plain range; its entity card closed without ending it. */
    var free = false
    /** The copy or action in flight. Replaced or cleared, its result is not used. */
    var operation: Any? = null
    var ended = false
    /** The viewport a handle scrolled to, not yet drawn, and the latest touch to report once it is. */
    var dragTarget: Pair<Int, Float>? = null
    var dragAgain: Triple<Boolean, Float, Float>? = null
}

/** Where a copy or action on an engine-held selection goes. */
internal enum class HeldRoute { NONE, RANGE, HIT }

/**
 * The route for [action] from an entity or link card ([card]) or from the selection toolbar, given the selection
 * kind drawn now (0 none, 1 range) and whether a drag made it a range ([free]). A card acts only on its own hit, so
 * once the selection is a range it does nothing; only the toolbar copies a range.
 */
internal fun heldRoute(card: Boolean, action: TextAction, drawnKind: Int, free: Boolean): HeldRoute = when {
    drawnKind == 0 -> HeldRoute.NONE
    card -> if (free || drawnKind == 1) HeldRoute.NONE else HeldRoute.HIT
    action == TextAction.COPY && drawnKind == 1 -> HeldRoute.RANGE
    else -> HeldRoute.HIT
}

/** Whether a frame drawn at ([frameFirstRow], [frameFraction]) shows the viewport ([top], [fraction]) a handle moved to. */
internal fun dragTargetDrawn(top: Int, fraction: Float, frameFirstRow: Int, frameFraction: Float): Boolean {
    val wanted = if (top == 0) 0 else (fraction * 65536).toInt().coerceIn(0, 65535)
    return frameFirstRow == top && Math.round(frameFraction * 65536) == wanted
}

/**
 * The menu of an engine-held selection. A click checks its item while the selection still stands; a paste then
 * closes the selection and runs as approved, while copies and actions close it themselves once they finish.
 */
internal class HeldMenu(
    private val allowed: (free: Boolean) -> List<TextAction>,
    private val close: () -> Unit,
    private val paste: (upload: Boolean) -> Runnable,
    private val act: (TextAction) -> Unit,
) {
    fun click(id: Int, free: Boolean) {
        val actions = allowed(free)
        if (id == TerminalController.ITEM_PASTE_PLAIN || id == TerminalController.ITEM_PASTE_UPLOAD) {
            val approved = if (TextAction.PASTE in actions) paste(id == TerminalController.ITEM_PASTE_UPLOAD) else null
            close()
            approved?.run()
            return
        }
        val action = TextAction.entries.getOrNull(id - 1) ?: return
        if (action != TextAction.PASTE && action in actions) act(action)
    }
}
