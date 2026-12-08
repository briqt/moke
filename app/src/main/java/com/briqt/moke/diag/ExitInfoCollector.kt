package com.briqt.moke.diag

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.briqt.moke.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * Android 11+ (`minSdk 30`) 原生 `ApplicationExitInfo` 补盲采集器。
 *
 * 在主进程正常冷启动后的后台线程运行一次，按时间戳游标去重捞取系统记录的：
 * - `REASON_CRASH_NATIVE`（Rust / Go / mosh 原生崩溃，API 31+ 解析 Protobuf Tombstone）；
 * - `REASON_ANR`（无响应主线程栈，限额截断并脱敏）；
 * - `REASON_LOW_MEMORY`（LMK 杀后台与内存 PSS/RSS，静默归档不弹窗打扰）；
 * - `REASON_CRASH`（仅在 `UncaughtExceptionHandler` 未捕获落盘时兜底补录）。
 */
object ExitInfoCollector {

    private const val MAX_EXIT_RECORDS = 10
    private const val MAX_ANR_BYTES = 32 * 1024

    /** 返回本次新捞回且尚未提示用户的 `NATIVE_CRASH` / `ANR` 报告（按最新优先）。 */
    fun collect(context: Context): List<CrashReport> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val storage = CrashStorage(File(context.filesDir, CrashStorage.DIR_NAME))
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptyList()
        val exits = runCatching {
            am.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXIT_RECORDS)
        }.getOrNull().orEmpty()
        if (exits.isEmpty()) return emptyList()

        val cursor = storage.readExitCursor()
        var maxSeen = cursor
        val (appVersion, versionCode, lastUpdateTime) = readPackageMetadata(context)
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val osVersion = "${Build.VERSION.RELEASE ?: "?"} (API ${Build.VERSION.SDK_INT})"
        val deviceModel = listOf(Build.MANUFACTURER, Build.MODEL)
            .map { it.orEmpty().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" ")
        val newPromptable = mutableListOf<CrashReport>()

        // 按时间正序处理，确保环缓存顺序与游标单调递增
        for (exit in exits.sortedBy { it.timestamp }) {
            val ts = exit.timestamp
            if (ts <= cursor) continue
            if (ts > maxSeen) maxSeen = ts
            // 跳过独立的 :crash 救援进程本身退出记录
            if (exit.processName.endsWith(":crash")) continue
            // 跳过旧版 APK 留下的历史退出记录，避免把旧版本原生崩溃错误归因到新版本号
            if (lastUpdateTime > 0L && ts < lastUpdateTime) continue

            val report = convertExit(
                exit = exit,
                storage = storage,
                appVersion = appVersion,
                versionCode = versionCode,
                osVersion = osVersion,
                deviceModel = deviceModel,
                abi = abi,
            ) ?: continue

            storage.save(report)
            if (!report.prompted && (report.kind == CrashKind.NATIVE_CRASH || report.kind == CrashKind.ANR)) {
                newPromptable.add(report)
            }
        }

        if (maxSeen > cursor) {
            storage.writeExitCursor(maxSeen)
        }
        return newPromptable.sortedByDescending { it.timestampMs }
    }

    private fun convertExit(
        exit: ApplicationExitInfo,
        storage: CrashStorage,
        appVersion: String,
        versionCode: Long,
        osVersion: String,
        deviceModel: String,
        abi: String,
    ): CrashReport? {
        val (kind, reasonName, shouldPrompt) = when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> Triple(CrashKind.NATIVE_CRASH, "REASON_CRASH_NATIVE", true)
            ApplicationExitInfo.REASON_ANR -> Triple(CrashKind.ANR, "REASON_ANR", true)
            ApplicationExitInfo.REASON_LOW_MEMORY -> {
                // 仅记录用户可感知的前台/前台服务 LMK，忽略后台常规缓存回收，防止挤掉真实崩溃
                if (exit.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE) return null
                Triple(CrashKind.LMK, "REASON_LOW_MEMORY", false)
            }
            ApplicationExitInfo.REASON_CRASH -> {
                // 若主进程 UncaughtExceptionHandler 已在同一时间窗落盘，则去重不重复记录
                if (storage.hasRecentUncaughtNear(exit.timestamp)) return null
                Triple(CrashKind.UNCAUGHT, "REASON_CRASH", false)
            }
            else -> return null
        }

        val breadcrumbs = CrashBreadcrumbs.decodeProcessStateSummary(exit.processStateSummary)
        val rawDesc = exit.description.orEmpty()
        var summary: String
        var stackTrace: String

        when (kind) {
            CrashKind.NATIVE_CRASH -> {
                val parsed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { exit.traceInputStream?.use { TombstoneParser.parse(it) } }.getOrNull()
                } else null
                summary = CrashSanitizer.sanitizeSummary(
                    parsed?.toSummary()?.ifBlank { rawDesc } ?: rawDesc.ifBlank { "Native crash (status=${exit.status})" },
                )
                stackTrace = CrashSanitizer.sanitize(
                    parsed?.toStackTrace()?.ifBlank { rawDesc } ?: "Native crash\nStatus: ${exit.status}\nDescription: $rawDesc",
                    maxChars = CrashReport.MAX_STACK_CHARS,
                )
            }
            CrashKind.ANR -> {
                val traceText = runCatching {
                    exit.traceInputStream?.use { readBoundedUtf8(it, MAX_ANR_BYTES) }
                }.getOrNull().orEmpty()
                summary = CrashSanitizer.sanitizeSummary(rawDesc.ifBlank { "Application Not Responding" })
                stackTrace = CrashSanitizer.sanitize(
                    traceText.ifBlank { "ANR\nDescription: $rawDesc" },
                    maxChars = CrashReport.MAX_STACK_CHARS,
                )
            }
            CrashKind.LMK -> {
                summary = CrashSanitizer.sanitizeSummary(
                    rawDesc.ifBlank { "Low memory kill (PSS=${exit.pss} KiB, RSS=${exit.rss} KiB)" },
                )
                stackTrace = CrashSanitizer.sanitize(
                    "Low memory kill\nPSS: ${exit.pss} KiB\nRSS: ${exit.rss} KiB\nDescription: $rawDesc",
                    maxChars = 4096,
                )
            }
            else -> {
                summary = CrashSanitizer.sanitizeSummary(rawDesc.ifBlank { "Uncaught crash (status=${exit.status})" })
                stackTrace = CrashSanitizer.sanitize(
                    rawDesc.ifBlank { "Process exited with REASON_CRASH (status=${exit.status})" },
                    maxChars = 8192,
                )
            }
        }

        val primaryKey = when (kind) {
            CrashKind.NATIVE_CRASH -> summary.substringBefore(':').ifBlank { "NATIVE_CRASH" }
            CrashKind.ANR -> "ANR"
            CrashKind.LMK -> "LMK"
            else -> "REASON_CRASH"
        }
        val fp = CrashSanitizer.computeFingerprint(kind, primaryKey, stackTrace)

        return CrashReport(
            appVersion = appVersion,
            versionCode = versionCode,
            buildType = BuildConfig.BUILD_TYPE,
            osVersion = osVersion,
            androidSdk = Build.VERSION.SDK_INT,
            deviceModel = deviceModel,
            abi = abi,
            kind = kind,
            createdAt = CrashReport.formatUtcIso(exit.timestamp),
            timestampMs = exit.timestamp,
            fingerprint = fp,
            summary = summary,
            breadcrumbs = breadcrumbs,
            exitInfo = ExitMetadata(
                reason = reasonName,
                status = exit.status,
                pssKb = exit.pss,
                rssKb = exit.rss,
            ),
            stackTrace = stackTrace,
            uploaded = false,
            prompted = !shouldPrompt,
        )
    }

    private fun readBoundedUtf8(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    internal fun readPackageMetadata(context: Context): Triple<String, Long, Long> = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val name = info.versionName ?: BuildConfig.VERSION_NAME
        val code = info.longVersionCode
        Triple(name, code, info.lastUpdateTime)
    }.getOrDefault(Triple(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE.toLong(), 0L))
}
