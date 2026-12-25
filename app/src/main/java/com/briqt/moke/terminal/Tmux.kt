package com.briqt.moke.terminal

/**
 * 远端一个 tmux 会话（侧通道 list-sessions 解析所得）。
 * [id]（#{session_id} 如 $0）是当前 tmux server 生命周期内的精确句柄；[name] 是跨连接恢复身份。
 */
data class TmuxSession(
    val id: String,
    val name: String,
    val windows: Int,
    /** 当前附加到该会话的 tmux client 数。 */
    val clients: Int,
    val created: Long,   // epoch 秒
    /** What goes on in it, in the words of its program where it has any. Only to be shown. */
    val doing: String? = null,
)

enum class TmuxPhase {
    IDLE,
    CHECKING,
    READY,
    NOT_INSTALLED,
    ERROR,
}

/**
 * tmux 管理面板的完整状态。不能再用空列表同时表示「没探测、零会话、失败」：
 * 那会把真实错误伪装成“没有会话”，用户也无从重试。
 */
data class TmuxUiState(
    val phase: TmuxPhase = TmuxPhase.IDLE,
    val sessions: List<TmuxSession> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    val snapshot: TmuxSnapshot? = null,
    val presence: TmuxPresence = TmuxPresence.Pending,
    val lastBinding: TmuxBinding? = null,
    val restoreMissing: Boolean = false,
    val targetChanged: Boolean = false,
    val canStartNewConnection: Boolean = false,
    /** True only while an observation is in flight; separate from mutation/action busy. */
    val refreshing: Boolean = false,
    val currentPane: TmuxPaneSnapshot? = null,
    val canManage: Boolean = false,
    val canCreate: Boolean = false,
) {
    val currentBinding: TmuxBinding? get() = (presence as? TmuxPresence.Attached)?.binding

    /**
     * The same without what another read changes that found nothing new: that it is under way, and which one it was.
     * With no read to go by, nothing can be chosen from this.
     */
    internal fun settled() = copy(refreshing = false, snapshot = snapshot?.copy(generation = 0), currentPane = currentPane?.copy(generation = 0))
}

object Tmux {
    /**
     * 由连接名派生默认会话名（选择器预填）。tmux 的会话名不允许含 `:`（目标语法分隔符）与 `.`，
     * 空白也会给 `-t` 带来歧义，统一折叠成 `-`；全部不可用时回落 `moke-terminal`。
     */
    fun defaultSessionName(label: String): String =
        label.trim()
            .replace(Regex("""[^\p{L}\p{N}_-]+"""), "-")
            .trim('-')
            .take(32)
            .ifBlank { "moke-terminal" }
}
