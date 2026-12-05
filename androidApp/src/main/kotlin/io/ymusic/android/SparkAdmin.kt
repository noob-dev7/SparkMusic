package io.ymusic.android

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.content.pm.PackageManager
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.google.android.gms.tasks.Tasks
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Talks to the Spark Music admin server: every app start sends one usage ping (a random install
 * id and the app version) and reads back the admin's current state. When the admin turns force
 * mode on, every install older than the admin's latest version shows a blocking "download the new
 * version" window whose only button opens the Telegram channel; nothing else in the app stays
 * usable. When force mode is off, old versions keep working, and the admin's message shows once
 * per install as a dismissible notice. The admin's broadcast notification is checked here and by
 * a periodic background worker, so an announcement reaches the phone as a system notification
 * within about fifteen minutes even when the app is closed.
 */
object SparkAdmin {
    /** The admin panel's URL (the Heroku app that serves the stats and the admin's controls). */
    private const val BASE_URL = "https://music.pearlspark.xyz"

    /** Where the user is sent to get the new version. */
    private const val CHANNEL_URL = "https://t.me/pearlspark"

    private const val PREFS = "spark_admin"
    private const val KEY_DEVICE = "device_id"
    private const val KEY_LAST_MESSAGE = "last_message_id"
    private const val KEY_LAST_NOTIF = "last_notif_id"
    private const val NOTIF_CHANNEL = "spark_broadcast"
    private val ACCENT = 0xFF2E6BE6.toInt()

    /** What the admin currently tells every install to do. */
    private data class Config(
        val forceUpdate: Boolean,
        val latestVersionCode: Int,
        val message: String,
        val messageId: Int,
        val notifId: Int,
        val notifTitle: String,
        val notifBody: String,
    )

    /** Pings the admin server once and acts on what it sends back; any failure is silent. */
    suspend fun run(activity: Activity) {
        // The ping is blocking I/O: never on the main thread (a slow DNS or connect there
        // freezes the first frame and the system kills the app ~10s in as unresponsive).
        val config = withContext(Dispatchers.IO) { fetchConfig(activity) } ?: return
        val prefs = prefs(activity)
        if (config.forceUpdate && config.latestVersionCode > BuildConfig.VERSION_CODE) {
            showForce(activity)
            return
        }
        if (config.message.isNotBlank() && config.messageId != prefs.getInt(KEY_LAST_MESSAGE, 0)) {
            prefs.edit().putInt(KEY_LAST_MESSAGE, config.messageId).apply()
            showMessage(activity, config.message)
        }
        deliverBroadcast(activity, config, prefs)
    }

    /** The background worker's entry point: a silent ping that posts a new broadcast, if any. */
    suspend fun checkBroadcast(context: Context) = withContext(Dispatchers.IO) {
        fetchConfig(context)?.let { deliverBroadcast(context, it, prefs(context)) }
        Unit
    }

    /** A broadcast that arrived as Firebase push data: post it once, same dedupe as the ping. */
    fun handleFcm(context: Context, data: Map<String, String>) {
        val id = data["notif_id"]?.toIntOrNull() ?: return
        val body = data["notif_body"] ?: ""
        if (body.isBlank()) return
        val prefs = prefs(context)
        if (id <= prefs.getInt(KEY_LAST_NOTIF, 0)) return
        prefs.edit().putInt(KEY_LAST_NOTIF, id).apply()
        try {
            postNotification(context, (data["notif_title"] ?: "Spark Music").ifBlank { "Spark Music" }, body)
        } catch (e: Exception) {
        }
    }

    /** Firebase handed out a fresh token: post it right away (runs on a background thread). */
    fun handleNewFcmToken(context: Context, token: String) {
        try {
            val body = JSONObject()
                .put("device_id", deviceId(context))
                .put("fcm_token", token)
            val connection = URL("$BASE_URL/api/fcm/register").openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.connectTimeout = 5_000
            connection.readTimeout = 8_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            connection.responseCode
            connection.disconnect()
        } catch (e: Exception) {
        }
    }

    /** Uploads this install's Firebase token so the admin's broadcast can be pushed to it. */
    suspend fun uploadFcmToken(context: Context) = withContext(Dispatchers.IO) {
        val token = try {
            Tasks.await(FirebaseMessaging.getInstance().token)
        } catch (e: Exception) {
            return@withContext
        }
        try {
            val body = JSONObject()
                .put("device_id", deviceId(context))
                .put("fcm_token", token)
            val connection = URL("$BASE_URL/api/fcm/register").openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.connectTimeout = 5_000
            connection.readTimeout = 8_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            connection.responseCode
            connection.disconnect()
        } catch (e: Exception) {
        }
        Unit
    }

