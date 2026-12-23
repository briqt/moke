package com.briqt.moke.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import androidx.core.content.res.ResourcesCompat
import com.briqt.moke.R
import com.briqt.moke.localized
import com.briqt.moke.net.outOfSpace
import com.briqt.moke.net.requestFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * 终端字体的下载/存储/合成。下载的 ttf 存 `filesDir/fonts/<id>.ttf`；bundled 字体（JetBrains Mono）
 * 在 res/font。核心能力：**主字体 + 回退字体**合成——用 [Typeface.CustomFallbackBuilder]（API 29+）
 * 让 Latin 走主字体、CJK 落回退字体（如 Maple Mono）、其余系统兜底。
 */
class FontRepository(private val context: Context) {

    private val fontsDir = File(context.filesDir, "fonts")

    fun fileFor(id: String): File = File(fontsDir, "$id.ttf")

    fun isInstalled(spec: FontSpec): Boolean = spec.bundled || fileFor(spec.id).isFile

    fun delete(id: String) {
        fileFor(id).takeIf { it.exists() }?.delete()
        typefaceCache.clear() // 字体文件变动，合成结果可能失效，整清一遍（重建成本低于持有脏缓存）。
    }

    /** 下载（archive 则解压提取 Regular ttf）。onProgress 报告 0f..1f。 */
    suspend fun download(spec: FontSpec, onProgress: (Float) -> Unit): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = spec.url ?: throw FontFailure(context.localized(R.string.font_no_url))
                fontsDir.mkdirs()
                val tmp = File(context.cacheDir, "${spec.id}.dl")
                var conn = URL(url).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 20_000
                conn.readTimeout = 60_000
                conn.connect()
                // 手动跟随跨协议重定向（GitHub → objects.githubusercontent，一般同为 https）
                var redirects = 0
                while (conn.responseCode in listOf(301, 302, 303, 307, 308) && redirects < 5) {
                    val loc = conn.getHeaderField("Location") ?: break
                    conn.disconnect()
                    conn = URL(loc).openConnection() as HttpURLConnection
                    conn.instanceFollowRedirects = true
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 30_000
                    conn.connect()
                    redirects++
                }
                if (conn.responseCode !in 200..299) throw FontFailure(context.localized(R.string.sync_err_server, conn.responseCode))
                val total = conn.contentLengthLong.let { if (it > 0) it else spec.approxBytes }
                conn.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var readTotal = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            readTotal += n
                            if (total > 0) onProgress((readTotal.toFloat() / total).coerceIn(0f, 0.98f))
                        }
                    }
                }
                conn.disconnect()
                // 完整性校验：HTTPS 已保证传输，sha256 再防损坏/篡改。
                spec.sha256?.let { expected ->
                    val actual = sha256Of(tmp)
                    if (!actual.equals(expected, ignoreCase = true)) {
                        tmp.delete()
                        throw FontFailure(context.localized(R.string.font_checksum_failed))
                    }
                }
                if (spec.archive) {
                    extractTtf(tmp, spec)
                    tmp.delete()
                } else {
                    tmp.copyTo(fileFor(spec.id), overwrite = true)
                    tmp.delete()
                }
                onProgress(1f)
            }.onFailure {
                // 失败清理半成品
                delete(spec.id)
            }.recoverCatching { throw it as? FontFailure ?: FontFailure(context.localized(it.requestFailure() ?: R.string.download_failed)) }
        }

    private fun sha256Of(file: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 从 zip 里提取匹配 entryHint 的 Regular 直立 ttf（排除 Italic）。 */
    private fun extractTtf(zip: File, spec: FontSpec) {
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                val name = e.name.substringAfterLast('/')
                if (!e.isDirectory && name.endsWith(".ttf", true) &&
                    name.contains(spec.entryHint, true) && !name.contains("Italic", true)
                ) {
                    fileFor(spec.id).outputStream().use { zin.copyTo(it) }
                    return
                }
                zin.closeEntry()
            }
        }
        throw FontFailure(context.localized(R.string.font_zip_entry_missing, spec.entryHint))
    }

    /**
     * 合成主字体 + 回退字体为一个 Typeface（供 TerminalView.setTypeface）。
     * 进程级缓存：同一 (主,回退) 组合只合成一次——合成会 createFromFile 解析字体文件
     * （maple 回退达 20MB），进页/换字体会反复调用，不缓存则造成明显内存抖动。
     */
    fun resolveTypeface(primaryId: String?, fallbackId: String?): Typeface {
        val primary = effectivePrimaryId(primaryId)
        val fallback = effectiveFallbackId(fallbackId)
        val cacheKey = "$primary|$fallback"
        typefaceCache[cacheKey]?.let { return it }
        return resolveTypefaceUncached(primary, fallback).also { typefaceCache[cacheKey] = it }
    }

    fun effectivePrimaryId(primaryId: String?): String =
        FontCatalog.primaryId(primaryId) { fileFor(it).isFile }

    fun effectiveFallbackId(fallbackId: String?): String =
        FontCatalog.fallbackId(fallbackId) { fileFor(it).isFile }

    /** Opens a raw TTF/OTF stream for the bundled or locally installed font [id] (used by the built-in file viewer). */
    @SuppressLint("ResourceType")
    fun openFontStream(id: String?): java.io.InputStream? {
        if (id == null || !isSafeFontId(id)) return null
        if (id == FontCatalog.DEFAULT_ID) {
            return runCatching { context.resources.openRawResource(R.font.jetbrains_mono) }.getOrNull()
        }
        val f = fileFor(id)
        if (f.parentFile != fontsDir) return null
        return if (f.isFile) runCatching { f.inputStream() }.getOrNull() else null
    }

    private fun resolveTypefaceUncached(primaryId: String?, fallbackId: String?): Typeface {
        val primary = specFor(primaryId) ?: FontCatalog.byId(FontCatalog.DEFAULT_ID)
        val fallback = fallbackId?.takeIf { it.isNotBlank() }?.let { specFor(it) }
        return buildWithFallback(primary, fallback) ?: bundledTypeface()
    }

    /** id → FontSpec：先查内置目录；否则若本地已有该字体文件（下载/用户上传）则合成一个非内置 spec。 */
    private fun specFor(id: String?): FontSpec? {
        if (id.isNullOrBlank()) return null
        FontCatalog.all.firstOrNull { it.id == id }?.let { return it }
        if (fileFor(id).exists()) {
            return FontSpec(
                id = id, name = id, nameZh = id, license = "", cjk = true,
                bundled = false, url = null, archive = false, entryHint = "", approxBytes = 0,
            )
        }
        return null
    }

    private fun buildWithFallback(primary: FontSpec, fallback: FontSpec?): Typeface? = runCatching {
        val pf = loadFont(primary) ?: return@runCatching null
        val builder = Typeface.CustomFallbackBuilder(
            android.graphics.fonts.FontFamily.Builder(pf).build()
        )
        if (fallback != null && fallback.id != primary.id) {
            loadFont(fallback)?.let {
                builder.addCustomFallback(android.graphics.fonts.FontFamily.Builder(it).build())
            }
        }
        // 符号回退（内置 Noto Sans Symbols 2）：补 ⏵/媒体/几何/杂项符号等主-回退字体常缺的终端字形。
        loadSymbolsFont()?.let {
            builder.addCustomFallback(android.graphics.fonts.FontFamily.Builder(it).build())
        }
        // Nerd Font 图标回退（内置 Symbols Nerd Font Mono）：powerline 分隔符、devicons、git/文件类型
        // 图标都在私有区（U+E000 起），常规等宽字体一概没有 → 不补就是一片豆腐块。
        // 放在符号回退之后：普通 Unicode 仍优先走前面的字体，私有区才落到这里。
        loadNerdSymbolsFont()?.let {
            builder.addCustomFallback(android.graphics.fonts.FontFamily.Builder(it).build())
        }
        builder.setSystemFallback("sans-serif")
        builder.build()
    }.getOrNull()

    private fun loadSymbolsFont(): android.graphics.fonts.Font? = runCatching {
        android.graphics.fonts.Font.Builder(context.resources, R.font.noto_sans_symbols2).build()
    }.getOrNull()

    private fun loadNerdSymbolsFont(): android.graphics.fonts.Font? = runCatching {
        android.graphics.fonts.Font.Builder(context.resources, R.font.symbols_nerd_font).build()
    }.getOrNull()

    /** 导入本地字体文件（TTF/OTF）：拷进 fonts 目录并校验可加载，返回生成的字体 id。 */
    suspend fun importFont(uri: android.net.Uri): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            fontsDir.mkdirs()
            val id = "user_" + java.util.UUID.randomUUID().toString().take(8)
            val out = fileFor(id)
            context.contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { input.copyTo(it) }
            } ?: throw FontFailure(context.localized(R.string.font_read_failed))
            if (runCatching { Typeface.createFromFile(out) }.getOrNull() == null) {
                out.delete(); throw FontFailure(context.localized(R.string.font_invalid))
            }
            id
        }.recoverCatching {
            throw it as? FontFailure
                ?: FontFailure(context.localized(if (it.outOfSpace()) R.string.store_failure_io else R.string.font_read_failed))
        }
    }

    /** 内置字体 id → res/font 资源。 */
    private fun bundledResId(id: String): Int? = when (id) {
        "jetbrains_mono" -> R.font.jetbrains_mono
        else -> null
    }

    private fun loadFont(spec: FontSpec): android.graphics.fonts.Font? = runCatching {
        if (spec.bundled) {
            val resId = bundledResId(spec.id) ?: R.font.jetbrains_mono
            android.graphics.fonts.Font.Builder(context.resources, resId).build()
        } else {
            val f = fileFor(spec.id)
            if (f.exists()) android.graphics.fonts.Font.Builder(f).build() else null
        }
    }.getOrNull()

    private fun bundledTypeface(): Typeface =
        ResourcesCompat.getFont(context, R.font.jetbrains_mono) ?: Typeface.MONOSPACE

    companion object {
        // 进程级 Typeface 缓存：key = "主id|回退id"。Typeface 与其字体文件均不可变，可安全共享；
        // delete() 时整清防脏。避免 20MB maple 回退在进页/换字体时被反复 createFromFile 解析。
        private val typefaceCache = java.util.concurrent.ConcurrentHashMap<String, Typeface>()
    }
}

/** A failure whose message is already what the user should read. */
private class FontFailure(message: String) : Exception(message)

internal fun isSafeFontId(id: String): Boolean =
    id.isNotBlank() &&
        id != "." &&
        id != ".." &&
        id.none { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }
