package io.takasoft.tanukidownloader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * What the download screen shows about one video before anything downloads. Opening a preview never
 * queues a download. Only the preview's Download button does.
 *
 * It fills in two steps. YouTube's oEmbed answer gives the title and channel in well under a second,
 * and the thumbnail comes straight from YouTube's image server. yt-dlp then adds the length, upload
 * date, and description, which takes a few seconds on a phone. Download works at every step.
 */
data class LinkPreview(
    /** The canonical watch link, the same one that downloads. */
    val url: String,
    val videoId: String,
    val title: String? = null,
    val channel: String? = null,
    val thumbnailUrl: String? = null,
    val durationSeconds: Long? = null,
    /** `YYYY-MM-DD`, as yt-dlp reports it. */
    val uploadDate: String? = null,
    val description: String? = null,
    /** yt-dlp is still reading the details. */
    val loadingDetails: Boolean = true,
    /** Why the details could not be read. Download is still offered, and it reports its own error. */
    val error: Problem? = null,
    val errorDetail: String? = null,
    /** Kinds of this video already in the save folders, so the screen can say so. */
    val savedKinds: Set<MediaKind> = emptySet(),
)

/** The parts of a preview that one source knows. Null fields are unknown. */
internal data class PreviewDetails(
    val title: String? = null,
    val channel: String? = null,
    val thumbnailUrl: String? = null,
    val durationSeconds: Long? = null,
    val uploadDate: String? = null,
    val description: String? = null,
)

/** Pure helpers for [LinkPreview], kept free of Android classes so JVM tests can run them. */
internal object LinkPreviews {
    private const val YOUTUBE = "https://www.youtube.com"
    private const val THUMBNAILS = "https://i.ytimg.com"

    /** YouTube's oEmbed address for [watchUrl]. [base] replaces `https://www.youtube.com` in tests. */
    fun oembedUrl(watchUrl: String, base: String? = null): String =
        "${base ?: YOUTUBE}/oembed?format=json&url=${URLEncoder.encode(watchUrl, "UTF-8")}"

    /**
     * YouTube's standard 480 x 360 thumbnail, which exists for every public video. It is known from the
     * ID alone, so it loads while the title is still on its way. [base] replaces `https://i.ytimg.com`.
     */
    fun thumbnailUrl(videoId: String, base: String? = null): String = "${base ?: THUMBNAILS}/vi/$videoId/hqdefault.jpg"

    /** Reads an oEmbed answer: the title, the channel name, and the thumbnail. */
    fun fromOembed(json: String): PreviewDetails {
        val root = JSONObject(json)
        return PreviewDetails(
            title = root.text("title"),
            channel = root.text("author_name"),
            thumbnailUrl = root.text("thumbnail_url"),
        )
    }

    /** Reads `yt-dlp --dump-single-json` for one video. */
    fun fromYtDlp(json: String): PreviewDetails {
        val root = JSONObject(json)
        return PreviewDetails(
            title = root.text("title"),
            channel = root.text("channel") ?: root.text("uploader") ?: root.text("artist"),
            thumbnailUrl = root.text("thumbnail"),
            durationSeconds = root.optDouble("duration").takeIf { !it.isNaN() && it > 0 }?.toLong(),
            uploadDate = root.text("upload_date")?.let(::uploadDate),
            description = root.text("description"),
        )
    }

    /** `20260131` as `2026-01-31`. Anything else is not a date yt-dlp writes, so it is dropped. */
    fun uploadDate(raw: String): String? =
        Regex("""(\d{4})(\d{2})(\d{2})""").matchEntire(raw.trim())?.destructured?.let { (y, m, d) -> "$y-$m-$d" }

