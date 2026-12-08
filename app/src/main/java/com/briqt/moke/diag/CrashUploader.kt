package com.briqt.moke.diag

import com.briqt.moke.BuildConfig
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 脱敏崩溃报告的手工确认上传器（复用项目随包 `OkHttp`，零第三方监控 SDK）。
 *
 * 公开源码默认不内置上报地址；官方构建通过环境变量注入 `BuildConfig.CRASH_REPORT_URL` 与可选
 * `BuildConfig.CRASH_REPORT_TOKEN`。仅允许 `https://` 端点并禁止跟随重定向，防止 Token 泄露。
 */
object CrashUploader {

    sealed interface UploadResult {
        data class Success(val eventId: String) : UploadResult
        data object NotConfigured : UploadResult
        data object RateLimited : UploadResult
        data class ServerError(val code: Int) : UploadResult
        data class NetworkError(val message: String) : UploadResult
    }

    private const val MAX_RESPONSE_PEEK_BYTES = 4096L
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val SAFE_UA_VERSION = Regex("""[^A-Za-z0-9._+-]""")
    private val SAFE_EVENT_ID = Regex("""^[A-Za-z0-9_-]{1,64}$""")

    private val defaultClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun isConfigured(endpointUrl: String = BuildConfig.CRASH_REPORT_URL): Boolean =
        isValidEndpoint(endpointUrl, allowLocalHttp = false)

    internal fun isValidEndpoint(endpointUrl: String, allowLocalHttp: Boolean): Boolean {
        val parsed = endpointUrl.trim().toHttpUrlOrNull() ?: return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        return when (parsed.scheme) {
            "https" -> parsed.host.isNotBlank()
            "http" -> allowLocalHttp && (parsed.host == "127.0.0.1" || parsed.host == "localhost")
            else -> false
        }
    }

    /** 同步执行一次手动确认后的崩溃报告上传；必须在后台线程调用。 */
    fun upload(
        report: CrashReport,
        endpointUrl: String = BuildConfig.CRASH_REPORT_URL,
        token: String = BuildConfig.CRASH_REPORT_TOKEN,
        client: OkHttpClient = defaultClient,
        allowLocalHttp: Boolean = false,
    ): UploadResult {
        val parsedUrl = endpointUrl.trim().toHttpUrlOrNull()
        if (parsedUrl == null || !isValidEndpoint(parsedUrl.toString(), allowLocalHttp)) {
            return UploadResult.NotConfigured
        }
        val safeVersion = SAFE_UA_VERSION.replace(report.appVersion, "").take(32).ifBlank { "unknown" }
        val wireJson = report.toWireJson(pretty = false)
        val reqBuilder = Request.Builder()
            .url(parsedUrl)
            .header("User-Agent", "moke/$safeVersion")
            .header("Accept", "application/json")
            .post(wireJson.toRequestBody(JSON_MEDIA))
        val cleanToken = token.trim().replace("\r", "").replace("\n", "")
        if (cleanToken.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer $cleanToken")
        }
        return try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val body = runCatching { resp.peekBody(MAX_RESPONSE_PEEK_BYTES).string() }.getOrDefault("")
                when {
                    resp.code in 200..299 -> {
                        val rawId = runCatching { JSONObject(body).optString("id") }.getOrDefault("").trim()
                        val eventId = if (SAFE_EVENT_ID.matches(rawId)) rawId else report.reportId
                        UploadResult.Success(eventId)
                    }
                    resp.code == 429 -> UploadResult.RateLimited
                    else -> UploadResult.ServerError(resp.code)
                }
            }
        } catch (e: IOException) {
            UploadResult.NetworkError(CrashSanitizer.sanitizeSummary(e.message ?: e.javaClass.simpleName))
        } catch (t: Throwable) {
            UploadResult.NetworkError(CrashSanitizer.sanitizeSummary(t.message ?: t.javaClass.simpleName))
        }
    }
}
