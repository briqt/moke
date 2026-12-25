package com.briqt.moke.diag

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.briqt.moke.LocaleManager
import com.briqt.moke.MainActivity
import com.briqt.moke.R
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 独立进程（`android:process=":crash"`）的极简崩溃救援页。
 *
 * 设计约束：
 * - 直接继承 [Activity]，零 Compose、零 ViewModel、零 DataStore、零 Rust/Go 原生库依赖，
 *   确保即便主进程在冷启动、OOM 或 Compose/FFI 层异常退出，本页依然秒开且永不连环崩溃；
 * - 遵循墨客「墨分五色」明暗色板与透明隐私原则：完整展示即将发送的脱敏 JSON 原文，
 *   仅在用户主动点击「发送崩溃报告」后才发起网络请求。
 */
class CrashActivity : Activity() {

    private val uploading = AtomicBoolean(false)
    @Volatile
    private var currentReport: CrashReport? = null

    override fun attachBaseContext(newBase: Context) {
        val wrapped = runCatching { LocaleManager.wrap(newBase) }.getOrDefault(newBase)
        super.attachBaseContext(wrapped)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val storage = CrashStorage(File(filesDir, CrashStorage.DIR_NAME))
        val reportId = intent?.getStringExtra(EXTRA_REPORT_ID).orEmpty()
        // 仅当未指定 reportId 时才回退最新报告；指定了 reportId 却落盘缺失时明确提示缺失，不张冠李戴
        val report = if (reportId.isNotBlank()) storage.get(reportId) else storage.list().firstOrNull()
        currentReport = report
        val prettyJson = report?.toWireJson(pretty = true)
            ?: getString(R.string.diag_report_missing)
        val uploaderConfigured = CrashUploader.isConfigured()

        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val bgColor = if (dark) Color.parseColor("#0D0D0D") else Color.parseColor("#F2F2F2")
        val surfaceColor = if (dark) Color.parseColor("#171717") else Color.parseColor("#FBFBFB")
        val hairlineColor = if (dark) Color.parseColor("#272727") else Color.parseColor("#E4E4E4")
        val textColor = if (dark) Color.parseColor("#EAEAEA") else Color.parseColor("#1A1A1A")
        val mutedColor = if (dark) Color.parseColor("#A0A0A0") else Color.parseColor("#535353")
        val errorColor = if (dark) Color.parseColor("#EB7697") else Color.parseColor("#A6244A")
        val primaryBtnBg = textColor
        val primaryBtnFg = bgColor
        val secondaryBtnBg = if (dark) Color.parseColor("#262626") else Color.parseColor("#EBEBEB")

        // Large text or a low window leaves no room for a scrolling report between the text and the buttons:
        // then the whole page scrolls, with the report last.
        val largeText = resources.configuration.fontScale > 1.3f
        val scrollsWhole = largeText || resources.configuration.screenHeightDp < 480

        window.decorView.setBackgroundColor(bgColor)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
        }
        window.insetsController?.setSystemBarsAppearance(
            if (dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            )
        }
        val basePadH = dp(16)
        val basePadV = dp(16)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(
                basePadH + bars.left,
                basePadV + bars.top,
                basePadH + bars.right,
                basePadV + bars.bottom,
            )
            insets
        }

        // 标题与透明脱敏说明
        val titleView = TextView(this).apply {
            text = getString(R.string.diag_crash_title)
            isAccessibilityHeading = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(textColor)
        }
        val subtitleView = TextView(this).apply {
            text = getString(
                if (uploaderConfigured) R.string.diag_crash_subtitle else R.string.diag_crash_subtitle_offline,
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(mutedColor)
            setLineSpacing(dp(2).toFloat(), 1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
        root.addView(titleView)
        root.addView(subtitleView)

        val idCardView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            setTextColor(textColor)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(surfaceColor)
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), hairlineColor)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
            val existingId = report?.uploadedId
            if (!existingId.isNullOrBlank()) {
                text = getString(R.string.diag_report_id_card, existingId)
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
            setOnClickListener {
                val idToCopy = currentReport?.uploadedId
                if (!idToCopy.isNullOrBlank()) {
                    try {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("moke-crash-id", idToCopy))
                        Toast.makeText(this@CrashActivity, R.string.diag_id_copied, Toast.LENGTH_SHORT).show()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        root.addView(idCardView)

        val statusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(errorColor)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        root.addView(statusView)

        // 可滚动完整脱敏 JSON 原文卡片（用户发送前肉眼可见全部字段）
        val codeText = TextView(this).apply {
            text = prettyJson
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setTextColor(textColor)
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val hScroll = HorizontalScrollView(this).apply {
            isFillViewport = true
            addView(codeText)
        }
        val reportView = if (scrollsWhole) hScroll else ScrollView(this).apply { addView(hScroll) }
        reportView.background = GradientDrawable().apply {
            setColor(surfaceColor)
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), hairlineColor)
        }
        reportView.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            if (scrollsWhole) LinearLayout.LayoutParams.WRAP_CONTENT else 0,
            if (scrollsWhole) 0f else 1f,
        ).apply {
            topMargin = dp(12)
            bottomMargin = dp(12)
        }
        if (!scrollsWhole) root.addView(reportView)

        // 主操作：仅当官方构建配置了远端端点时显示「发送崩溃报告」
        val sends = report != null && uploaderConfigured
        if (sends) {
            val sendBtn = makeButton(
                label = if (report.uploaded) getString(R.string.diag_sent) else getString(R.string.diag_send_report),
                bgColor = primaryBtnBg,
                fgColor = primaryBtnFg,
            ).apply {
                isEnabled = !report.uploaded
                alpha = if (isEnabled) 1f else 0.48f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (scrollsWhole) topMargin = dp(12)
                    bottomMargin = dp(8)
                }
                setOnClickListener {
                    val activeReport = currentReport ?: report
                    if (!uploading.compareAndSet(false, true)) return@setOnClickListener
                    isEnabled = false
                    alpha = 0.48f
                    text = getString(R.string.diag_sending)
                    statusView.visibility = View.GONE
                    Thread {
                        val result = CrashUploader.upload(activeReport)
                        if (result is CrashUploader.UploadResult.Success) {
                            val saved = storage.markUploaded(activeReport.reportId, result.eventId)
                            currentReport = saved ?: activeReport.copy(
                                uploaded = true,
                                uploadedId = result.eventId,
                                prompted = true,
                            )
                        }
                        runOnUiThread {
                            uploading.set(false)
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            when (result) {
                                is CrashUploader.UploadResult.Success -> {
                                    text = getString(R.string.diag_sent)
                                    isEnabled = false
                                    alpha = 0.48f
                                    idCardView.text = getString(R.string.diag_report_id_card, result.eventId)
                                    idCardView.visibility = View.VISIBLE
                                    statusView.visibility = View.GONE
                                }
                                CrashUploader.UploadResult.RateLimited -> {
                                    text = getString(R.string.diag_send_retry)
                                    isEnabled = true
                                    alpha = 1f
                                    statusView.text = getString(R.string.diag_send_rate_limited)
                                    statusView.visibility = View.VISIBLE
                                }
                                is CrashUploader.UploadResult.ServerError -> {
                                    text = getString(R.string.diag_send_retry)
                                    isEnabled = true
                                    alpha = 1f
                                    statusView.text = getString(R.string.diag_send_failed, getString(R.string.sync_err_server, result.code))
                                    statusView.visibility = View.VISIBLE
                                }
                                is CrashUploader.UploadResult.NetworkError -> {
                                    text = getString(R.string.diag_send_retry)
                                    isEnabled = true
                                    alpha = 1f
                                    statusView.text = getString(R.string.diag_send_failed, getString(result.reason))
                                    statusView.visibility = View.VISIBLE
                                }
                                CrashUploader.UploadResult.NotConfigured -> {
                                    visibility = View.GONE
                                }
                            }
                        }
                    }.start()
                }
            }
            root.addView(sendBtn)
        }

        // 次级操作行：复制 / GitHub 反馈 / 重启应用
        val actionRow = LinearLayout(this).apply {
            orientation = if (largeText) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { if (scrollsWhole && !sends) topMargin = dp(12) }
        }
        fun share(last: Boolean = false) = if (largeText) {
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { if (!last) bottomMargin = dp(8) }
        } else {
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { if (!last) marginEnd = dp(8) }
        }
        val copyBtn = makeButton(getString(R.string.diag_copy), secondaryBtnBg, textColor).apply {
            layoutParams = share()
            setOnClickListener {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("moke-crash-report", prettyJson))
                    Toast.makeText(this@CrashActivity, R.string.diag_copied, Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {
                }
            }
        }
        val githubBtn = makeButton(getString(R.string.diag_github_issue), secondaryBtnBg, textColor).apply {
            layoutParams = share()
            setOnClickListener {
                val url = currentReport?.toGitHubIssueUrl() ?: "https://github.com/briqt/moke-terminal/issues/new/choose"
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: Throwable) {
                }
            }
        }
        val restartBtn = makeButton(getString(R.string.diag_restart), secondaryBtnBg, textColor).apply {
            layoutParams = share(last = true)
            setOnClickListener { restartMainApp() }
        }
        actionRow.addView(copyBtn)
        actionRow.addView(githubBtn)
        actionRow.addView(restartBtn)
        root.addView(actionRow)

        if (scrollsWhole) {
            root.addView(reportView)
            setContentView(ScrollView(this).apply { addView(root) })
        } else {
            setContentView(root)
        }
    }

    private fun restartMainApp() {
        val launch = (packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
            }).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        try {
            startActivity(launch)
        } catch (_: Throwable) {
        }
        finishAndRemoveTask()
        window.decorView.postDelayed({
            Process.killProcess(Process.myPid())
        }, 300L)
    }

    private fun makeButton(label: String, bgColor: Int, fgColor: Int): Button = Button(this).apply {
        text = label
        isAllCaps = false
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(fgColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(4), dp(8), dp(4))
        minHeight = dp(48)
        minimumHeight = dp(48)
        background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(12).toFloat()
        }
        stateListAnimator = null
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        const val EXTRA_REPORT_ID = "com.briqt.moke.extra.CRASH_REPORT_ID"
    }
}
