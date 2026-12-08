package com.briqt.moke.diag

import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * 跨进程安全的崩溃记录本地存储（基于原子写 `.tmp` + `renameTo`，绝不依赖跨进程不安全的 `SharedPreferences`）。
 *
 * - 最多保留 [MAX_REPORTS] 条最新脱敏报告（环缓存自动淘汰最旧）；
 * - `exit_cursor.txt` 独立保存，清空崩溃记录时不会重置游标（避免历史系统退出记录被重复捞回）。
 */
class CrashStorage(private val dir: File) {

    fun save(report: CrashReport): File? = runCatching {
        if (!dir.exists()) dir.mkdirs()
        val safeId = report.reportId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifBlank { CrashReport.newReportId() }
        val fileName = "$REPORT_PREFIX${report.timestampMs.coerceAtLeast(0L)}_$safeId$REPORT_SUFFIX"
        val target = File(dir, fileName)
        writeAtomic(target, report.toDiskJson())
        pruneOldReports()
        target
    }.getOrNull()

    fun list(): List<CrashReport> {
        val files = reportFiles()
        return files.mapNotNull { file ->
            runCatching { CrashReport.fromDiskJson(file.readText(Charsets.UTF_8)) }.getOrNull()
        }.sortedByDescending { it.timestampMs }
    }

    fun get(reportId: String): CrashReport? =
        findFileById(reportId)?.let { file ->
            runCatching { CrashReport.fromDiskJson(file.readText(Charsets.UTF_8)) }.getOrNull()
        }

    fun markUploaded(reportId: String, uploadedId: String? = null): CrashReport? = updateById(reportId) { cur ->
        val safeUploadedId = uploadedId
            ?.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
            ?.take(64)
            ?.ifBlank { null }
        cur.copy(uploaded = true, uploadedId = safeUploadedId ?: cur.uploadedId, prompted = true)
    }

    fun markPrompted(reportId: String): CrashReport? = updateById(reportId) { it.copy(prompted = true) }

    fun clearAll() {
        reportFiles().forEach { try { it.delete() } catch (_: Throwable) {} }
    }

    fun hasRecentUncaughtNear(timestampMs: Long, windowMs: Long = 5_000L): Boolean =
        list().any { report ->
            (report.kind == CrashKind.UNCAUGHT || report.kind == CrashKind.OOM) &&
                abs(report.timestampMs - timestampMs) <= windowMs
        }

    fun readExitCursor(): Long {
        val file = File(dir, EXIT_CURSOR_FILE)
        if (!file.isFile) return 0L
        return runCatching { file.readText(Charsets.UTF_8).trim().toLong() }.getOrDefault(0L)
    }

    fun writeExitCursor(timestampMs: Long) {
        if (timestampMs <= 0L) return
        try {
            if (!dir.exists()) dir.mkdirs()
            writeAtomic(File(dir, EXIT_CURSOR_FILE), timestampMs.toString())
        } catch (_: Throwable) {
        }
    }

    private fun updateById(reportId: String, transform: (CrashReport) -> CrashReport): CrashReport? {
        val file = findFileById(reportId) ?: return null
        val current = runCatching { CrashReport.fromDiskJson(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        val updated = transform(current)
        return runCatching {
            writeAtomic(file, updated.toDiskJson())
            updated
        }.getOrNull()
    }

    private fun findFileById(reportId: String): File? {
        if (reportId.isBlank()) return null
        return reportFiles().firstOrNull { file ->
            val extracted = file.name.removePrefix(REPORT_PREFIX).substringAfter('_', "").removeSuffix(REPORT_SUFFIX)
            extracted == reportId
        }
    }

    private fun reportFiles(): List<File> =
        dir.listFiles { f -> f.isFile && f.name.startsWith(REPORT_PREFIX) && f.name.endsWith(REPORT_SUFFIX) }
            ?.sortedByDescending { parseTimestamp(it.name) }
            .orEmpty()

    private fun pruneOldReports() {
        val files = reportFiles()
        if (files.size <= MAX_REPORTS) return
        files.drop(MAX_REPORTS).forEach { try { it.delete() } catch (_: Throwable) {} }
    }

    private fun parseTimestamp(name: String): Long =
        name.removePrefix(REPORT_PREFIX).substringBefore('_').toLongOrNull() ?: 0L

    private fun writeAtomic(target: File, content: String) {
        val tmp = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
                try { out.fd.sync() } catch (_: Throwable) {}
            }
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (t: Throwable) {
            try { tmp.delete() } catch (_: Throwable) {}
            throw t
        }
    }

    companion object {
        const val DIR_NAME = "crashes"
        const val MAX_REPORTS = 5
        private const val REPORT_PREFIX = "report_"
        private const val REPORT_SUFFIX = ".json"
        private const val EXIT_CURSOR_FILE = "exit_cursor.txt"
    }
}
