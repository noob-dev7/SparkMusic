package io.ymusic.android

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * Spark Music diagnostic (temporary until the launch crash is understood): a watchdog thread
 * probes the main thread; if it stays blocked for a few seconds the full thread dump is shown
 * on the crash screen and reported to the admin panel, so a release build that dies silently
 * still tells us where it was stuck. Crash reports go through here too.
 *
 * [early] runs in attachBaseContext, before anything else can fail: it attaches the uncaught
 * exception handler, starts a heartbeat file (rewritten every second while the app is in the
 * foreground, with a breadcrumb on every foreground transition) that [SparkWatchService] - a
 * survivor process - watches, so a death with NO caught Java exception is still reported.
 */
object SparkDiagnostics {
    /** The direct Heroku URL first (no custom-domain DNS involved), then the domain. */
    private val endpoints = listOf(
        "https://sparkmusic-admin-live-0f351a859b59.herokuapp.com/api/crash",
        "https://music.pearlspark.xyz/api/crash",
    )

    @Volatile private var mainResponded = true
    @Volatile private var reported = false
    @Volatile private var foreground = false
    @Volatile private var appContext: Context? = null

    private val hbLock = Any()
    private val hbFile: File? get() = appContext?.let { File(it.filesDir, "crash/heartbeat.log") }

    /** Runs in attachBaseContext: handler, heartbeat and breadcrumbs exist before onCreate. */
    fun early(app: Application) {
        if (notMainProcess(app)) return
        appContext = app
        installHandler()
        thread(name = "spark-heartbeat", isDaemon = true) {
            try {
                hbFile?.parentFile?.mkdirs()
                hbFile?.writeText(now() + "|early_init\n")
            } catch (_: Exception) {
            }
            while (true) {
                try {
                    if (foreground) synchronized(hbLock) { hbFile?.appendText(now() + "|hb\n") }
                } catch (_: Exception) {
                }
                try {
                    Thread.sleep(1_000)
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                foreground = true
                breadcrumb("resumed:" + activity.localClassName)
            }

            override fun onActivityPaused(activity: Activity) {
                foreground = false
                breadcrumb("paused:" + activity.localClassName)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /** One lifecycle step, timestamped into the heartbeat file. */
    fun breadcrumb(step: String) {
        try {
            synchronized(hbLock) { hbFile?.appendText(now() + "|" + step + "\n") }
        } catch (_: Exception) {
        }
    }

    private fun notMainProcess(context: Context): Boolean = try {
        val name = File("/proc/self/cmdline").readText().trim('\u0000')
        name.endsWith(":crash") || name.endsWith(":watch")
    } catch (_: Exception) {
        false
    }

    private fun now(): String = System.currentTimeMillis().toString()

    /** The uncaught-exception handler, attached as early as possible. */
    private fun installHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (CrashReportActivity.reporting) {
                previous?.uncaughtException(thread, throwable)
                return@setDefaultUncaughtExceptionHandler
            }
            CrashReportActivity.reporting = true
            val trace = run {
                val sw = java.io.StringWriter()
                throwable.printStackTrace(java.io.PrintWriter(sw))
                var cause = throwable.cause
                while (cause != null) {
                    val cw = java.io.StringWriter()
                    cause.printStackTrace(java.io.PrintWriter(cw))
                    sw.append("\nCAUSE: ").append(cw.toString())
                    cause = cause.cause
                }
                "thread=" + thread.name + "\n" + sw.toString()
            }
            val context = appContext ?: run { previous?.uncaughtException(thread, throwable); return@setDefaultUncaughtExceptionHandler }
            report(context, "crash", trace)
            try {
                previous?.uncaughtException(thread, throwable)
            } catch (_: Exception) {
            }
        }
    }

    fun start(context: Context) {
        breadcrumb("watchdog_started")
        thread(name = "spark-anr-watch", isDaemon = true) {
            val handler = Handler(Looper.getMainLooper())
            while (true) {
                mainResponded = false
                handler.post { mainResponded = true }
                Thread.sleep(4_000)
                if (!mainResponded && !reported) {
                    reported = true
                    val body = "ANR: main thread did not answer within ~4s (process age " +
                        (SystemClock.elapsedRealtime() / 1000) + "s)\n\n" + dump()
                    report(context, "anr", body)
                }
                // While blocked, back off; the report only fires once per process run.
                Thread.sleep(if (mainResponded) 1_000 else 30_000)
            }
        }
    }

    /** All thread stacks, main thread first. */
    fun dump(): String =
        Thread.getAllStackTraces().entries
            .sortedBy { if (it.key === Looper.getMainLooper().thread) 0 else 1 }
            .joinToString("\n\n") { (thread, frames) ->
                buildString {
                    append('"').append(thread.name).append('"')
                    if (thread === Looper.getMainLooper().thread) append(" [MAIN]")
                    append(" state=").append(thread.state).append('\n')
                    append(frames.joinToString("\n") { "  at $it" }.ifEmpty { "  (no frames)" })
                }
            }

    /** Logs, shows the report on screen (its own process) and posts it to the panel. */
    fun report(context: Context, kind: String, body: String) = reportData(context, kind, body, showScreen = true)

    fun reportData(context: Context, kind: String, body: String, showScreen: Boolean) {
        try {
            Log.e("SparkCrash", "$kind: ${body.take(2000)}")
        } catch (_: Exception) {
        }
        if (showScreen) {
            try {
                CrashReportActivity.show(context, kind, body)
            } catch (_: Exception) {
            }
        }
        val payload = JSONObject().apply {
            put("kind", kind)
            put("trace", body.take(20000))
            put("version", BuildConfig.VERSION_NAME)
            put("code", BuildConfig.VERSION_CODE)
            put(
                "device",
                android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL +
                    " Android " + android.os.Build.VERSION.RELEASE,
            )
        }
        // Synchronous: the caller may be a dying process, so the report must land first.
        post(payload.toString())
    }

    /** Posts the report to the panel; both URLs, short timeouts, never throws. */
    fun post(json: String) {
        for (url in endpoints) {
            try {
                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    doOutput = true
                    connectTimeout = 3_000
                    readTimeout = 3_000
                }
                connection.outputStream.use { it.write(json.toByteArray()) }
                val ok = connection.responseCode in 200..299
                connection.inputStream.use { it.readBytes() }
                if (ok) return
            } catch (_: Exception) {
            }
        }
    }
}
