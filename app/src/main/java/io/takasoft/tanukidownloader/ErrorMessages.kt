package io.takasoft.tanukidownloader

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Runs [read] on its own coroutine and returns null after [timeoutMs] even if [read] is still stuck,
 * for example waiting on a lock that ignores interrupts. `withTimeoutOrNull` around blocking code
 * alone can't do that, because it only returns once the blocking call does. A stuck read keeps going
 * in the background and its result is dropped.
 */
internal suspend fun <T> readWithin(
    timeoutMs: Long,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    read: () -> T,
): T? {
    val pending = CoroutineScope(dispatcher).async { read() }
    return withTimeoutOrNull(timeoutMs) { pending.await() } ?: run { pending.cancel(); null }
}

/** The part of a download that was running when it failed, in the words the app shows. */
enum class FailedStep(val label: String) {
    INFO("getting the video info"),
    DOWNLOAD("downloading"),
    CONVERT("converting"),
    SAVE("saving"),
}

/**
 * A yt-dlp run that failed, with the step it reached and its last normal output lines. yt-dlp's
 * own exception keeps only its error stream, which can be just `ERROR:`, so the output adds context.
 */
class DownloadStepFailure(val step: FailedStep, val output: List<String>, cause: Throwable) :
    Exception(cause.message, cause)

/**
 * The last lines yt-dlp printed and the step they show. yt-dlp calls back from its own thread, so
 * this is synchronized. Only the last [limit] lines are kept.
 */
class OutputLog(private val limit: Int = 30) {
    private val lines = ArrayDeque<String>()
    var step: FailedStep = FailedStep.INFO
        @Synchronized get
        private set

    @Synchronized
    fun add(line: String) {
        val text = line.trim()
        if (text.isEmpty()) return
        lines.addLast(text)
        while (lines.size > limit) lines.removeFirst()
        val next = ErrorMessages.stepAfter(text)
        if (next != null && next > step) step = next
    }

    @Synchronized
    fun lines(): List<String> = lines.toList()
}

/**
 * Turns yt-dlp's raw error output into a short message a person can act on, and a cleaned copy of
 * that output for the details view and the copied report.
 *
 * Access-restricted cases (private, members-only, sign-in, DRM) are reported as unsupported. The
 * app intentionally has no way to work around them. When the cause isn't recognized, the message
 * says so and names the failed step instead of guessing.
 */
object ErrorMessages {
    data class Failure(val message: String, val detail: String, val step: FailedStep?)

    const val UNKNOWN_PREVIEW = "Could not load the video details. The reason isn't clear."
    const val UNKNOWN_PLAYLIST = "Could not load this playlist. The reason isn't clear. Try again later."

    private const val MAX_LINES = 15
    private const val MAX_LINE = 300
    private const val MAX_TOTAL = 1500

