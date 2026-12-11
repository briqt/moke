package com.briqt.moke.diag

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.math.abs
import org.json.JSONObject

/** Immutable report bodies with independent monotonic upload and prompt markers. */
class CrashStorage(private val dir: File) {

    // Serialize publication and cleanup so an in-flight marker cannot be mistaken for an orphan.
    private fun <T> edit(block: () -> T): T = synchronized(processLock) {
        dir.mkdirs()
        RandomAccessFile(File(dir, ".reports.lock"), "rw").use { lockFile ->
            lockFile.channel.lock().use { block() }
        }
    }

    fun save(report: CrashReport): File? = runCatching {
        edit {
            val safeId = report.reportId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifBlank { CrashReport.newReportId() }
            val target = File(dir, "$REPORT_PREFIX${report.timestampMs.coerceAtLeast(0L)}_$safeId$REPORT_SUFFIX")
            if (!target.exists()) {
                if (report.uploaded) writeUploaded(target, report.uploadedId)
                if (report.prompted) writePrompted(target)
                writeAtomic(target, report.immutableDiskJson())
            }
            pruneOldReports()
            target
        }
    }.getOrNull()

    private fun sidecar(body: File, suffix: String) = File(dir, body.nameWithoutExtension + suffix)

    private fun readMarker(file: File): JSONObject? =
        if (file.isFile) runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() else null

    private fun readReport(file: File): CrashReport? {
        val base = runCatching { CrashReport.fromDiskJson(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        val upload = readMarker(sidecar(file, UPLOADED))?.takeIf { it.optBoolean("uploaded") }
        val uploaded = base.uploaded || upload != null
        val prompted = base.prompted || uploaded || readMarker(sidecar(file, PROMPTED))?.optBoolean("prompted") == true
        val uploadedId = sanitizeUploadedId(upload?.opt("uploadedId") as? String) ?: base.uploadedId
        return base.copy(uploaded = uploaded, uploadedId = uploadedId, prompted = prompted)
    }

    fun list(): List<CrashReport> = reportFiles().mapNotNull(::readReport)

    fun get(reportId: String): CrashReport? = findFileById(reportId)?.let(::readReport)

    private fun writeUploaded(body: File, uploadedId: String?) {
        val marker = JSONObject().put("uploaded", true)
        sanitizeUploadedId(uploadedId)?.let { marker.put("uploadedId", it) }
        writeAtomic(sidecar(body, UPLOADED), marker.toString())
    }

    private fun writePrompted(body: File) {
        writeAtomic(sidecar(body, PROMPTED), JSONObject().put("prompted", true).toString())
    }

    fun markUploaded(reportId: String, uploadedId: String? = null): CrashReport? = runCatching {
        edit {
            val body = findFileById(reportId) ?: return@edit null
            val current = readReport(body) ?: return@edit null
            val id = sanitizeUploadedId(uploadedId)
            writeUploaded(body, id ?: current.uploadedId)
            readReport(body)
        }
    }.getOrNull()

    fun markPrompted(reportId: String): CrashReport? = runCatching {
        edit {
            val body = findFileById(reportId) ?: return@edit null
            writePrompted(body)
            readReport(body)
        }
    }.getOrNull()

    fun clearAll(): Unit = runCatching {
        edit {
            dir.listFiles().orEmpty().filter { file ->
                file.name.startsWith(REPORT_PREFIX) &&
                    (file.name.endsWith(REPORT_SUFFIX) || isMarker(file)) ||
                    file.name.startsWith(".$REPORT_PREFIX") && file.name.endsWith(".tmp")
            }.forEach { it.delete() }
        }
    }.getOrDefault(Unit)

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
        reportFiles().drop(MAX_REPORTS).forEach { it.delete() }
        dir.listFiles().orEmpty().filter(::isMarker).forEach { marker ->
            if (!File(dir, marker.nameWithoutExtension + REPORT_SUFFIX).exists()) marker.delete()
        }
    }

    private fun isMarker(file: File): Boolean = file.name.startsWith(REPORT_PREFIX) &&
        (file.name.endsWith(UPLOADED) || file.name.endsWith(PROMPTED))

    private fun parseTimestamp(name: String): Long =
        name.removePrefix(REPORT_PREFIX).substringBefore('_').toLongOrNull() ?: 0L

    private fun writeAtomic(target: File, content: String) {
        val tmp = File(dir, ".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            tmp.delete()
        }
    }

    companion object {
        private val processLock = Any()
        private const val UPLOADED = ".uploaded"
        private const val PROMPTED = ".prompted"
        const val DIR_NAME = "crashes"
        const val MAX_REPORTS = 5
        private const val REPORT_PREFIX = "report_"
        private const val REPORT_SUFFIX = ".json"
        private const val EXIT_CURSOR_FILE = "exit_cursor.txt"
    }
}
