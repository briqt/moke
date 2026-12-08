package com.briqt.moke.diag

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.util.concurrent.Executors

/**
 * 进程内白名单路由面包屑（仅记录固定 [Breadcrumb] 枚举，绝不记录主机名、路径或用户输入）。
 *
 * 仅在路由实际变化时，通过独立后台单线程写入 Android 11+ `ActivityManager.setProcessStateSummary()`
 * （<= 128 字节），避免在主线程触发同步 Binder IPC，同时让 Native 崩溃与 ANR 在下次启动也能还原崩溃前所在页面。
 */
object CrashBreadcrumbs {

    private const val MAX_ITEMS = 16
    private const val MAX_SUMMARY_BYTES = 128
    private val lock = Any()
    private val ring = ArrayDeque<String>(MAX_ITEMS)
    private val amsExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "moke-breadcrumbs").apply { isDaemon = true }
    }

    fun record(crumb: Breadcrumb, context: Context? = null) {
        val wire = crumb.wire
        var changed = false
        val snapshot = synchronized(lock) {
            if (ring.lastOrNull() != wire) {
                if (ring.size >= MAX_ITEMS) ring.removeFirst()
                ring.addLast(wire)
                changed = true
            }
            ring.toList()
        }
        if (changed && context != null) {
            val appCtx = context.applicationContext ?: context
            runCatching {
                amsExecutor.execute { pushProcessStateSummary(appCtx, snapshot) }
            }
        }
    }

    fun snapshot(): List<String> = synchronized(lock) { ring.toList() }

    internal fun clearForTest() = synchronized(lock) { ring.clear() }

    /** 从 `ApplicationExitInfo.processStateSummary` 字节流安全还原并做严格白名单过滤。 */
    fun decodeProcessStateSummary(bytes: ByteArray?): List<String> {
        if (bytes == null || bytes.isEmpty()) return emptyList()
        val raw = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        return CrashSanitizer.sanitizeBreadcrumbs(raw.split(','))
    }

    internal fun encodeProcessStateSummary(items: List<String>): ByteArray {
        val clean = CrashSanitizer.sanitizeBreadcrumbs(items)
        // 从最新往前装入，保证不超过 Android 128 字节硬限制
        val kept = ArrayDeque<String>()
        var bytes = 0
        for (item in clean.asReversed()) {
            val need = item.length + if (kept.isEmpty()) 0 else 1
            if (bytes + need > MAX_SUMMARY_BYTES) break
            kept.addFirst(item)
            bytes += need
        }
        return kept.joinToString(",").toByteArray(Charsets.UTF_8)
    }

    private fun pushProcessStateSummary(context: Context, items: List<String>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            am.setProcessStateSummary(encodeProcessStateSummary(items))
        }
    }
}
