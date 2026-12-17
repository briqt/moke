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
)

/** Values already verified by the session backend. */
data class TmuxProjection(
    val pane: TmuxPaneSnapshot?,
    val canManage: Boolean,
    val canCreate: Boolean,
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
    private val projection: TmuxProjection? = null,
) {
    val currentBinding: TmuxBinding? get() = (presence as? TmuxPresence.Attached)?.binding
    /** No cached/unverified pane is current, even if a last binding is retained for reconnect. */
    val currentPane: TmuxPaneSnapshot? get() {
        if (targetChanged) return null
        projection?.let { return it.pane }
        val binding = currentBinding ?: return null
        val snapshot = snapshot?.takeIf { it.verified && it.scope == binding.scope && it.observation.server == binding.server }
            ?: return null
        if (snapshot.observation.owner != binding.owner ||
            !TmuxCoordinatorRules.confirmed(snapshot.observation, binding)) return null
        val client = snapshot.observation.clients.singleOrNull {
            it.identity == binding.client && it.sessionId == binding.session.id && it.sessionCreated == binding.session.created
        } ?: return null
        return client.pane?.let { TmuxPaneSnapshot(binding, snapshot.generation, it) }
    }
    /** Losing the original target does not discard a witnessed list on a still-live source. */
    val canManage: Boolean get() = projection?.canManage ?: (!busy && phase == TmuxPhase.READY &&
        snapshot?.verified == true && snapshot.observation.server?.witnessed == true &&
        (presence !is TmuxPresence.Ended || presence.remoteEnded))
    val canCreate: Boolean get() = projection?.canCreate ?: (!busy && !targetChanged && !restoreMissing && phase == TmuxPhase.READY &&
        snapshot?.verified == true && snapshot.observation.kind in setOf(TmuxProbeKind.READY, TmuxProbeKind.NO_SERVER) &&
        presence !is TmuxPresence.Ended)
}

object Tmux {
    private val LEGACY_LOGIN_COMMAND = Regex(
        """^\s*tmux\s+attach-session\s+-t\s+['"]?\$\d+['"]?\s*$"""
    )

    /**
     * 由连接名派生默认会话名（选择器预填）。tmux 的会话名不允许含 `:`（目标语法分隔符）与 `.`，
     * 空白也会给 `-t` 带来歧义，统一折叠成 `-`；全部不可用时回落 `moke`。
     */
    fun defaultSessionName(label: String): String =
        label.trim()
            .replace(Regex("""[^\p{L}\p{N}_-]+"""), "-")
            .trim('-')
            .take(32)
            .ifBlank { "moke" }

    /**
     * rc.1 曾把运行时 attach 命令误写回 Host.loginCommand。稳定数字 ID 由 tmux server 临时分配，
     * 跨 server 生命周期无效；只清理这一精确的旧版生成形态，不碰按名称或包含其它逻辑的用户命令。
     */
    fun isLegacyInjectedLoginCommand(command: String): Boolean =
        LEGACY_LOGIN_COMMAND.matches(command)
}
