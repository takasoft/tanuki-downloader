package io.takasoft.tanukidownloader

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import android.util.Size
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Why a saved video could not be turned into a song. The message is complete, unlike yt-dlp's errors,
 * which [ErrorMessages] has to explain first.
 */
internal class ConversionFailure(
    override val message: String,
    val detail: String? = null,
    val step: FailedStep = FailedStep.CONVERT,
    /** A full phone fails every other video of a playlist too, so the rest isn't tried. */
    val outOfSpace: Boolean = false,
) : Exception(message) {
    companion object {
        const val NO_SOUND = "This video has no sound, so there is nothing to convert."
        const val GONE = "This video is no longer on the phone, so it can't be converted."
        const val NOT_ALLOWED = "Android no longer lets this app read this video, so it can't be converted. " +
            "This happens when the app was reinstalled after the video was saved."
        const val NO_SPACE = "The phone is out of storage space. Free up some space, then tap Retry."
        private const val UNKNOWN = "Tap Retry. If it keeps failing, use Copy error details to report it."

        /**
         * The failure behind FFmpeg's or Android's own words in [raw]. Only a full phone is recognized,
         * because [raw] can also contain the video's title, which could look like any other cause.
         * [free] is the space left in bytes. With none at all, even the error text can't be written.
         */
        fun of(raw: String?, step: FailedStep, free: Long = Long.MAX_VALUE): ConversionFailure {
            val full = free < 1_000_000 || raw.orEmpty().let { "No space left on device" in it || "ENOSPC" in it }
            val what = if (step == FailedStep.SAVE) "The song could not be saved." else "This video could not be converted."
            return ConversionFailure(if (full) NO_SPACE else "$what $UNKNOWN", ErrorMessages.detail(raw), step, full)
        }
    }
}

/**
 * Makes an M4A song from a video this app saved. Everything it needs is in the file, so it works
 * offline. The video is only ever read, and every new file goes into the caller's working folder.
 *
 * Call [YtDlpRuntime.prepareFfmpeg] first. All functions block, and interrupting them stops FFmpeg.
 */
internal class AudioConverter(
    private val context: Context,
    /** Whether FFmpeg may open a saved file by its path, which Android 10 doesn't allow. */
    private val byPath: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
) {
    private val ffmpeg = BundledFfmpeg(context)
    private val store = MediaStoreSaver(context)

    /** What the conversion needs to know about a video. [audioCodec] is null for one without sound. */
    data class Facts(val audioCodec: String?, val durationMs: Long?, val tags: Map<String, String>)

    /**
     * Runs [action] with [video] as a file that FFmpeg can open. A video can be larger than the free
     * space, so it is only copied into [work] when it can't be opened in place.
     */
    @Throws(IOException::class)
    fun <T> open(video: MediaStoreSaver.Saved, work: File, action: (File) -> T): T {
        val direct = if (byPath) store.path(video.uri)?.takeIf { it.canRead() } else null
        if (direct != null) return action(direct)
        val copy = File(work, "video.${video.displayName.substringAfterLast('.', "mp4")}")
        try {
            val input = context.contentResolver.openInputStream(video.uri) ?: throw ConversionFailure(ConversionFailure.GONE)
            input.use { copy.outputStream().use(it::copyTo) }
            return action(copy)
        } catch (e: FileNotFoundException) {
            throw ConversionFailure(ConversionFailure.GONE)
        } catch (e: SecurityException) {
            throw ConversionFailure(ConversionFailure.NOT_ALLOWED)
        } finally {
            copy.delete()
        }
    }

    @Throws(IOException::class)
    fun facts(file: File, work: File): Facts {
        val output = File(work, "facts.json")
        try {
            val result = ffmpeg.probe(ConvertCommands.probe(file, output), work)
            if (!result.ok) throw IOException(result.log)
            return ConvertCommands.facts(output.readText())
        } catch (e: JSONException) {
            throw IOException("FFprobe's answer could not be read", e)
        } finally {
            output.delete()
        }
    }

    /**
     * Writes the first sound track of [video] to [song]. AAC is copied as it is. Anything else, such as
     * Opus, is converted to AAC, because many players can't read it in an M4A file.
     */
    @Throws(IOException::class)
    fun extract(video: File, facts: Facts, song: File, work: File, onProgress: (Float) -> Unit) {
        val codec = facts.audioCodec ?: throw ConversionFailure(ConversionFailure.NO_SOUND)
        val result = ffmpeg.run(ConvertCommands.extract(video, song, copy = codec == "aac"), work) { position ->
            facts.durationMs?.let { onProgress((position * 100f / it).coerceIn(0f, 100f)) }
        }
        if (!result.ok || song.length() == 0L) throw IOException(result.log)
    }

    /** A picture from the video itself as cover art, or null when Android can't make one. */
    fun frame(video: MediaStoreSaver.Saved, work: File): File? = try {
        val image = context.contentResolver.loadThumbnail(video.uri, Size(FRAME_PX, FRAME_PX), null)
        File(work, "frame.jpg").apply { outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, 90, it) } }
    } catch (e: IOException) {
        Log.w(TAG, "no cover art from the video: ${e.message}")
        null
    }

    private companion object {
        const val TAG = "AudioConverter"
        const val FRAME_PX = 720
    }
}

/** FFmpeg arguments for a conversion, and what FFprobe answers. Free of Android classes, so JVM tests can run it. */
internal object ConvertCommands {
    fun probe(input: File, output: File): List<String> = listOf("-v", "error", "-show_entries",
        "format=duration:format_tags:stream=codec_type,codec_name", "-of", "json", "-o", output.absolutePath, input.absolutePath)

    fun facts(json: String): AudioConverter.Facts {
        val root = JSONObject(json)
        val streams = root.optJSONArray("streams")
        val codec = (0 until (streams?.length() ?: 0)).map { streams!!.getJSONObject(it) }
            .firstOrNull { it.optString("codec_type") == "audio" }?.optString("codec_name", "unknown")
        val format = root.optJSONObject("format")
        val tags = format?.optJSONObject("tags")
        return AudioConverter.Facts(codec, format?.optString("duration")?.toDoubleOrNull()?.times(1000)?.toLong()?.takeIf { it > 0 },
            tags?.keys()?.asSequence()?.associate { it.lowercase() to tags.getString(it) }.orEmpty())
    }

    /** The first sound track of [input] with the file's tags. The pictures and any other track are left out. */
    fun extract(input: File, output: File, copy: Boolean): List<String> = buildList {
        addAll(listOf("-hide_banner", "-nostdin", "-y", "-i", input.absolutePath, "-map", "0:a:0", "-map_metadata", "0"))
        // Clearly above what a video's sound usually has, so converting it costs no quality that can be heard.
        addAll(if (copy) listOf("-c:a", "copy") else listOf("-c:a", "aac", "-b:a", "192k"))
        add(output.absolutePath)
    }

    /** `Title [id].m4a` for `Title [id].mp4`, without the ` (1)` that Android may have added. */
    fun songName(videoName: String): String = videoName.substringBeforeLast('.').replace(Regex("""(\[[A-Za-z0-9_-]+]) \(\d+\)$"""), "$1") + ".m4a"
}
