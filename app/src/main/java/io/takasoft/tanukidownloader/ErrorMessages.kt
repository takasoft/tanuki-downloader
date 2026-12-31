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

/** The part of a download that was running when it failed. [label] is for error reports, which are in English. */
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
 * Finds the [Problem] behind yt-dlp's raw error output, whose text a person can act on, and makes a cleaned copy of
 * that output for the details view and the copied report. Details and report stay in English in every language, like
 * yt-dlp's own words, so whoever helps can read and search them.
 *
 * Access-restricted cases (private, members-only, sign-in, DRM) are reported as unsupported. The
 * app intentionally has no way to work around them. When the cause isn't recognized, the message
 * says so and names the failed step instead of guessing.
 */
object ErrorMessages {
    data class Failure(val problem: Problem, val detail: String?, val step: FailedStep?)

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

    private fun unknownDownload(step: FailedStep?): Problem = when (step) {
        null -> Problem.UNKNOWN
        FailedStep.INFO -> Problem.UNKNOWN_INFO
        FailedStep.DOWNLOAD -> Problem.UNKNOWN_DOWNLOAD
        FailedStep.CONVERT -> Problem.UNKNOWN_CONVERT
        FailedStep.SAVE -> Problem.UNKNOWN_SAVE
    }

    /** The step a line of yt-dlp's normal output shows, or null when it doesn't show one. */
    fun stepAfter(line: String): FailedStep? = when {
        CONVERT_TAGS.any { line.startsWith(it) } -> FailedStep.CONVERT
        line.startsWith("[download]") -> FailedStep.DOWNLOAD
        else -> null
    }

    /**
     * The problem and details for a failure. [raw] is yt-dlp's error stream or the exception
     * message, [output] its last normal lines, and [errorType] the exception class when that helps.
     */
    fun describe(
        raw: String?,
        step: FailedStep?,
        unknown: Problem = unknownDownload(step),
        output: List<String> = emptyList(),
        errorType: String? = null,
    ): Failure {
        val detail = detail(raw, output, errorType)
            ?: "No error text was given${step?.let { " while ${it.label}" }.orEmpty()}."
        return Failure(known(raw) ?: unknown, detail, step)
    }

    fun friendly(raw: String?, fallback: Problem = unknownDownload(null)): Problem = known(raw) ?: fallback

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

    private fun known(raw: String?): Problem? {
        val lower = raw.orEmpty().lowercase()
        return when {
            "drm" in lower -> Problem.DRM
            "private video" in lower -> Problem.PRIVATE_VIDEO
            "members-only" in lower || "join this channel" in lower ->
                Problem.MEMBERS_ONLY
            "sign in to confirm your age" in lower || "age-restricted" in lower ->
                Problem.AGE_RESTRICTED
            "sign in to confirm" in lower || "not a bot" in lower ->
                Problem.SIGN_IN_CHECK
            "playlist type is unviewable" in lower ->
                Problem.PLAYLIST_TYPE
            "playlist does not exist" in lower || "does not exist" in lower && "playlist" in lower ->
                Problem.PLAYLIST_GONE
            "playlist" in lower && "private" in lower -> Problem.PRIVATE_PLAYLIST
            "unable to recognize" in lower ->
                Problem.PLAYLIST_UNREADABLE
            "video unavailable" in lower || "has been removed" in lower ->
                Problem.UNAVAILABLE
            "not available in your country" in lower || "geo" in lower && "restrict" in lower ->
                Problem.REGION
            "http error 429" in lower || "rate-limited" in lower || "too many requests" in lower ->
                Problem.RATE_LIMITED
            "got error" in lower && "http error 5" in lower ->
                Problem.SERVER_STOPPED
            // Retries ran out after the connection dropped mid-download, for example "1000 bytes read, 199000 more expected".
            "got error" in lower || "more expected" in lower || "incompleteread" in lower ||
                "content too short" in lower || "did not get any data blocks" in lower ->
                Problem.DROPPED
            "unable to download webpage" in lower || "failed to resolve" in lower ||
                "network is unreachable" in lower || "timed out" in lower ||
                "connection" in lower && "error" in lower ->
                Problem.NETWORK
            "http error 403" in lower ->
                Problem.REFUSED
            "requested format is not available" in lower ->
                Problem.FORMAT
            "no space left" in lower -> Problem.STORAGE_FULL
            "unable to write data" in lower || "unable to open for writing" in lower ->
                Problem.NOT_WRITTEN
            "postprocessing:" in lower || "conversion failed" in lower ->
                Problem.NOT_CONVERTED
            "produced no file" in lower -> Problem.NO_FILE
            "unsupported url" in lower -> Problem.UNSUPPORTED
            else -> null
        }
    }
}
