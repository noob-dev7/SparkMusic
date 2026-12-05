package io.ymusic.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import java.io.File
import org.json.JSONObject

/**
 * Spark Music launch-crash diagnostic: the survivor process. Started by the main process, it
 * watches the heartbeat file the main process rewrites every second while the app is in the
 * foreground. If the main process dies while the app was in the foreground with no caught
 * exception (a native crash, a system kill, or the "did not draw in 10s" watchdog kill), this
 * process is still alive and posts the report to the admin panel.
 */
class SparkWatchService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel("spark_watch", "Spark diagnostics", NotificationManager.IMPORTANCE_MIN),
                )
            }
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, "spark_watch")
            } else {
                @Suppress("DEPRECATION") Notification.Builder(this)
            }
            builder.setSmallIcon(applicationInfo.icon).setContentTitle("Spark Music").setContentText("Diagnostic watch")
            startForeground(4211, builder.build())
        } catch (_: Exception) {
        }
        synchronized(lock) {
            if (!running) {
                running = true
                Thread({ watch() }, "spark-watch").start()
            }
        }
        return START_STICKY
    }

    private fun watch() {
        val hb = File(filesDir, "crash/heartbeat.log")
        var waited = 0
        while (waited < 25_000 && hb.length() == 0L) {
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                return
            }
            waited += 500
        }
        if (hb.length() == 0L) {
            send(
                "no_heartbeat",
                "Main process never wrote a heartbeat within 25s of launch: it died very early, " +
                    "before any app code ran, or never reached app init.",
            )
            return
        }
        var prev = ""
        var lastTs = 0L
        var lastCrumb = ""
        var armed = false
        while (true) {
            try {
                Thread.sleep(1_000)
            } catch (_: InterruptedException) {
                return
            }
            val line = try {
                hb.useLines { it.lastOrNull() }
            } catch (_: Exception) {
                null
            } ?: continue
            val ts = line.substringBefore('|').toLongOrNull() ?: continue
            val crumb = line.substringAfter('|', "")
            if (line != prev) {
                prev = line
                lastTs = ts
                lastCrumb = crumb
                if (!crumb.startsWith("hb")) {
                    armed = !crumb.startsWith("paused")
                }
            }
            if (armed && lastTs > 0 && System.currentTimeMillis() - lastTs > 4_000) {
                armed = false
                val crumbs = try {
                    hb.readLines().takeLast(12).joinToString("\n")
                } catch (_: Exception) {
                    ""
                }
                send(
                    "process_died",
                    "Main process died while the app was in the foreground with NO caught exception " +
                        "(no Java crash screen fired). Likely a native crash, a system kill, or the " +
                        "system's 'did not draw' watchdog.\n\n" +
                        "Last breadcrumb: " + lastCrumb + " (" + (System.currentTimeMillis() - lastTs) +
                        "ms before this report)\n\nRecent breadcrumbs:\n" + crumbs,
                )
            }
        }
    }

    private fun send(kind: String, body: String) {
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
        SparkDiagnostics.post(payload.toString())
    }

    private companion object {
        val lock = Any()
        var running = false
    }
}
