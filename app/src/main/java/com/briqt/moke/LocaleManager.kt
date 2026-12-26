package com.briqt.moke

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

internal enum class LanguageWrite { CHANGED, SAME, STALE, FAILED }

internal class LanguageQueue(
    private val worker: Executor,
    private val read: () -> String,
    private val commit: (String) -> Boolean,
) {
    fun submit(tag: String?, expected: String? = null): Deferred<LanguageWrite> {
        val result = CompletableDeferred<LanguageWrite>()
        worker.execute {
            result.complete(runCatching {
                val before = read()
                when {
                    expected != null && before != expected -> LanguageWrite.STALE
                    tag == null || tag == before -> LanguageWrite.SAME
                    runCatching { commit(tag) }.getOrDefault(false) -> LanguageWrite.CHANGED
                    else -> {
                        // A failed commit may already have changed the process-visible value.
                        commit(before)
                        LanguageWrite.FAILED
                    }
                }
            }.getOrDefault(LanguageWrite.FAILED))
        }
        return result
    }
}


/** The languages of the interface. Each is listed by its own name; one that is missing here falls back to English. */
enum class Language(val tag: String, @StringRes val label: Int) {
    ENGLISH("en", R.string.lang_en),
    CHINESE_SIMPLIFIED("zh", R.string.lang_zh),
    CHINESE_TRADITIONAL("zh-Hant", R.string.lang_zh_hant),
    JAPANESE("ja", R.string.lang_ja),
    KOREAN("ko", R.string.lang_ko),
    SPANISH("es", R.string.lang_es),
    PORTUGUESE("pt-BR", R.string.lang_pt),
    FRENCH("fr", R.string.lang_fr),
    GERMAN("de", R.string.lang_de),
    ITALIAN("it", R.string.lang_it),
    RUSSIAN("ru", R.string.lang_ru),
    POLISH("pl", R.string.lang_pl),
    TURKISH("tr", R.string.lang_tr),
    INDONESIAN("id", R.string.lang_id);

    companion object {
        fun of(tag: String): Language? = entries.firstOrNull { it.tag == tag }
    }
}

/**
 * 应用内语言切换（i18n）：用独立 SharedPreferences 存语言标签，[wrap] 在 attachBaseContext 时
 * 同步读取并包裹 Configuration。标签空串 = 跟随系统，其余见 [Language]。切换后 Activity.recreate() 生效。
 */
object LocaleManager {
    private const val PREFS = "moke_locale"
    private const val KEY = "lang_tag"

    const val SYSTEM = ""   // 跟随系统
    const val ZH = "zh"
    const val EN = "en"

    /** 已存的语言标签（"" = 跟随系统）。 */
    fun currentTag(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, SYSTEM) ?: SYSTEM

    private val writer = Executors.newSingleThreadExecutor()

    private fun queue(context: Context): LanguageQueue {
        val app = context.applicationContext
        return LanguageQueue(writer, { currentTag(app) }) {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, it).commit()
        }
    }

    fun select(context: Context, tag: String, onChanged: () -> Unit) {
        val main = context.mainExecutor
        queue(context).submit(tag).invokeOnCompletion { main.execute { if (currentTag(context) == tag) onChanged() } }
    }

    internal suspend fun restore(context: Context, tag: String?, expected: String): LanguageWrite =
        queue(context).submit(tag?.takeIf { it == SYSTEM || Language.of(it) != null }, expected).await()

    /** Returns after every choice made before. */
    internal suspend fun settled() = withContext(writer.asCoroutineDispatcher()) {}

    internal suspend fun setTag(context: Context, tag: String) {
        check(queue(context).submit(tag).await() != LanguageWrite.FAILED)
    }

    /** 按存储的语言标签包裹 context（空标签直接返回，跟随系统）。attachBaseContext 调用。 */
    fun wrap(context: Context): Context {
        val tag = currentTag(context)
        if (tag.isBlank()) return context
        Locale.setDefault(Locale.forLanguageTag(tag))
        return localizedContext(context)
    }

    /**
     * 只按应用内语言换一层 Configuration，**不动 JVM 默认 Locale**。
     * 供后台路径按需取字符串用——那里每条消息都调一次，不该反复改全局状态。
     */
    fun localizedContext(context: Context): Context {
        val tag = currentTag(context)
        if (tag.isBlank()) return context
        // 只覆盖语言：带上其余配置，会把深浅色、尺寸和字号钉死在此刻。
        val config = Configuration()
        config.setLocale(Locale.forLanguageTag(tag))
        return context.createConfigurationContext(config)
    }
}

/**
 * 按**应用内选择的语言**取字符串。
 *
 * 界面本身没问题：Compose 用的是 Activity context，`attachBaseContext` 里已被 [LocaleManager.wrap]
 * 包过。但传输层、前台服务、传输队列手里只有 Application / Service context，它们的 Configuration
 * 跟随的是**系统**语言——于是「系统中文 + 应用内选英文」时，界面是英文，而终端里的连接提示、
 * 通知、传输错误仍然是中文（issue #1）。
 *
 * 每次调用都重新解析而不是缓存一个 context：应用内语言可以随时切换，缓存会留下旧语言的串。
 * 这些都是低频调用（连接提示、错误、通知），这点开销可以忽略。
 */
fun Context.localized(@StringRes id: Int, vararg args: Any): String =
    LocaleManager.localizedContext(this).getString(id, *args)
