package com.briqt.moke.diag

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** 崩溃或异常退出类别（跨平台协议固定枚举）。 */
enum class CrashKind(val wire: String) {
    UNCAUGHT("uncaught"),
    OOM("oom"),
    NATIVE_CRASH("native_crash"),
    ANR("anr"),
    LMK("lmk");

    companion object {
        fun fromWire(value: String?): CrashKind? = entries.firstOrNull { it.wire == value }
    }
}

/** 白名单页面/阶段面包屑枚举：绝不携带主机名、路径或用户输入。 */
enum class Breadcrumb(val wire: String) {
    APP_CREATE("AppCreate"),
    HOME_CONNECTIONS("Home:Connections"),
    HOME_SESSIONS("Home:Sessions"),
    HOME_SETTINGS("Home:Settings"),
    TERMINAL("Terminal"),
    FILES("Files"),
    FILE_VIEWER("FileViewer"),
    HOST_EDIT("HostEdit"),
    NETWORKS("Networks"),
    NETWORK_EDIT("NetworkEdit"),
    KEYS("Keys"),
    KEY_EDIT("KeyEdit"),
    SYNC("Sync"),
    SYNC_SETUP("SyncSetup"),
    SYNC_BACKUP("SyncBackup"),
    APPEARANCE("Appearance"),
    TERMINAL_SETTINGS("TerminalSettings"),
    EXTRA_KEYS_SETTINGS("ExtraKeysSettings"),
    FONTS("Fonts"),
    ABOUT("About"),
    DIAGNOSTICS("Diagnostics");
}

/** Android `ApplicationExitInfo` 补充元数据。 */
data class ExitMetadata(
    val reason: String,
    val status: Int,
    val pssKb: Long,
    val rssKb: Long,
)

/**
 * 脱敏后的崩溃诊断报告（`moke-crash-report/v1`）。
 *
 * [uploaded]、[uploadedId] 与 [prompted] 仅用于本机状态管理，绝不进入 [toWireJson] 外发载荷。
 */
