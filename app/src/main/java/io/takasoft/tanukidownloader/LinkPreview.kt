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
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder

/**
 * What the download screen shows about one video before anything downloads. Opening a preview never
 * queues a download. Only the preview's Download button does.
 *
 * It fills in two steps. YouTube's oEmbed answer gives the title and channel in well under a second,
 * and the thumbnail comes straight from YouTube's image server. yt-dlp then adds the length, upload
 * date, and description, which takes a few seconds on a phone. Download works at every step. A few other
 * sites have oEmbed too, see [LinkPreviews.oembedUrl]. For the rest, everything comes from yt-dlp.
 */
data class LinkPreview(
    /** The link that downloads. For YouTube, it is the canonical watch link. */
    val url: String,
    /** See [LinkParser.itemId]. */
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
    /** The name of a site other than YouTube. */
    val site: String? = null,
    /** Another address of the picture, for when [thumbnailUrl] can't be loaded. */
    val backupThumbnailUrl: String? = null,
    val thumbnailFailed: Boolean = false,
) {
    /** Whether Download can still work after [error]. For these problems it would only find the same again. */
    val worthTrying: Boolean get() = error !in setOf(Problem.NO_VIDEO_ON_PAGE, Problem.SEVERAL_VIDEOS, Problem.LIVE)
}

/** The parts of a preview that one source knows. Null fields are unknown. */
internal data class PreviewDetails(
    val title: String? = null,
    val channel: String? = null,
    val thumbnailUrl: String? = null,
    val durationSeconds: Long? = null,
    val uploadDate: String? = null,
    val description: String? = null,
    /** The ending of the file that would be downloaded. Only for other sites than YouTube. */
    val extension: String? = null,
    /** Why there is nothing to download. Only for other sites than YouTube. */
    val problem: Problem? = null,
)

/** Pure helpers for [LinkPreview], kept free of Android classes so JVM tests can run them. */
internal object LinkPreviews {
    private const val YOUTUBE = "https://www.youtube.com"
    private const val THUMBNAILS = "https://i.ytimg.com"

    /**
     * Sites that answered with a title and a picture when this list was made, and that yt-dlp can read. A link can be
     * private, so it only ever goes to an address of its own site, never to a service that answers for many.
     */
    private val OEMBED = mapOf(
        "vimeo.com" to "https://vimeo.com/api/oembed.json",
        "soundcloud.com" to "https://soundcloud.com/oembed",
        "dailymotion.com" to "https://www.dailymotion.com/services/oembed",
        "dai.ly" to "https://www.dailymotion.com/services/oembed",
        "streamable.com" to "https://api.streamable.com/oembed.json",
        "ted.com" to "https://www.ted.com/services/v1/oembed.json",
    )

    /**
     * Where [link]'s site gives its title and picture quickly, or null when the app knows no such address. In tests,
     * [base] replaces `https://www.youtube.com`, and the whole address of another site, as `/oembed/<site>`.
     */
    fun oembedUrl(link: String, base: String? = null): String? {
        val host = LinkParser.host(link) ?: return null
        val address = if (LinkParser.site(link) == null) "${base ?: YOUTUBE}/oembed" else {
            val known = OEMBED.entries.firstOrNull { host == it.key || host.endsWith(".${it.key}") } ?: return null
            if (base == null) known.value else "$base/oembed/${known.key}"
        }
        return "$address?format=json&url=${URLEncoder.encode(link, "UTF-8")}"
    }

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

    /** The same from another site, which gets no more trust than its pages, see [fromSite]. */
    fun fromSiteOembed(json: String, base: String? = null): PreviewDetails = fromOembed(json).checked(base)

    private fun PreviewDetails.checked(base: String?) = copy(title = title?.take(MAX_TITLE), channel = channel?.take(MAX_TITLE),
        description = description?.take(MAX_DESCRIPTION), thumbnailUrl = thumbnailUrl?.takeIf { isPicture(it, base) })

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

    /**
     * Reads yt-dlp's details of a link to another site, either of one video or of a list with up to two. A list of one
     * is taken as that video. All of it comes from a page that can hold anything, so texts are cut to a sensible length
     * and only a picture that [isPicture] accepts is kept.
     */
    fun fromSite(json: String, base: String? = null): PreviewDetails {
        val root = JSONObject(json)
        val entries = root.optJSONArray("entries")?.let { list -> List(list.length()) { list.optJSONObject(it) }.filterNotNull() }
        val video = if (entries == null) root else entries.singleOrNull()
            ?: return PreviewDetails(title = root.text("title")?.take(MAX_TITLE),
                problem = if (entries.isEmpty()) Problem.NO_VIDEO_ON_PAGE else Problem.SEVERAL_VIDEOS)
        val extension = video.text("ext")
        return fromYtDlp(video.toString()).checked(base).copy(extension = extension,
            problem = when {
                video.optBoolean("is_live") || video.text("live_status") == "is_live" -> Problem.LIVE
                else -> extension?.let { OutputFiles.problemWith(it, MediaKind.AUDIO) }
            })
    }

    private const val MAX_TITLE = 300
    private const val MAX_DESCRIPTION = 5_000

    /** Whether the app may load a picture from an address that a site gave: only over HTTPS. Tests use [base]. */
    fun isPicture(address: String, base: String? = null) =
        address.startsWith("https://", ignoreCase = true) || base != null && address.startsWith(base)

