package dev.sillyplayer

import android.content.Context
import androidx.work.*
import java.util.concurrent.TimeUnit

class LogCleanupWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result {
        applicationContext.graph.errorLog.clean()
        return Result.success()
    }

    companion object {
        const val TAG = "sillyplayer-log-cleanup"

        fun schedule(context: Context) {
            val work = PeriodicWorkRequestBuilder<LogCleanupWorker>(1, TimeUnit.DAYS)
                .setInitialDelay(1, TimeUnit.DAYS)
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(TAG, ExistingPeriodicWorkPolicy.KEEP, work)
        }
    }
}