data class CrashReport(
    val schemaVersion: Int = SCHEMA_VERSION,
    val reportId: String = newReportId(),
    val platform: String = "android",
    val appVersion: String,
    val versionCode: Long,
    val buildType: String,
    val osVersion: String,
    val androidSdk: Int,
    val deviceModel: String,
    val abi: String,
    val kind: CrashKind,
    val createdAt: String,
    val timestampMs: Long,
    val fingerprint: String,
    val summary: String,
    val breadcrumbs: List<String>,
    val exitInfo: ExitMetadata? = null,
    val stackTrace: String,
    val uploaded: Boolean = false,
    val uploadedId: String? = null,
    val prompted: Boolean = false,
) {
    /** 生成外发与展示完全一致的脱敏 JSON（硬限制 <= 48 KiB UTF-8；pretty 与 compact 基于同一截断结果）。 */
    fun toWireJson(pretty: Boolean = false): String {
        val cleanSummary = CrashSanitizer.sanitizeSummary(summary)
        val cleanCrumbs = CrashSanitizer.sanitizeBreadcrumbs(breadcrumbs)
        var cleanTrace = CrashSanitizer.sanitize(stackTrace, maxChars = MAX_STACK_CHARS)
        var wireObj = buildWireObject(cleanSummary, cleanCrumbs, cleanTrace)
        // 按紧凑外发载荷计算字节上限，保证展示与外发的截断边界完全一致
        while (wireObj.toString().toByteArray(Charsets.UTF_8).size > MAX_WIRE_BYTES && cleanTrace.length > 256) {
            val nextLen = (cleanTrace.length * 3) / 4
            cleanTrace = cleanTrace.take(nextLen) + "\n...(truncated)"
            wireObj = buildWireObject(cleanSummary, cleanCrumbs, cleanTrace)
        }
        return if (pretty) wireObj.toString(2) else wireObj.toString()
    }

    internal fun immutableDiskJson(): String = JSONObject(toWireJson(pretty = false))
        .put("_timestampMs", timestampMs)
        .toString()

    /** 本机持久化 JSON（在协议字段外附加本地状态字段）。 */
    fun toDiskJson(): String {
        val root = JSONObject(immutableDiskJson())
        root.put("_uploaded", uploaded)
        if (!uploadedId.isNullOrBlank()) {
            root.put("_uploadedId", uploadedId)
        }
        root.put("_prompted", prompted)
        return root.toString()
    }

    /**
     * 构造预填仓库 `.github/ISSUE_TEMPLATE/bug_report.yml` 结构化表单的安全链接。
     *
     * 若报告已上传并获得服务端编号（[uploadedId] 或 [overrideUploadedId]），自动填入 `crash-id` 字段并仅附精简顶帧摘要；
     * 未上传时附前段脱敏堆栈，确保所有预填字段均经二次脱敏。
     */
    fun toGitHubIssueUrl(
        repoUrl: String = DEFAULT_REPO_URL,
        overrideUploadedId: String? = null,
    ): String {
        val cleanSummary = CrashSanitizer.sanitizeSummary(summary)
        val cleanDevice = CrashSanitizer.sanitizeSummary(deviceModel).take(80)
        val cleanOs = CrashSanitizer.sanitizeSummary(osVersion).take(64)
        val cleanTrace = CrashSanitizer.sanitize(stackTrace, maxChars = 4096)
        val cleanCrumbs = CrashSanitizer.sanitizeBreadcrumbs(breadcrumbs)
        val cleanFp = fingerprint.filter { it.isLetterOrDigit() }.take(32)
        val effectiveId = sanitizeUploadedId(overrideUploadedId ?: uploadedId).orEmpty()

        val title = "[bug] Crash (${kind.wire}): ${cleanSummary.take(72)}"
        val whatHappened = "Crash (${kind.wire}, fingerprint `$cleanFp`): $cleanSummary"
        val versionStr = "v${appVersion.take(64)} ($versionCode / ${buildType.take(32)})"
        val deviceStr = listOf(cleanDevice, "Android $cleanOs", abi.take(32))
            .filter { it.isNotBlank() }
            .joinToString(" · ")
        val maxLines = if (effectiveId.isNotEmpty()) 6 else 18
        val maxChars = if (effectiveId.isNotEmpty()) 450 else 900
        val snippet = cleanTrace.lineSequence().take(maxLines).joinToString("\n").take(maxChars)
        val logsBlock = "```text\n$snippet\n```"

        val params = buildList {
            add("template" to "bug_report.yml")
            add("title" to title)
            add("what-happened" to whatHappened)
            if (cleanCrumbs.isNotEmpty()) {
                add("steps" to "Breadcrumbs: ${cleanCrumbs.joinToString(" → ")}")
            }
            add("version" to versionStr)
            add("device" to deviceStr)
            if (effectiveId.isNotEmpty()) {
                add("crash-id" to effectiveId)
            }
            add("logs" to logsBlock)
        }
        val query = params.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return "$repoUrl/issues/new?$query"
    }

    private fun buildWireObject(
        cleanSummary: String,
        cleanCrumbs: List<String>,
        cleanTrace: String,
    ): JSONObject = JSONObject().apply {
        put("schemaVersion", schemaVersion)
        put("reportId", reportId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(40))
        put("platform", platform.take(24))
        put("appVersion", appVersion.take(64))
        put("versionCode", versionCode)
        put("buildType", buildType.take(32))
        put("osVersion", CrashSanitizer.sanitizeSummary(osVersion).take(64))
        put("androidSdk", androidSdk)
        put("deviceModel", CrashSanitizer.sanitizeSummary(deviceModel).take(80))
        put("abi", abi.take(32))
        put("kind", kind.wire)
        put("createdAt", createdAt.take(40))
        put("fingerprint", fingerprint.filter { it.isLetterOrDigit() }.take(32))
        put("summary", cleanSummary)
        put("breadcrumbs", JSONArray().apply { cleanCrumbs.forEach(::put) })
        if (exitInfo != null) {
            put(
                "exitInfo",
                JSONObject().apply {
                    put("reason", exitInfo.reason.take(64))
                    put("status", exitInfo.status)
                    put("pssKb", exitInfo.pssKb)
                    put("rssKb", exitInfo.rssKb)
                },
            )
        }
        put("stackTrace", cleanTrace)
    }

    companion object {
        const val SCHEMA_VERSION = 1
        const val MAX_STACK_CHARS = 32 * 1024
        const val MAX_WIRE_BYTES = 48 * 1024
        private const val DEFAULT_REPO_URL = "https://github.com/briqt/moke-terminal"

        fun newReportId(): String = UUID.randomUUID().toString().replace("-", "").take(20)

        fun formatUtcIso(epochMs: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(epochMs))
        }

        fun fromThrowable(
            throwable: Throwable,
            threadName: String,
            appVersion: String,
            versionCode: Long,
            buildType: String,
            osVersion: String,
            androidSdk: Int,
            deviceModel: String,
            abi: String,
            breadcrumbs: List<String>,
            nowMs: Long = System.currentTimeMillis(),
        ): CrashReport {
            val isOom = hasCause<OutOfMemoryError>(throwable)
            val kind = if (isOom) CrashKind.OOM else CrashKind.UNCAUGHT
            val rawStack = buildString {
                append("Thread: ")
                appendLine(CrashSanitizer.sanitizeSummary(threadName).take(64))
                append(throwable.stackTraceToString())
            }
            val cleanStack = CrashSanitizer.sanitize(rawStack, maxChars = MAX_STACK_CHARS)
            val primaryClass = throwable.javaClass.name
            val rawSummary = buildString {
                append(throwable.javaClass.simpleName.ifBlank { primaryClass })
                val msg = throwable.message
                if (!msg.isNullOrBlank()) {
                    append(": ")
                    append(msg)
                }
            }
            val cleanSummary = CrashSanitizer.sanitizeSummary(rawSummary)
            val fp = CrashSanitizer.computeFingerprint(kind, primaryClass, cleanStack)
            return CrashReport(
                appVersion = appVersion,
                versionCode = versionCode,
                buildType = buildType,
                osVersion = osVersion,
                androidSdk = androidSdk,
                deviceModel = deviceModel,
                abi = abi,
                kind = kind,
                createdAt = formatUtcIso(nowMs),
                timestampMs = nowMs,
                fingerprint = fp,
                summary = cleanSummary,
                breadcrumbs = CrashSanitizer.sanitizeBreadcrumbs(breadcrumbs),
                stackTrace = cleanStack,
            )
        }

        fun fromDiskJson(raw: String): CrashReport? = runCatching {
            val o = JSONObject(raw)
            val kind = CrashKind.fromWire(o.optString("kind")) ?: return null
            val crumbsArr = o.optJSONArray("breadcrumbs")
            val crumbs = buildList {
                if (crumbsArr != null) {
                    for (i in 0 until crumbsArr.length()) {
                        val item = crumbsArr.optString(i)
                        if (item.isNotBlank()) add(item)
                    }
                }
            }
            val exitObj = o.optJSONObject("exitInfo")
            val exitInfo = if (exitObj != null) {
                ExitMetadata(
                    reason = exitObj.optString("reason"),
                    status = exitObj.optInt("status", 0),
                    pssKb = exitObj.optLong("pssKb", 0L),
                    rssKb = exitObj.optLong("rssKb", 0L),
                )
            } else null
            val reportId = o.optString("reportId").ifBlank { return null }
            val createdAt = o.optString("createdAt").ifBlank { formatUtcIso(0L) }
            CrashReport(
                schemaVersion = o.optInt("schemaVersion", SCHEMA_VERSION),
                reportId = reportId,
                platform = o.optString("platform", "android"),
                appVersion = o.optString("appVersion", "0"),
                versionCode = o.optLong("versionCode", 0L),
                buildType = o.optString("buildType", "unknown"),
                osVersion = o.optString("osVersion", ""),
                androidSdk = o.optInt("androidSdk", 0),
                deviceModel = o.optString("deviceModel", ""),
                abi = o.optString("abi", ""),
                kind = kind,
                createdAt = createdAt,
                timestampMs = o.optLong("_timestampMs", 0L),
                fingerprint = o.optString("fingerprint", ""),
                summary = o.optString("summary", ""),
                breadcrumbs = CrashSanitizer.sanitizeBreadcrumbs(crumbs),
                exitInfo = exitInfo,
                stackTrace = o.optString("stackTrace", ""),
                uploaded = o.optBoolean("_uploaded", false),
                uploadedId = sanitizeUploadedId(o.opt("_uploadedId") as? String),
                prompted = o.optBoolean("_prompted", false),
            )
        }.getOrNull()

        private inline fun <reified T : Throwable> hasCause(t: Throwable): Boolean {
            var cur: Throwable? = t
            var depth = 0
            while (cur != null && depth < 16) {
                if (cur is T) return true
                cur = cur.cause
                depth++
            }
            return false
        }
    }
}

internal fun sanitizeUploadedId(raw: String?): String? =
    raw?.filter { it.isLetterOrDigit() || it == '_' || it == '-' }?.take(64)?.ifBlank { null }