    /** Shows the broadcast notification once per broadcast id, then remembers the id. */
    private fun deliverBroadcast(context: Context, config: Config, prefs: SharedPreferences) {
        if (config.notifId <= prefs.getInt(KEY_LAST_NOTIF, 0)) return
        prefs.edit().putInt(KEY_LAST_NOTIF, config.notifId).apply()
        if (config.notifBody.isBlank()) return
        if (
            Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            postNotification(context, config.notifTitle.ifBlank { "Spark Music" }, config.notifBody)
        } catch (e: Exception) {
        }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun fetchConfig(context: Context): Config? = try {
        val body = JSONObject()
            .put("device_id", deviceId(context))
            .put("version_code", BuildConfig.VERSION_CODE)
            .put("version_name", BuildConfig.VERSION_NAME)
        val connection = URL("$BASE_URL/api/ping").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 5_000
        connection.readTimeout = 8_000
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val json = try {
            JSONObject(connection.inputStream.bufferedReader().readText())
        } finally {
            connection.disconnect()
        }
        Config(
            forceUpdate = json.optBoolean("force_update", false),
            latestVersionCode = json.optInt("latest_version_code", 0),
            message = json.optString("message", ""),
            messageId = json.optInt("message_id", 0),
            notifId = json.optInt("notif_id", 0),
            notifTitle = json.optString("notif_title", ""),
            notifBody = json.optString("notif_body", ""),
        )
    } catch (e: Exception) {
        null
    }

    /** A random install id kept for the life of the app; the server counts devices with it. */
    private fun deviceId(context: Context): String {
        val prefs = prefs(context)
        prefs.getString(KEY_DEVICE, null)?.let { return it }
        val fresh = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE, fresh).apply()
        return fresh
    }

    /** Set once the server orders a force update; MainActivity re-asserts the block on every resume. */
    @JvmStatic
    var forceActive = false
        private set

    /** The dialog currently blocking the app, if any. */
    private var forceDialog: android.app.AlertDialog? = null

    /** The blocking window: the whole app sits unusable behind a dialog that cannot be
     *  dismissed, only the channel button, and it comes back on every resume until the
     *  install actually updates. */
    private fun showForce(activity: Activity) {
        forceActive = true
        activity.runOnUiThread {
            if (forceDialog?.isShowing == true) return@runOnUiThread
            val dlg = android.app.AlertDialog.Builder(activity)
                .setTitle("Spark Music update available")
                .setMessage(
                    "A new version of Spark Music is available, and this version can no longer be used.\n\n" +
                        "Please download the latest version from our Telegram channel.",
                )
                .setCancelable(false)
                .setPositiveButton("Download new version", null)
                .create()
            dlg.setCanceledOnTouchOutside(false)
            dlg.setOnShowListener {
                // The positive button normally closes its dialog; keep it open so the app
                // stays blocked while the user is in Telegram getting the new version.
                dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                    try {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(CHANNEL_URL)))
                    } catch (e: Exception) {
                    }
                }
            }
            dlg.setOnDismissListener {
                forceDialog = null
                // The block must never lift: if anything dismisses the dialog, close the
                // app so the next open pings again and blocks right away.
                try {
                    activity.finishAffinity()
                } catch (e: Exception) {
                }
            }
            forceDialog = dlg
            dlg.show()
        }
    }

    /** MainActivity calls this on every resume so a returning install is blocked again at once. */
    @JvmStatic
    fun reassertForce(activity: Activity) {
        if (forceActive) showForce(activity)
    }

    /** The admin's message, shown once per install as a dismissible notice. */
    private fun showMessage(activity: Activity, message: String) = activity.runOnUiThread {
        android.app.AlertDialog.Builder(activity)
            .setTitle("Spark Music")
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }

    /** The broadcast, as a system notification; tapping it opens the app. */
    private fun postNotification(context: Context, title: String, body: String) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(NOTIF_CHANNEL, "Spark Music updates", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent().setPackage(context.packageName)
        val tap = PendingIntent.getActivity(
            context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val large = BitmapFactory.decodeResource(context.resources, R.drawable.spark_logo_large)
        val notification = NotificationCompat.Builder(context, NOTIF_CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setLargeIcon(large)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setColor(ACCENT)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .build()
        manager.notify(2001, notification)
    }
}
