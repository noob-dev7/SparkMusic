package io.ymusic.android

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/** Checks the admin server for a new broadcast and posts it as a system notification. */
class SparkBroadcastWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        SparkAdmin.checkBroadcast(applicationContext)
        return Result.success()
    }
}