    /** `3:05` or `1:02:03`. */
    fun duration(seconds: Long): String =
        if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds % 3600 / 60, seconds % 60)
        else "%d:%02d".format(seconds / 60, seconds % 60)

    /**
     * Adds what [details] knows to [preview]. yt-dlp's answer wins over oEmbed's for the text, but a
     * thumbnail that is already showing is kept, so the image doesn't reload with a different size.
     */
    fun merge(preview: LinkPreview, details: PreviewDetails, preferNew: Boolean): LinkPreview {
        fun pick(old: String?, new: String?) = if (preferNew) new ?: old else old ?: new
        return preview.copy(
            title = pick(preview.title, details.title),
            channel = pick(preview.channel, details.channel),
            thumbnailUrl = preview.thumbnailUrl ?: details.thumbnailUrl,
            durationSeconds = details.durationSeconds ?: preview.durationSeconds,
            uploadDate = details.uploadDate ?: preview.uploadDate,
            description = details.description ?: preview.description,
        )
    }

    private fun JSONObject.text(name: String): String? =
        if (isNull(name)) null else optString(name).trim().takeIf { it.isNotEmpty() }
}

/**
 * Loads preview thumbnails and decodes them at about the size they are drawn. A small memory cache
 * keeps the image when the screen is rebuilt.
 */
internal object RemoteThumbnails {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private val images = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    fun cached(url: String): Bitmap? = images.get(url)

    /** The image, or null when it can't be loaded, for example offline. */
    suspend fun load(url: String, targetPx: Int): Bitmap? = images.get(url) ?: withContext(Dispatchers.IO) {
        try {
            fetch(url)?.let { decode(it, targetPx) }?.also { images.put(url, it) }
        } catch (e: IOException) {
            null
        }
    }

    /** The image in [bytes] at about [targetPx], or null when it isn't an image. */
    fun decode(bytes: ByteArray, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = artworkSampleSize(bounds.outWidth, bounds.outHeight, targetPx)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    /** The bytes at [url], up to 2 MB, or null for any other answer. */
    fun fetch(url: String, connectMs: Int = 10_000, readMs: Int = 15_000): ByteArray? {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = connectMs
            connection.readTimeout = readMs
            connection.setRequestProperty("User-Agent", Http.USER_AGENT)
            if (connection.responseCode !in 200..299) return null
            if (connection.contentLengthLong > MAX_BYTES) return null
            return connection.inputStream.use { input ->
                val bytes = input.readUpTo(MAX_BYTES + 1)
                bytes.takeIf { it.size <= MAX_BYTES }
            }
        } finally {
            connection.disconnect()
        }
    }
}

/** Reads until the end, but never more than [limit] bytes. */
internal fun InputStream.readUpTo(limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (out.size() < limit) {
        val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (read < 0) break
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

/** Reads YouTube's oEmbed answer for a video. Returns null when it has none, for example for a private video. */
internal suspend fun fetchOembed(watchUrl: String, base: String?): PreviewDetails? = withContext(Dispatchers.IO) {
    try {
        val body = Http.getText(LinkPreviews.oembedUrl(watchUrl, base)) ?: return@withContext null
        LinkPreviews.fromOembed(body)
    } catch (e: IOException) {
        null
    } catch (e: JSONException) {
        null
    }
}


/** Plain HTTPS requests for link previews. yt-dlp makes its own requests for downloads. */
internal object Http {
    val USER_AGENT = "TanukiDownloader/${BuildConfig.VERSION_NAME} (https://github.com/takasoft/tanuki-downloader)"

    /** The body of a successful GET, or null for any other answer. */
    @Throws(IOException::class)
    fun getText(url: String): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "application/json")
            if (connection.responseCode !in 200..299) return null
            return connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            connection.disconnect()
        }
    }
}

/** The largest side, in pixels, that a decoded thumbnail may keep. */
internal const val MAX_THUMBNAIL_PX = 1024

/**
 * The power-of-two sample size that keeps both sides at least [target] pixels while never keeping a
 * side longer than [MAX_THUMBNAIL_PX].
 */
internal fun artworkSampleSize(width: Int, height: Int, target: Int): Int {
    if (width <= 0 || height <= 0 || target <= 0) return 1
    var sample = 1
    while (width / (sample * 2) >= target && height / (sample * 2) >= target) sample *= 2
    val longest = maxOf(width, height)
    // The decoder rounds sampled sides up, so compare against the rounded-up size.
    while ((longest + sample - 1) / sample > MAX_THUMBNAIL_PX) sample *= 2
    return sample
}