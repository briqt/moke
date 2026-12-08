package com.briqt.moke.diag

import java.io.File
import java.io.FileOutputStream

/**
 * 独立进程崩溃页的防死循环熔断器（跨进程安全平文件实现）。
 *
 * 在 [WINDOW_MS]（10 秒）滑动窗口内连续发生 >= [MAX_CONSECUTIVE_CRASHES]（3 次）崩溃时触发熔断，
 * 不再拉起 `CrashActivity`，交由系统默认机制退出，防止陷入无限重启循环。
 */
class CrashLoopGuard(private val dir: File) {

    fun recordCrashAndShouldShowUi(nowMs: Long = System.currentTimeMillis()): Boolean {
        val guardFile = File(dir, GUARD_FILE)
        val (lastMs, prevCount) = readState(guardFile)
        val inWindow = lastMs > 0L && nowMs >= lastMs && (nowMs - lastMs) <= WINDOW_MS
        val nextCount = if (inWindow) prevCount + 1 else 1
        writeState(guardFile, nowMs, nextCount)
        return nextCount < MAX_CONSECUTIVE_CRASHES
    }

    /** 应用冷启动并稳定存活一段冷却时间后重置连崩计数。 */
    fun reset() {
        runCatching { File(dir, GUARD_FILE).delete() }
    }

    private fun readState(file: File): Pair<Long, Int> {
        if (!file.isFile) return 0L to 0
        return runCatching {
            val lines = file.readText(Charsets.UTF_8).trim().lines()
            val ts = lines.getOrNull(0)?.trim()?.toLong() ?: 0L
            val count = lines.getOrNull(1)?.trim()?.toInt() ?: 0
            ts to count.coerceAtLeast(0)
        }.getOrDefault(0L to 0)
    }

    private fun writeState(target: File, timestampMs: Long, count: Int) {
        runCatching {
            if (!dir.exists()) dir.mkdirs()
            val payload = "$timestampMs\n$count"
            val tmp = File(dir, ".${GUARD_FILE}.${System.nanoTime()}.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            if (!tmp.renameTo(target)) {
                target.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        const val WINDOW_MS = 10_000L
        const val MAX_CONSECUTIVE_CRASHES = 3
        const val STABLE_RESET_DELAY_MS = 10_000L
        private const val GUARD_FILE = "loop_guard.txt"
    }
}
