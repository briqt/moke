package com.briqt.moke.update

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.core.uniffi.FfiReleaseCandidate
import com.briqt.moke.core.uniffi.semverIsNewer
import com.briqt.moke.core.uniffi.semverPickLatest
import com.briqt.moke.localized
import com.briqt.moke.net.requestFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** 检查更新的结果状态。 */
sealed interface UpdateStatus {
    data object Idle : UpdateStatus
    data object Checking : UpdateStatus
    data class UpToDate(val current: String) : UpdateStatus
    data class Available(val latest: String, val url: String) : UpdateStatus
    data class Failed(val message: String) : UpdateStatus
}

/** GitHub Releases 里的一条发布（只取判定所需字段）。 */
data class ReleaseEntry(
    val tag: String,
    val url: String,
    val prerelease: Boolean,
    val draft: Boolean,
)

/** 静默检查发现的新版：tag + 该发布自己的页面地址（rc 与正式版各不相同，须一起记住）。 */
data class UpdateInfo(val tag: String, val url: String)

/** 从 GitHub Releases 查最新版并与当前版本比对（SemVer 比较与筛选由 Rust `moke-sync` 实现）。 */
object UpdateChecker {
    const val REPO_URL = "https://github.com/briqt/moke-terminal"
    private const val LATEST_API = "https://api.github.com/repos/briqt/moke-terminal/releases/latest"
    // 含预发布时必须用列表接口：/releases/latest 按 GitHub 定义只返回正式版。
    private const val LIST_API = "https://api.github.com/repos/briqt/moke-terminal/releases?per_page=20"

    private const val TAG_API = "https://api.github.com/repos/briqt/moke-terminal/releases/tags"

    suspend fun check(
        current: String,
        context: Context,
        includePrerelease: Boolean = false,
    ): UpdateStatus = withContext(Dispatchers.IO) {
        // 硬超时兜底：任何慢网络/卡住都在 12s 内收敛，spinner 不会永转。
        withTimeoutOrNull(12_000) {
            var conn: HttpURLConnection? = null
            try {
                conn = open(if (includePrerelease) LIST_API else LATEST_API)
                val code = conn.responseCode
                // 404 = 仓库私有或尚无 Release（公开 REST API 不可见）——给出可读提示而非裸 HTTP 码。
                if (code == 404) return@withTimeoutOrNull UpdateStatus.Failed(context.localized(R.string.update_none))
                if (code !in 200..299) return@withTimeoutOrNull UpdateStatus.Failed(context.localized(R.string.sync_err_server, code))
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val entries = if (includePrerelease) parseList(body) else listOf(parseOne(JSONObject(body)))
                val picked = pickLatest(entries, includePrerelease)
                    ?: return@withTimeoutOrNull UpdateStatus.Failed(context.localized(R.string.update_parse_failed))
                val latest = picked.tag.removePrefix("v").removePrefix("V")
                if (isNewer(latest, current)) UpdateStatus.Available(picked.tag, picked.url)
                else UpdateStatus.UpToDate(current)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Throwable) {
                // 捕获 Throwable（含 Error），否则未捕获异常会让上层 spinner 永转。
                UpdateStatus.Failed(context.localized(e.requestFailure() ?: R.string.update_parse_failed))
            } finally {
                runCatching { conn?.disconnect() }
            }
        } ?: UpdateStatus.Failed(context.localized(R.string.update_timeout))
    }

    /** Notes and files of the release [tag]; null when they cannot be read. */
    suspend fun details(tag: String): ReleaseDetails? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(12_000) {
            var conn: HttpURLConnection? = null
            try {
                conn = open("$TAG_API/$tag")
                if (conn.responseCode !in 200..299) null
                else parseReleaseDetails(conn.inputStream.bufferedReader().use { it.readText() }, tag)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
    }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        setRequestProperty("Accept", "application/vnd.github+json")
        setRequestProperty("User-Agent", "moke-terminal")
        connectTimeout = 8_000
        readTimeout = 8_000
        instanceFollowRedirects = true
    }

    private fun parseOne(o: JSONObject) = ReleaseEntry(
        tag = o.optString("tag_name").ifBlank { o.optString("name") },
        url = o.optString("html_url").ifBlank { "$REPO_URL/releases" },
        prerelease = o.optBoolean("prerelease", false),
        draft = o.optBoolean("draft", false),
    )

    private fun parseList(body: String): List<ReleaseEntry> {
        val arr = JSONArray(body)
        return (0 until arr.length()).mapNotNull { i ->
            runCatching { parseOne(arr.getJSONObject(i)) }.getOrNull()
        }
    }

    /**
     * 从若干发布里挑该提示哪一个。
     *
     * 不信任 GitHub 的返回顺序（按创建时间排，补发旧版本就会错位），一律按 SemVer 取最大者；
     * draft 永不参与；[includePrerelease] 为假时排除预发布。
     */
    fun pickLatest(entries: List<ReleaseEntry>, includePrerelease: Boolean): ReleaseEntry? {
        val picked = runCatching {
            semverPickLatest(
                entries.map { FfiReleaseCandidate(it.tag, it.url, it.prerelease, it.draft) },
                includePrerelease,
            )
        }.getOrNull() ?: return null
        return ReleaseEntry(
            tag = picked.tag,
            url = picked.url,
            prerelease = picked.prerelease,
            draft = picked.draft,
        )
    }

    /** SemVer 优先级比较：a > b 返回 true；正式版高于相同核心版本的预发布版。任一为空或格式无效一律返回 false。 */
    fun isNewer(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        return runCatching { semverIsNewer(a, b) }.getOrDefault(false)
    }
}
