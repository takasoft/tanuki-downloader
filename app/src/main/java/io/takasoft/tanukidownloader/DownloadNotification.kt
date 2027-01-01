package io.takasoft.tanukidownloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/**
 * The progress of the downloads that Wi-Fi started, with Cancel. A tap opens the queue. Without the notification
 * permission Android doesn't show it, and the downloads run all the same.
 */
internal class DownloadNotification(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    /** The items of this run, so finished ones still count while others are left. */
    private val run = mutableSetOf<String>()

    fun begin() = run.clear()

    fun show(items: List<DownloadItem>) = manager.notify(ID, build(items))

    fun clear() = manager.cancel(ID)

    fun build(items: List<DownloadItem>): Notification {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.downloads_channel),
            NotificationManager.IMPORTANCE_LOW))
        val active = items.filter { it.runsOnWifi }
        run += active.map { it.id }
        val done = run.size - active.size
        val percent = if (run.isEmpty()) 0
            else ((done * 100 + active.sumOf { it.progress.coerceIn(0f, 100f).toDouble() }) / run.size).toInt()
        val single = active.singleOrNull()?.takeIf { run.size == 1 }
        val words = AppWords(context)
        val received = single?.transfer?.received
        val text = when {
            run.size > 1 -> context.getString(R.string.downloads_done, done, run.size)
            // Nobody watches a download in the background, so one that may never end has to show here how it grows.
            received != null -> words.text(R.string.status_downloading_so_far, words.size(received))
            else -> words.percent(percent.toFloat())
        }
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).setAction(MainActivity.SHOW_QUEUE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val cancel = PendingIntent.getService(context, 0, Intent(context, WifiStartService::class.java)
            .setAction(WifiStartService.CANCEL), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_import_link)
            .setContentTitle(single?.let(EntryDetails::title) ?: context.getString(R.string.downloading))
            .setContentText(text)
            .setProgress(100, percent, single?.let { it.progress < 0 } == true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, context.getString(R.string.cancel), cancel).build())
            .build()
    }

    companion object {
        const val ID = 1
        private const val CHANNEL = "downloads"
    }
}
