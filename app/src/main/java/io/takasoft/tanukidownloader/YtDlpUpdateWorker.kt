package io.takasoft.tanukidownloader

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.yausername.youtubedl_android.YoutubeDLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * The daily yt-dlp update check on the stable channel. YouTube changes often and older yt-dlp versions
 * stop working, so the app keeps it current by itself whenever the phone is online.
 */
class YtDlpUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        // This job can start before the app is opened again, so a saved file is repaired sooner.
        withContext(Dispatchers.IO) { SavedFileRewriter(applicationContext).recover() }
        val status = YtDlpRuntime.update(applicationContext)
        Log.i(TAG, "Scheduled yt-dlp check: $status")
        Result.success()
    } catch (e: YoutubeDLException) {
        Log.w(TAG, "Scheduled yt-dlp check failed", e)
        if (runAttemptCount < 2) Result.retry() else Result.failure()
    }

    companion object {
        private const val TAG = "TanukiDownloader"
        private const val WORK_NAME = "yt-dlp-stable-update"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<YtDlpUpdateWorker>(1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request,
            )
        }
    }
}
