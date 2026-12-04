package io.ymusic.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
 * per install as a dismissible notice.
 */
object SparkAdmin {
    /** The admin panel's URL (the Heroku app that serves the stats and the admin's controls). */
    private const val BASE_URL = "https://spark-music-admin-8fecec33b78c.herokuapp.com"

    /** Where the user is sent to get the new version. */
    private const val CHANNEL_URL = "https://t.me/pearlspark"

    private const val PREFS = "spark_admin"
    private const val KEY_DEVICE = "device_id"
    private const val KEY_LAST_MESSAGE = "last_message_id"

    /** What the admin currently tells every install to do. */
    private data class Config(
        val forceUpdate: Boolean,
        val latestVersionCode: Int,
        val message: String,
        val messageId: Int,
    )

    /** Pings the admin server once and acts on what it sends back; any failure is silent. */
    suspend fun run(activity: Activity) {
        val config = try {
            withContext(Dispatchers.IO) { fetch(context = activity) }
        } catch (e: Exception) {
            null
        } ?: return
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (config.forceUpdate && config.latestVersionCode > BuildConfig.VERSION_CODE) {
            showForce(activity)
            return
        }
        if (config.message.isNotBlank() && config.messageId != prefs.getInt(KEY_LAST_MESSAGE, 0)) {
            prefs.edit().putInt(KEY_LAST_MESSAGE, config.messageId).apply()
            showMessage(activity, config.message)
        }
    }

    private fun fetch(context: Context): Config? = try {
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
        )
    } catch (e: Exception) {
        null
    }

    /** A random install id kept for the life of the app; the server counts devices with it. */
    private fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY_DEVICE, null)?.let { return it }
        val fresh = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE, fresh).apply()
        return fresh
    }

    /** The blocking window: not dismissible, only the channel button. */
    private fun showForce(activity: Activity) = activity.runOnUiThread {
        android.app.AlertDialog.Builder(activity)
            .setTitle("Spark Music update available")
            .setMessage(
                "A new version of Spark Music is available, and this version can no longer be used.\n\n" +
                    "Please download the latest version from our Telegram channel.",
            )
            .setCancelable(false)
            .setPositiveButton("Download new version") { _, _ ->
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(CHANNEL_URL)))
                } catch (e: Exception) {
                }
            }
            .show()
    }

    /** The admin's message, shown once per install as a dismissible notice. */
    private fun showMessage(activity: Activity, message: String) = activity.runOnUiThread {
        android.app.AlertDialog.Builder(activity)
            .setTitle("Spark Music")
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }
}
