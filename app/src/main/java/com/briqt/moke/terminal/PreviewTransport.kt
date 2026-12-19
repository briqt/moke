package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.core.uniffi.Admission
import com.briqt.moke.core.uniffi.Kernel
import com.briqt.moke.core.uniffi.LocalKind
import com.briqt.moke.core.uniffi.LocalOpen
import com.briqt.moke.core.uniffi.OperationId
import com.briqt.moke.core.uniffi.TerminalText

/**
 * 外观预览：内核本地链路把一段紧凑样张（提示符 + ls 彩色输出 + 代码行 + 0-15 色带）当作链路输出画出，
 * 每次终端尺寸变化后按新尺寸重画，所以字号、字距、字体改变列数时色带常在、内容顶格。不发起连接，也不结束
 * （预览不显示"会话结束"）。样张用**基础 0-15 号色**与默认前/背景，换配色后对预览屏调 `resetPalette()` 即可。
 */
internal open class PreviewTransport(context: Context, private val sample: ByteArray = SAMPLE.toByteArray()) :
    KernelTerminal(context) {
    override val owner = KernelOwner()

    override fun text() = TerminalText("", "", emptyMap(), "", "", "", "", "", "")

    override suspend fun open(kernel: Kernel, op: OperationId, seed: KernelSeed): Admission =
        kernel.openLocal(op, LocalOpen(seed.id, LocalKind.Preview(sample), seed.text, seed.size, seed.cursor, seed.colors))

    companion object {
        private const val E = "\u001b"   // ESC

        // 样张 5 行（末行不换行，避免多占一行光标行）：像一次真实会话——
        // 提示符 + 命令 / ls 彩色输出 / 一行代码 / 两条 0-15 色带。
        internal val SAMPLE = buildString {
            append("${E}[3J${E}[2J${E}[H")   // 清回滚 + 清屏 + 光标归位（自包含，可反复重画）
            // 提示符 + 命令：加粗绿 user@host、加粗蓝路径（走 0-15 号，随配色变）
            append("${E}[1;32muser@moke${E}[0m:${E}[1;34m~/app${E}[0m\$ ls\r\n")
            // ls 彩色输出：蓝=目录、绿=可执行、普通文件、中文文件名（看回退字体）
            append("${E}[1;34msrc${E}[0m  README.md  ${E}[1;32mdeploy.sh${E}[0m  笔记.md\r\n")
            // 代码行：连字（>= !=）+ 关键字色 + 中文 + 易混字符（看字形/连字/对齐）
            append("${E}[35mif${E}[0m x >= 0 && x != n { }  你好 0O1lI\r\n")
            // 0-15 号色带（背景块），随配色即时变
            append(" ")
            for (i in 0..7) append("${E}[48;5;${i}m  ")
            append("${E}[0m\r\n ")
            for (i in 8..15) append("${E}[48;5;${i}m  ")
            append("${E}[0m")
        }
    }
}
