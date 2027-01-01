package io.takasoft.tanukidownloader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Media and pages for device tests, made on the device so nothing is downloaded from the internet.
 * Audio is a steady tone, which makes silence easy to tell apart from sound.
 */
object Fixtures {
    /** A random 11-character ID in YouTube's alphabet, so the app treats it like a real video ID. */
    fun videoId(): String = UUID.randomUUID().toString().replace("-", "").take(10).let { "g$it" }

    /** A short random word for unique titles, so tests never match leftovers or the user's own media. */
    fun tag(): String = UUID.randomUUID().toString().take(6)

    fun initFfmpeg(context: Context) = runBlocking { YtDlpRuntime.use(context) { FFmpeg.getInstance().init(context) } }

    fun ffmpeg(context: Context, work: File, vararg args: String) {
        work.mkdirs()
        val log = File(work, "ffmpeg-fixture.log")
        val started = SystemClock.elapsedRealtime()
        val process = BundledFfmpeg.command(context, work, listOf("-nostdin", "-y", "-loglevel", "error") + args)
            .redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue("FFmpeg timed out", process.waitFor(90, TimeUnit.SECONDS))
            assertEquals(log.readText(), 0, process.exitValue())
            Log.d(UiDriver.WAIT_TAG, "${SystemClock.elapsedRealtime() - started} ms: FFmpeg ${args.joinToString(" ")}")
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    /** An AAC song with a [frequency] Hz tone and optional title and artist tags. */
    fun song(context: Context, work: File, name: String, seconds: Int = 12, frequency: Int = 440,
             title: String? = null, artist: String? = null): File {
        val file = File(work, "$name.m4a")
        ffmpeg(context, work, *buildList {
            addAll(listOf("-f", "lavfi", "-i", "sine=frequency=$frequency:sample_rate=44100:duration=$seconds",
                "-ac", "2", "-c:a", "aac", "-b:a", "96k"))
            title?.let { addAll(listOf("-metadata", "title=$it")) }
            artist?.let { addAll(listOf("-metadata", "artist=$it")) }
            add(file.absolutePath)
        }.toTypedArray())
        return file
    }

    /** An MP3 song, so downloading it as audio needs a conversion to M4A. */
    fun mp3(context: Context, work: File, name: String, seconds: Int = 8): File {
        val file = File(work, "$name.mp3")
        ffmpeg(context, work, "-f", "lavfi", "-i", "sine=frequency=330:sample_rate=44100:duration=$seconds",
            "-ac", "2", "-c:a", "libmp3lame", "-b:a", "128k", file.absolutePath)
        return file
    }

    /** An H.264 video of [width] x [height], with a tone unless [silent]. */
    fun video(context: Context, work: File, name: String, seconds: Int = 10, width: Int = 640, height: Int = 360,
              silent: Boolean = false, title: String? = null): File {
        val file = File(work, "$name.mp4")
        ffmpeg(context, work, *buildList {
            if (!silent) addAll(listOf("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=$seconds"))
            addAll(listOf("-f", "lavfi", "-i", "testsrc2=size=${width}x$height:rate=24:duration=$seconds"))
            if (!silent) addAll(listOf("-c:a", "aac", "-b:a", "96k"))
            addAll(listOf("-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p"))
            title?.let { addAll(listOf("-metadata", "title=$it")) }
            add(file.absolutePath)
        }.toTypedArray())
        return file
    }
}

/**
 * Serves [media] the way yt-dlp's generic extractor reads a web page: `/watch/<id>` is an HTML page
 * with a schema.org VideoObject (title, file address, and height), and `/media/<id>.<ext>` is the
 * file. yt-dlp then reports [id] as the video ID and [title] as the title, like a YouTube video.
 * [description] and [duration] (ISO 8601, such as `PT3M25S`) reach a link preview the same way.
 */
fun FixtureServer.watchPage(id: String, title: String, media: File, height: Int? = null,
                            description: String? = null, duration: String? = null) {
    val type = when (media.extension) {
        "mp4" -> "video/mp4"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        else -> "application/octet-stream"
    }
    val path = "/media/$id.${media.extension}"
    serve(path, FixtureServer.Response.file(media, type))
    val info = JSONObject().put("@context", "https://schema.org").put("@type", "VideoObject")
        .put("name", title).put("contentUrl", url(path)).put("encodingFormat", type)
        .put("uploadDate", "2026-01-01")
    height?.let { info.put("height", it).put("width", it * 16 / 9) }
    description?.let { info.put("description", it) }
    duration?.let { info.put("duration", it) }
    val page = "<!doctype html><html><head><title>${title.htmlEscaped()}</title>" +
        "<script type=\"application/ld+json\">$info</script></head><body></body></html>"
    serve("/watch/$id", FixtureServer.Response.text(page, "text/html; charset=utf-8"))
}

/**
 * Like [watchPage], for one video in several qualities. [sizes] maps each height to its width. The page
 * points to an HLS playlist, and each quality is one MPEG-TS file at `/hls/<id>/<height>.ts`.
 */
fun FixtureServer.qualityPage(context: Context, work: File, id: String, title: String, sizes: Map<Int, Int>) {
    val type = "application/x-mpegURL"
    val main = StringBuilder("#EXTM3U\n")
    for ((height, width) in sizes) {
        val file = File(work, "quality-$height.ts")
        Fixtures.ffmpeg(context, work, "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=3",
            "-f", "lavfi", "-i", "testsrc2=size=${width}x$height:rate=24:duration=3", "-c:a", "aac", "-b:a", "96k",
            "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-f", "mpegts", file.absolutePath)
        serve("/hls/$id/$height.ts", FixtureServer.Response.file(file, "video/mp2t"))
        serve("/hls/$id/$height.m3u8", FixtureServer.Response.text(
            "#EXTM3U\n#EXT-X-TARGETDURATION:3\n#EXTINF:3.0,\n${url("/hls/$id/$height.ts")}\n#EXT-X-ENDLIST\n", type))
        main.append("#EXT-X-STREAM-INF:BANDWIDTH=${height * 2000},RESOLUTION=${width}x$height,")
            .append("CODECS=\"avc1.42c01e,mp4a.40.2\"\n${url("/hls/$id/$height.m3u8")}\n")
    }
    serve("/hls/$id/main.m3u8", FixtureServer.Response.text(main.toString(), type))
    val info = JSONObject().put("@context", "https://schema.org").put("@type", "VideoObject").put("name", title)
        .put("contentUrl", url("/hls/$id/main.m3u8")).put("encodingFormat", type)
    serve("/watch/$id", FixtureServer.Response.text("<!doctype html><html><head><title>${title.htmlEscaped()}</title>" +
        "<script type=\"application/ld+json\">$info</script></head><body></body></html>", "text/html; charset=utf-8"))
}

/**
 * Points the app's YouTube video links at [watchPage]s on this server, and links to any other site, such as the made-up
 * `videos.example`, at the same path here. So no test can reach a real site by mistake.
 */
fun FixtureServer.redirectVideos() {
    TestHooks.videoSource = { url -> LinkParser.videoId(url)?.let { this.url("/watch/$it") } ?: url.replace(Regex("^https?://(?!127\\.0\\.0\\.1[:/])[^/?#]+"), this.url("")) }
}

/**
 * An ordinary web page with a `<video>` for each of [media], as yt-dlp's generic extractor finds them on sites that it
 * doesn't know. [picture] is the address of the page's own picture.
 */
fun FixtureServer.clipPage(path: String, title: String, vararg media: String, picture: String? = null) {
    val image = picture?.let { "<meta property=\"og:image\" content=\"$it\">" }.orEmpty()
    serve(path, FixtureServer.Response.text("<!doctype html><html><head><title>${title.htmlEscaped()}</title>$image</head><body><p>Some words</p>" +
        media.joinToString("") { "<video src=\"$it\"></video>" } + "</body></html>", "text/html; charset=utf-8"))
}

fun Bitmap.encoded(format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG): ByteArray =
    ByteArrayOutputStream().also { compress(format, 90, it) }.toByteArray()

/**
 * Serves what a link preview asks YouTube for first: the oEmbed answer with [title] and [channel],
 * and the video's thumbnail, a plain color unless [picture] is given. Set [TestHooks.previewBase] to
 * [FixtureServer.url] of `""` to use them.
 */
fun FixtureServer.previewPages(id: String, title: String, channel: String, picture: Bitmap? = null) {
    val thumbnail = url("/vi/$id/hqdefault.jpg")
    route("/oembed") { request ->
        if (request.query["url"]?.contains(id) == true) {
            FixtureServer.Response.json(JSONObject().put("title", title).put("author_name", channel)
                .put("thumbnail_url", thumbnail).put("type", "video").toString())
        } else {
            FixtureServer.Response.text("Not Found", status = 404)
        }
    }
    val image = picture ?: Bitmap.createBitmap(480, 360, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(200, 120, 40)) }
    val bytes = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    serve("/vi/$id/hqdefault.jpg", FixtureServer.Response.bytes(bytes, "image/jpeg"))
}

private fun String.htmlEscaped() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
