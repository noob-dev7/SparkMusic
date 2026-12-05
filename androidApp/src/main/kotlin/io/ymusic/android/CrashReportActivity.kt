package io.ymusic.android

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import kotlin.system.exitProcess

/**
 * Spark Music diagnostic: shown when the app hits an uncaught exception, which a release
 * build otherwise does silently. It runs in the `:crash` process, so it still renders when
 * the process that crashed is gone. Temporary until the launch crash is understood.
 */
class CrashReportActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val trace = intent.getStringExtra(EXTRA_TRACE) ?: "No trace captured."
        val pad = (resources.displayMetrics.density * 20).toInt()

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#FF0E1116"))
        }
        column.addView(TextView(this).apply {
            text = "Spark Music crash report"
            setTextColor(Color.WHITE)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        })
        column.addView(
            TextView(this).apply {
                text = trace
                setTextColor(Color.parseColor("#FFB0B8C4"))
                textSize = 12f
                setTextIsSelectable(true)
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).also { it.topMargin = pad },
        )
        column.addView(
            Button(this).apply {
                text = "Copy error"
                setOnClickListener {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("crash", trace))
                    text = "Copied"
                }
            },
        )
        column.addView(
            Button(this).apply {
                text = "Close app"
                setOnClickListener {
                    finishAffinity()
                    exitProcess(0)
                }
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).also { it.topMargin = pad / 2 },
        )

        val scroll = ScrollView(this)
        scroll.addView(column)
        setContentView(scroll)
    }

    companion object {
        private const val EXTRA_TRACE = "trace"

        /** Set while a report is handled, so a failure inside the report never loops. */
        @Volatile var reporting = false

        /** Saves the trace and hands it to the report screen (its own process). */
        fun show(context: Context, kind: String, trace: String) {
            try {
                val dir = File(context.getExternalFilesDir(null), "crash")
                dir.mkdirs()
                File(dir, "last_crash.txt").writeText(trace)
            } catch (_: Exception) {
            }
            try {
                context.startActivity(
                    Intent(context, CrashReportActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(EXTRA_TRACE, trace.take(60_000)),
                )
                Thread.sleep(300)
            } catch (_: Exception) {
            }
        }
    }
}
