package io.takasoft.tanukidownloader

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.write

private const val TAG = "TanukiDownloader"

internal object YtDlpRuntime {
    // Processes can run together, but updates replace shared files in place.
    private val lock = ReentrantReadWriteLock(true)
    // First-run setup unpacks Python and FFmpeg. Parallel downloads must not do that twice at once.
    private val initLock = Any()

    /**
     * Runs [action] with the runtime ready. A [label] logs how long the call waited for an update or
     * first-run setup and how long it then ran, so slow device tests show where the time went.
     */
    suspend fun <T> use(context: Context, label: String? = null, action: (YoutubeDL) -> T): T =
        runInterruptible(Dispatchers.IO) {
            val asked = SystemClock.elapsedRealtime()
            val read = lock.readLock()
            read.lockInterruptibly()
            try {
                val runtime = synchronized(initLock) { YoutubeDL.getInstance().also { it.init(context) } }
                val ready = SystemClock.elapsedRealtime()
                try {
                    action(runtime)
                } finally {
                    if (label != null) {
                        Log.i(TAG, "yt-dlp $label: waited ${ready - asked} ms, ran ${SystemClock.elapsedRealtime() - ready} ms")
                    }
                }
            } finally {
                read.unlock()
            }
        }

    @Volatile private var ffmpegReady = false

    /** Prepares the bundled FFmpeg. Call inside [use] so an update cannot run at the same time. */
    fun initFfmpeg(context: Context) = synchronized(initLock) {
        FFmpeg.getInstance().init(context)
        ffmpegReady = true
    }

    /**
     * Prepares FFmpeg for work that doesn't use yt-dlp, such as a conversion. Updates replace only
     * yt-dlp's own file, so once this returns, FFmpeg can run without [use]. That way a long
     * conversion never holds up an update, or the downloads that would wait behind one.
     */
    suspend fun prepareFfmpeg(context: Context) {
        if (!ffmpegReady) use(context) { initFfmpeg(context) }
    }

    /** The last installed yt-dlp update, or null while the bundled copy is in use. */
    fun updatedVersion(context: Context): String? = try {
        YoutubeDL.getInstance().version(context)
    } catch (e: RuntimeException) {
        Log.w(TAG, "could not read the yt-dlp version", e)
        null
    }

    suspend fun update(context: Context): YoutubeDL.UpdateStatus = exclusively {
        TestHooks.ytDlpUpdate?.let { return@exclusively it() }
        val runtime = YoutubeDL.getInstance()
        runtime.init(context)
        runtime.updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)
            ?: throw YoutubeDLException("yt-dlp updater returned no result")
    }

    /** Runs [action] once every running [use] is done. New ones wait until it returns. */
    internal suspend fun <T> exclusively(action: () -> T): T = withContext(Dispatchers.IO) {
        lock.write {
            ensureActive()
            action()
        }
    }
}