    private val CONVERT_TAGS = listOf("[ExtractAudio]", "[Merger]", "[FixupM4a]", "[Metadata]", "[ffmpeg]",
        "[EmbedThumbnail]", "[ThumbnailsConvertor]", "[VideoConvertor]", "[VideoRemuxer]")
    private val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]")
    private val URL = Regex("https?://[^\\s\"'<>()]+")
    private val PRIVATE_PATH = Regex(
        "(?:/data/(?:user(?:_de)?/\\d+|data)|/storage/emulated/\\d+|/storage/self/primary|/sdcard)/[^\\s\"':;,]*")
    private val SECRET = Regex(
        "(?i)\\b(cookies?|authorization|bearer|token|po_token|visitor_data|sapisid|password|key)(\\s*[=:]\\s*)[^\\s&,;]+")
    private val YOUTUBE_HOST = Regex("(?:^|\\.)(?:youtube\\.com|youtu\\.be|youtube-nocookie\\.com)$")

    fun unknownDownload(step: FailedStep?): String =
        "Download failed${step?.let { " while ${it.label}" }.orEmpty()}. The reason isn't clear. " +
            "Tap Retry. If it keeps failing, use Copy error details to report it."

    /** The step a line of yt-dlp's normal output shows, or null when it doesn't show one. */
    fun stepAfter(line: String): FailedStep? = when {
        CONVERT_TAGS.any { line.startsWith(it) } -> FailedStep.CONVERT
        line.startsWith("[download]") -> FailedStep.DOWNLOAD
        else -> null
    }

    /**
     * The message and details for a failure. [raw] is yt-dlp's error stream or the exception
     * message, [output] its last normal lines, and [errorType] the exception class when that helps.
     */
    fun describe(
        raw: String?,
        step: FailedStep?,
        unknown: String = unknownDownload(step),
        output: List<String> = emptyList(),
        errorType: String? = null,
    ): Failure {
        val detail = detail(raw, output, errorType)
            ?: "No error text was given${step?.let { " while ${it.label}" }.orEmpty()}."
        return Failure(known(raw) ?: unknown, detail, step)
    }

    fun friendly(raw: String?, fallback: String = unknownDownload(null)): String = known(raw) ?: fallback

    /**
     * yt-dlp's error and the lines that explain it, cleaned for showing and sharing. yt-dlp prints
     * warnings before the last `ERROR:` line, and some errors continue on the following lines. A
     * download that runs out of retries prints `ERROR: \r[download] Got error: ...`, so the text
     * after a carriage return belongs to the error. When the error itself is empty, earlier
     * warnings or output are kept instead. Returns null only when nothing at all is known.
     */
    fun detail(raw: String?, output: List<String> = emptyList(), errorType: String? = null): String? {
        val lines = cleanLines(raw)
        val error = lines.indexOfLast { it.startsWith("ERROR:") }
        val result = mutableListOf<String>()
        var explained = true
        if (error >= 0) {
            val body = listOfNotNull(lines[error].removePrefix("ERROR:").trim().ifEmpty { null }) +
                lines.drop(error + 1)
            if (body.isNotEmpty()) {
                result += "ERROR: ${body.first()}"
                result += body.drop(1)
            } else {
                explained = false
                result += "ERROR: (yt-dlp gave no message)"
                val earlier = lines.take(error).filterNot { it.startsWith("ERROR:") }.takeLast(3)
                    .ifEmpty { hints(output) }
                if (earlier.isNotEmpty()) result += listOf("Earlier output:") + earlier
            }
        } else if (lines.isNotEmpty()) {
            // An uncaught Python error ends with its type and message, with no ERROR: line.
            result += lines.takeLast(4)
        } else {
            explained = false
            val earlier = hints(output)
            if (earlier.isNotEmpty()) result += listOf("yt-dlp gave no error text. Earlier output:") + earlier
        }
        if (errorType != null && (!explained || result.isEmpty())) result += "Error type: $errorType"
        if (result.isEmpty()) return null
        return bound(result.map { redact(it) })
    }

    /**
     * Plain text a person can paste into a message or an issue. It holds no account data, and
     * links and paths are cleaned the same way as the details.
     */
    fun report(
        message: String,
        detail: String?,
        link: String?,
        format: String?,
        step: FailedStep?,
        appVersion: String,
        ytDlpVersion: String?,
        failedAt: Long?,
    ): String = buildList {
        add("Tanuki Downloader error report")
        add("Message: $message")
        link?.let { add("Link: ${redact(it.trim())}") }
        format?.let { add("Format: $it") }
        step?.let { add("Failed while: ${it.label}") }
        failedAt?.let { add("When: ${Instant.ofEpochMilli(it).truncatedTo(ChronoUnit.MINUTES)}") }
        add("App version: $appVersion")
        add("yt-dlp version: ${ytDlpVersion ?: "unknown"}")
        add("Details:")
        add(detail ?: "none")
    }.joinToString("\n")

    /** Removes signed media links, private file paths, and anything that looks like a credential. */
    fun redact(text: String): String = text
        .replace(URL) { cleanUrl(it.value) }
        .replace(PRIVATE_PATH) { "…/" + it.value.trimEnd('/').substringAfterLast('/') }
        .replace(SECRET) { "${it.groupValues[1]}${it.groupValues[2]}[removed]" }

    /** YouTube page links keep only the video and playlist IDs. Other links keep only their host. */
    private fun cleanUrl(url: String): String {
        val scheme = url.substringBefore("://")
        val rest = url.substringAfter("://")
        val host = rest.takeWhile { it != '/' && it != '?' && it != '#' }
        if (!YOUTUBE_HOST.containsMatchIn(host.substringBefore(':').lowercase())) return "$scheme://$host/[link removed]"
        val path = rest.drop(host.length).substringBefore('#').substringBefore('?')
        val kept = rest.substringAfter('?', "").substringBefore('#').split('&')
            .filter { it.substringBefore('=') in setOf("v", "list") }
        return "$scheme://$host$path" + if (kept.isEmpty()) "" else kept.joinToString("&", prefix = "?")
    }

    /** yt-dlp output split into lines. A lone carriage return also starts a new line. */
    private fun cleanLines(raw: String?): List<String> =
        raw.orEmpty().replace(ANSI, "").split("\r\n", "\n", "\r").map { it.trim() }.filter { it.isNotEmpty() }

    /** The normal output lines most likely to explain a failure: retries and warnings, else the last lines. */
    private fun hints(output: List<String>): List<String> {
        val lines = output.flatMap { cleanLines(it) }
        return lines.filter { "Got error" in it || it.startsWith("WARNING:") || it.startsWith("ERROR:") }.takeLast(3)
            .ifEmpty { lines.takeLast(3) }
    }

    private fun bound(lines: List<String>): String {
        val capped = lines.take(MAX_LINES).map { if (it.length > MAX_LINE) it.take(MAX_LINE) + "…" else it }
        val more = if (lines.size > MAX_LINES) "\n… ${lines.size - MAX_LINES} more lines" else ""
        val text = capped.joinToString("\n")
        return if (text.length > MAX_TOTAL) text.take(MAX_TOTAL) + "…" else text + more
    }

    private fun known(raw: String?): String? {
        val lower = raw.orEmpty().lowercase()
        return when {
            "drm" in lower -> "This video is DRM protected and can't be downloaded."
            "private video" in lower -> "This video is private."
            "members-only" in lower || "join this channel" in lower ->
                "This video is for channel members only."
            "sign in to confirm your age" in lower || "age-restricted" in lower ->
                "This video is age-restricted and needs a signed-in account, which this app doesn't use."
            "sign in to confirm" in lower || "not a bot" in lower ->
                "YouTube asked for a sign-in check. This app doesn't sign in. Try again later."
            "playlist type is unviewable" in lower ->
                "YouTube doesn't let apps open this kind of playlist. Open it in YouTube, play a song from it, " +
                    "and share that song, or use a regular playlist."
            "playlist does not exist" in lower || "does not exist" in lower && "playlist" in lower ->
                "This playlist doesn't exist, or it's private."
            "playlist" in lower && "private" in lower -> "This playlist is private."
            "unable to recognize" in lower ->
                "This playlist couldn't be read. It may be private, or a type this app doesn't support."
            "video unavailable" in lower || "has been removed" in lower ->
                "This video is unavailable."
            "not available in your country" in lower || "geo" in lower && "restrict" in lower ->
                "This video isn't available in your region."
            "http error 429" in lower || "rate-limited" in lower || "too many requests" in lower ->
                "YouTube is limiting requests from this connection. Wait a while, then tap Retry."
            "got error" in lower && "http error 5" in lower ->
                "YouTube's server stopped responding during the download. Tap Retry."
            // Retries ran out after the connection dropped mid-download, for example "1000 bytes read, 199000 more expected".
            "got error" in lower || "more expected" in lower || "incompleteread" in lower ||
                "content too short" in lower || "did not get any data blocks" in lower ->
                "The connection dropped during the download and didn't recover. Check your connection, then tap Retry."
            "unable to download webpage" in lower || "failed to resolve" in lower ||
                "network is unreachable" in lower || "timed out" in lower ||
                "connection" in lower && "error" in lower ->
                "Network error. Check your connection and try again."
            "http error 403" in lower ->
                "YouTube refused the download. This often passes on its own, and the downloader updates " +
                    "itself daily. Try again later."
            "requested format is not available" in lower ->
                "The selected format is unavailable. Try switching between video and audio or choosing a higher video quality."
            "no space left" in lower -> "The phone is out of storage space."
            "unable to write data" in lower || "unable to open for writing" in lower ->
                "Couldn't write the download to the phone's storage. Check free space, then tap Retry."
            "postprocessing:" in lower || "conversion failed" in lower ->
                "Couldn't convert the downloaded file. Tap Retry, or try the other format."
            "produced no file" in lower -> "The download finished, but no file was made. Tap Retry."
            "unsupported url" in lower -> "That link isn't supported."
            else -> null
        }
    }
}