    /** `20260131` as `2026-01-31`. Anything else is not a date yt-dlp writes, so it is dropped. */
    fun uploadDate(raw: String): String? =
        Regex("""(\d{4})(\d{2})(\d{2})""").matchEntire(raw.trim())?.destructured?.let { (y, m, d) -> "$y-$m-$d" }

    /** `3:05` or `1:02:03`. */
    fun duration(seconds: Long): String =
        if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds % 3600 / 60, seconds % 60)
        else "%d:%02d".format(seconds / 60, seconds % 60)

    /**
     * Adds what [details] knows to [preview]. yt-dlp's answer wins over oEmbed's for the text, but a
     * thumbnail that is already showing is kept, so the image doesn't reload with a different size. A second
     * address is only for when the first one fails.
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
            backupThumbnailUrl = details.thumbnailUrl?.takeIf { preview.thumbnailUrl != null && it != preview.thumbnailUrl }
                ?: preview.backupThumbnailUrl,
        ).withWorkingThumbnail()
    }

    /** [url] couldn't be loaded. The other address takes its place, now or once it is known. */
    fun thumbnailFailed(preview: LinkPreview, url: String): LinkPreview =
        if (url == preview.thumbnailUrl) preview.copy(thumbnailFailed = true).withWorkingThumbnail() else preview

    private fun LinkPreview.withWorkingThumbnail() = if (!thumbnailFailed || backupThumbnailUrl == null) this
        else copy(thumbnailUrl = backupThumbnailUrl, backupThumbnailUrl = null, thumbnailFailed = false)

    private fun JSONObject.text(name: String): String? =
        if (isNull(name)) null else optString(name).trim().takeIf { it.isNotEmpty() }
}

/**
 * Loads preview thumbnails and decodes them at about the size they are drawn. A small memory cache
 * keeps the image when the screen is rebuilt.
 */
internal object RemoteThumbnails {
    private const val MAX_BYTES = 2 * 1024 * 1024
    /** For the whole picture, because a server could otherwise send it a byte at a time without end. */
    private const val MAX_MS = 30_000L
    private const val COVER_PX = 720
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

    /**
     * The picture in [bytes] as a new JPEG, or null when it isn't one. FFmpeg would guess the format of a site's file from
     * its content, and some formats make it open other files.
     */
    fun asCover(bytes: ByteArray): ByteArray? = decode(bytes, COVER_PX)?.let { image ->
        ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    /** The bytes at [url], up to 2 MB, or null for any other answer. */
    @Throws(IOException::class)
    fun fetch(url: String, connectMs: Int = 10_000, readMs: Int = 15_000): ByteArray? = try {
        load(url, connectMs, readMs)
    } catch (e: RuntimeException) {
        // Android's own code throws several of these for an address that a site got wrong.
        throw IOException("Not a usable address: ${e.javaClass.simpleName}")
    }

    private fun load(url: String, connectMs: Int, readMs: Int): ByteArray? {
        val connection = URL(url).openConnection() as? HttpURLConnection ?: return null
        try {
            connection.connectTimeout = connectMs
            connection.readTimeout = readMs
            connection.setRequestProperty("User-Agent", Http.USER_AGENT)
            if (connection.responseCode !in 200..299) return null
            if (connection.contentLengthLong > MAX_BYTES) return null
            return connection.inputStream.use { input ->
                val bytes = input.readUpTo(MAX_BYTES + 1, MAX_MS)
                bytes.takeIf { it.size <= MAX_BYTES }
            }
        } finally {
            connection.disconnect()
        }
    }
}

/** Reads until the end, but never more than [limit] bytes, and gives up after [maxMs]. */
@Throws(IOException::class)
internal fun InputStream.readUpTo(limit: Int, maxMs: Long = Long.MAX_VALUE): ByteArray {
    val started = System.nanoTime()
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (out.size() < limit) {
        val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (read < 0) break
        if ((System.nanoTime() - started) / 1_000_000 > maxMs) throw SocketTimeoutException("The answer took too long")
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

/**
 * Reads the oEmbed answer for [link]. Returns null when there is none, for example for a private video or a site without
 * oEmbed. It is only a quick first look, so another site gets little time, and can't send the link on to a third one.
 */
internal suspend fun fetchOembed(link: String, base: String?): PreviewDetails? = withContext(Dispatchers.IO) {
    try {
        val address = LinkPreviews.oembedUrl(link, base) ?: return@withContext null
        if (LinkParser.site(link) == null) Http.getText(address)?.let(LinkPreviews::fromOembed)
        else Http.getText(address, connectMs = 5_000, readMs = 5_000, redirects = false)?.let { LinkPreviews.fromSiteOembed(it, base) }
    } catch (e: IOException) {
        null
    } catch (e: JSONException) {
        null
    }
}


/** Plain HTTPS requests for link previews. yt-dlp makes its own requests for downloads. */
internal object Http {
    val USER_AGENT = "TanukiDownloader/${BuildConfig.VERSION_NAME} (https://github.com/takasoft/tanuki-downloader)"

    private const val MAX_BYTES = 512 * 1024

    /** The body of a successful GET, up to 512 KB, or null for any other answer. */
    @Throws(IOException::class)
    fun getText(url: String, connectMs: Int = 10_000, readMs: Int = 15_000, redirects: Boolean = true): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = connectMs
            connection.readTimeout = readMs
            connection.instanceFollowRedirects = redirects
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "application/json")
            if (connection.responseCode !in 200..299) return null
            return connection.inputStream.use { it.readUpTo(MAX_BYTES + 1, maxMs = readMs.toLong()) }
                .takeIf { it.size <= MAX_BYTES }?.toString(Charsets.UTF_8)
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