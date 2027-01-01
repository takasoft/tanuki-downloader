package io.takasoft.tanukidownloader

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.util.Size
import androidx.core.graphics.scale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext

/**
 * Small pictures for the download queue and the playlist page. A saved file's own cover art or video frame comes first and
 * needs no network. Without one, it is the same image that a link preview shows. Only entries
 * on screen ask for one, a few load at a time, and the cache keeps about a hundred.
 */
internal object EntryThumbnails {
    private const val TAG = "TanukiDownloader"
    private const val CACHE_BYTES = 8 * 1024 * 1024
    /** A picture that isn't there is not asked for again right away while the list scrolls. */
    private const val RETRY_AFTER_MS = 60_000L

    private val images = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val misses = LruCache<String, Long>(500)

    // Separate, so slow requests on a bad connection never hold up pictures that are on the phone.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val files = Dispatchers.IO.limitedParallelism(2)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val web = Dispatchers.IO.limitedParallelism(3)

    /** [picture] is a YouTube video's ID or the address of another site's picture. */
    fun cached(file: Uri?, picture: String?): Bitmap? =
        file?.let { images.get(it.toString()) } ?: picture?.let { images.get(it) }

    /** The picture for [file] or else [picture], about [width] by [height] pixels, or null when there is none. */
    suspend fun load(context: Context, file: Uri?, picture: String?, width: Int, height: Int): Bitmap? {
        val own = file?.let {
            withContext(files) {
                find(it.toString(), width) { context.contentResolver.loadThumbnail(it, Size(width, height), null) }
            }
        }
        if (own != null || picture == null) return own
        return withContext(web) {
            find(picture, width) {
                val url = if ("://" in picture) picture else LinkPreviews.thumbnailUrl(picture, TestHooks.previewBase)
                RemoteThumbnails.cached(url) ?: RemoteThumbnails.fetch(url)?.let { RemoteThumbnails.decode(it, width) }
            }
        }
    }

    private fun find(key: String, width: Int, read: () -> Bitmap?): Bitmap? {
        images.get(key)?.let { return it }
        val now = SystemClock.elapsedRealtime()
        misses.get(key)?.let { if (now - it < RETRY_AFTER_MS) return null }
        val image = try {
            read()?.let { if (it.width > width) it.scale(width, (it.height * width / it.width).coerceAtLeast(1)) else it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Android and image servers fail in many ways here, and a missing picture never matters enough to stop anything.
            Log.i(TAG, ErrorMessages.redact("no thumbnail for $key: ${e.message}"))
            null
        }
        if (image == null) misses.put(key, now) else images.put(key, image)
        return image
    }
}
