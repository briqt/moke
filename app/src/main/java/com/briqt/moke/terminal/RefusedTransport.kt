package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.Kernel
import com.briqt.moke.core.uniffi.LocalKind
import com.briqt.moke.core.uniffi.LocalOpen
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.TerminalText
import com.termux.terminal.TerminalSession

/**
 * 不能连的会话（跳板机或网络已删除、列表解不开…）：内核本地链路一启动就按「连接失败」报出原因，
 * 绝不退回直连。界面沿用连接失败的出路（编辑主机等）。内核不接纳时，同一句话以静态提示显示，出路不变。
 */
internal open class RefusedTransport(context: Context, reason: String) : KernelTerminal(context) {
    private val line = TerminalStatusText.connectFailed(context, reason)
    override val owner = KernelOwner()

    override fun text() = TerminalText("", line, emptyMap(), "", "", "", "", "", "")

    override suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed): Admission =
        kernel.openLocal(op, LocalOpen(seed.id, LocalKind.Refused, seed.text, seed.size, seed.cursor, seed.colors))

    override fun failed(session: TerminalSession, failure: Throwable) {
        screen.staticNotice(line)
        session.onProjectedEnd(-1)
    }
}
