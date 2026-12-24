package com.briqt.moke.diag

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.util.Log
import com.briqt.moke.BuildConfig
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/**
 * 主进程未捕获异常总控处理器（零协程 / 零 DataStore / 零原生 FFI 依赖）。
 *
 * 1. 先同步构造脱敏 [CrashReport] 并原子写入 `filesDir/crashes/`（OOM 场景释放预留应急缓冲，
 *    正则脱敏再次 OOM 时降级为极简无正则报告，确保报告落盘优先于一切重操作）；
 * 2. Debug 构建额外转储 OOM 堆快照（`moke-oom.hprof`）；Release 构建禁止转储原始内存堆，防凭据外泄；
 * 3. 若落盘成功、进程处于前台/启动期且未触发 [CrashLoopGuard] 熔断，拉起独立 `:crash` 进程的
 *    [CrashActivity] 呈现完整脱敏报告供用户审阅与手动选择操作；多线程并发崩溃时后到线程等待主处理收尾。
 */
object CrashHandler {

    private val installed = AtomicBoolean(false)
    private val handling = AtomicBoolean(false)
    private val finishedLatch = CountDownLatch(1)
    private val startedActivities = AtomicInteger(0)

    @Volatile
    private var launchedUi = false

    /** OOM 应急内存保留区：捕获 OOM 时立刻释放，给报告序列化与落盘腾出堆空间。 */
    @Volatile
    private var oomReserve: ByteArray? = null

    fun install(app: Application) {
        if (!installed.compareAndSet(false, true)) return
        oomReserve = runCatching { ByteArray(256 * 1024) }.getOrNull()

        // 预先算好元数据与路径，避免在 OOM 崩溃瞬间做不必要分配或触发 PackageManager IPC
        val crashDir = File(app.filesDir, CrashStorage.DIR_NAME)
        val hprofPath = if (BuildConfig.DEBUG) {
            val hprofDir = runCatching { app.getExternalFilesDir(null) }.getOrNull() ?: app.filesDir
            File(hprofDir, "moke-oom.hprof").absolutePath
        } else null
        val (appVersion, versionCode, _) = ExitInfoCollector.readPackageMetadata(app)
        val osVersion = "${Build.VERSION.RELEASE ?: "?"} (API ${Build.VERSION.SDK_INT})"
        val deviceModel = listOf(Build.MANUFACTURER, Build.MODEL)
            .map { it.orEmpty().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" ")
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()

        app.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) { startedActivities.incrementAndGet() }
                override fun onActivityStopped(activity: Activity) {
                    startedActivities.updateAndGet { (it - 1).coerceAtLeast(0) }
                }
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (!handling.compareAndSet(false, true)) {
                // 等待首个崩溃线程完成落盘与拉起 :crash，避免并发线程提前杀进程导致报告丢失
                try {
                    finishedLatch.await(4, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                if (launchedUi || previous == null) {
                    Process.killProcess(Process.myPid())
                    exitProcess(10)
                } else {
                    previous.uncaughtException(thread, throwable)
                }
                return@setDefaultUncaughtExceptionHandler
            }
            var launchedCrashUi = false
            try {
                val oom = isOom(throwable)
                if (oom) {
                    oomReserve = null
                }

                val nowMs = System.currentTimeMillis()
                val report = try {
                    CrashReport.fromThrowable(
                        throwable = throwable,
                        threadName = thread.name,
                        appVersion = appVersion,
                        versionCode = versionCode,
                        buildType = BuildConfig.BUILD_TYPE,
                        osVersion = osVersion,
                        androidSdk = Build.VERSION.SDK_INT,
                        deviceModel = deviceModel,
                        abi = abi,
                        breadcrumbs = CrashBreadcrumbs.snapshot(),
                        nowMs = nowMs,
                    )
                } catch (_: OutOfMemoryError) {
                    oomReserve = null
                    // 极端堆耗尽下跳过完整堆栈与正则脱敏，至少保留最小脱敏 OOM 记录
                    CrashReport(
                        appVersion = appVersion,
                        versionCode = versionCode,
                        buildType = BuildConfig.BUILD_TYPE,
                        osVersion = osVersion,
                        androidSdk = Build.VERSION.SDK_INT,
                        deviceModel = deviceModel,
                        abi = abi,
                        kind = CrashKind.OOM,
                        createdAt = CrashReport.formatUtcIso(nowMs),
                        timestampMs = nowMs,
                        fingerprint = CrashSanitizer.computeFingerprint(
                            CrashKind.OOM,
                            "java.lang.OutOfMemoryError",
                            "",
                        ),
                        summary = "OutOfMemoryError (heap exhausted during crash capture)",
                        breadcrumbs = CrashBreadcrumbs.snapshot(),
                        stackTrace = "OutOfMemoryError on thread ${thread.name.take(32)}",
                    )
                }

                val savedFile = CrashStorage(crashDir).save(report)

                if (BuildConfig.DEBUG && hprofPath != null && oom) {
                    runCatching {
                        Debug.dumpHprofData(hprofPath)
                        Log.e("moke-terminal", "OOM! heap dump written to $hprofPath")
                    }.onFailure { e ->
                        Log.e("moke-terminal", "OOM heap dump failed", e)
                    }
                }

                if (savedFile != null && isForegroundVisible() && CrashLoopGuard(crashDir).recordCrashAndShouldShowUi()) {
                    val intent = Intent(app, CrashActivity::class.java).apply {
                        putExtra(CrashActivity.EXTRA_REPORT_ID, report.reportId)
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TASK or
                                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                        )
                    }
                    app.startActivity(intent)
                    launchedCrashUi = true
                    launchedUi = true
                    // 短暂等待 ATMS 接管 :crash 启动事务后再终止主进程
                    try {
                        Thread.sleep(150L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            } catch (secondary: Throwable) {
                Log.e("moke-terminal", "CrashHandler secondary failure", secondary)
            } finally {
                finishedLatch.countDown()
            }

            if (launchedCrashUi || previous == null) {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            } else {
                previous.uncaughtException(thread, throwable)
            }
        }
    }

    private fun isForegroundVisible(): Boolean {
        if (startedActivities.get() > 0) return true
        return runCatching {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }.getOrDefault(false)
    }

    private fun isOom(throwable: Throwable): Boolean {
        var cur: Throwable? = throwable
        var depth = 0
        while (cur != null && depth < 16) {
            if (cur is OutOfMemoryError) return true
            cur = cur.cause
            depth++
        }
        return false
    }
}
