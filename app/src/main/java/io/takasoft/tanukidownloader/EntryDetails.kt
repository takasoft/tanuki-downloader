package io.takasoft.tanukidownloader

import kotlin.math.floor
import kotlin.math.roundToInt

/** What a download queue entry says about its video and how its download goes. Free of Android classes, so JVM tests can run it. */
internal object EntryDetails {
    /**
     * The saved file's own title first, because its tags are what a player shows. Android doesn't read the tags of every
     * type, such as WebM, and then gives the file's name, which ends with the video's ID.
     */
    fun title(item: DownloadItem): String {
        val file = item.saved
        val own = file?.title?.takeUnless { OutputFiles.videoIdFromName(file.displayName) != null && it == file.displayName.substringBeforeLast('.') }
        return listOfNotNull(own, item.title, item.pageTitle, file?.title, file?.displayName).firstOrNull { it.isNotBlank() } ?: item.url
    }

    /** The artist, or the channel when no artist is known. A playlist has neither. */
    fun artist(item: DownloadItem): String? =
        if (item.itemCount > 1) null
        else listOfNotNull(item.saved?.artist, item.request?.sources?.singleOrNull()?.artist, item.channel)
            .firstOrNull { it.isNotBlank() }

    /** The site that the entry is from, and for a converted song that it was made from a video. */
    fun origin(item: DownloadItem, words: Words): List<String> = listOfNotNull(LinkParser.shownSite(item.url),
        if (item.source == LinkSource.CONVERTED) words.text(R.string.source_converted) else null)

    /**
     * Length, size, and format, for example `3:45`, `48 MB`, `1080p`. Unknown parts are left out. A
     * finished file's values are its own, never what the page said. A playlist's length and size are the
     * totals of its saved files.
     */
    fun facts(item: DownloadItem, words: Words): List<String> {
        val file = item.saved
        val playlist = item.itemCount > 1
        val duration = if (file != null && !playlist) file.durationMs else item.durationMs
        val bytes = if (file != null && !playlist) file.sizeBytes else item.sizeBytes
        return listOfNotNull(
            if (playlist) words.count(R.plurals.playlist_items, item.itemCount) else null,
            duration?.let { (it + 500) / 1000 }?.takeIf { it > 0 }?.let(LinkPreviews::duration),
            bytes?.takeIf { it > 0 }?.let(words::size),
            format(item, words),
        )
    }

    private fun format(item: DownloadItem, words: Words): String {
        val extension = item.saved?.displayName?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() }?.uppercase()
        if (item.kind == MediaKind.AUDIO) return words.text(R.string.audio_file, extension ?: "M4A")
        return item.saved?.resolution?.let(::resolutionLabel)
            ?: if (extension != null) words.text(R.string.video_file, extension)
            else words.text(R.string.video_in_quality, words.quality(item.videoQuality))
    }

    /**
     * What the entry is doing or how it ended, or null when there is nothing to add to a saved file. [startOnWifi] tells
     * whether waiting entries start on Wi-Fi, and [connection] why they don't yet.
     */
    fun status(item: DownloadItem, words: Words, startOnWifi: Boolean = true, connection: Connection = Connection()): String? = when (item.phase) {
        Phase.Waiting -> waiting(item, words, startOnWifi, connection)
        Phase.Queued -> words.text(R.string.status_queued)
        Phase.Preparing -> words.text(R.string.status_starting)
        Phase.Downloading -> if (item.itemCount > 1) playlistProgress(item, words) else downloading(item, words)
        Phase.Processing -> when {
            item.note == Note.NAMING -> words.text(R.string.status_naming)
            item.source == LinkSource.CONVERTED && item.progress >= 0f -> words.text(R.string.status_converting, words.percent(floor(item.progress)))
            else -> words.text(R.string.status_processing)
        }
        Phase.Saving -> words.text(R.string.status_saving)
        Phase.Cancelling -> words.text(R.string.status_cancelling)
        Phase.Cancelled -> stopped(item, words, R.string.status_cancelled, R.string.status_cancelled_saved)
        Phase.Interrupted -> stopped(item, words, R.string.status_interrupted, R.string.status_interrupted_saved)
        Phase.Failed -> when (item.note) {
            Note.COUNTED -> summary(item, words)
            Note.REPLACED -> words.text(R.string.status_replaced)
            else -> stopped(item, words, R.string.status_failed, R.string.status_saved_of)
        }
        Phase.Done -> when {
            item.note == Note.EXISTING ->
                words.text(if (item.source == LinkSource.CONVERTED) R.string.status_existing_song else R.string.status_existing)
            item.note == Note.DUPLICATE -> words.text(R.string.status_duplicate)
            item.itemCount > 1 -> summary(item, words)
            // The folder is in the details, and the lines about the playlist's name say the rest.
            item.saved != null || item.itemCount == 0 -> null
            else -> words.text(R.string.saved)
        }
    }

    /** What a waiting item waits for, and how much of a playlist is already done. */
    private fun waiting(item: DownloadItem, words: Words, startOnWifi: Boolean, connection: Connection): String {
        val reason = words.text(when {
            // On Wi-Fi that is fine, it only waits while an update is being installed.
            !startOnWifi || connection.ready -> R.string.waiting_for_start
            connection.metered -> R.string.waiting_on_metered_wifi
            connection.offline -> R.string.waiting_for_internet
            else -> R.string.waiting_for_wifi
        })
        val done = item.savedCount + item.skippedCount
        return if (done == 0) reason else words.sentences(listOf(reason, words.text(R.string.waiting_done, done, item.itemCount)))
    }

    private fun downloading(item: DownloadItem, words: Words): String {
        val transfer = item.transfer
        // Without a known size there is no percentage, and the download may never end.
        if (transfer?.received != null) return words.text(R.string.status_downloading_so_far, words.size(transfer.received))
        val percent = words.percent(item.progress.coerceAtLeast(0f), digits = 1)
        val progress = when {
            transfer?.bytes == null -> words.text(R.string.status_downloading, percent)
            transfer.estimated -> words.text(R.string.status_downloading_of_about, percent, words.size(transfer.bytes))
            else -> words.text(R.string.status_downloading_of, percent, words.size(transfer.bytes))
        }
        val left = transfer?.secondsLeft?.takeIf { it > 0 }?.let { words.text(R.string.status_time_left, DownloadViewModel.formatEta(it)) }
        return listOfNotNull(progress, left).joinToString(" · ")
    }

    private fun playlistProgress(item: DownloadItem, words: Words): String {
        val action = when {
            item.source == LinkSource.CONVERTED -> words.text(R.string.converting)
            item.running > 1 -> words.text(R.string.status_at_once, item.running)
            else -> words.text(R.string.downloading)
        }
        return action + " · " + words.text(R.string.downloads_done, item.savedCount + item.skippedCount + item.failedCount, item.itemCount)
    }

    private fun stopped(item: DownloadItem, words: Words, nothing: Int, some: Int) =
        if (item.savedCount == 0) words.text(nothing) else words.text(some, item.savedCount, item.itemCount)

    private fun summary(item: DownloadItem, words: Words) = words.sentences(listOfNotNull(
        words.text(R.string.status_saved_of, item.savedCount, item.itemCount),
        if (item.skippedCount > 0) words.text(R.string.status_skipped, item.skippedCount) else null,
        if (item.failedCount > 0) words.text(R.string.status_failed_count, item.failedCount) else null))

    /**
     * `1920 × 1080` as `1080p`. YouTube names a wide film by the 16:9 frame it fits in, so 1920 × 800 is
     * also 1080p, and an upright video by its width. The exact size is in the entry's details.
     */
    fun resolutionLabel(resolution: String): String {
        val (long, short) = resolution.split(" × ").mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 }
            ?.sortedDescending() ?: return resolution
        return "${maxOf(short, (long * 9 / 16.0).roundToInt())}p"
    }

    /**
     * The full size in a yt-dlp progress line such as `[download]  45.3% of ~  5.20MiB at ...`, in
     * bytes, and whether yt-dlp marked it as an estimate.
     */
    fun totalSize(line: String): Pair<Long, Boolean>? {
        val (estimate, number, unit) = TOTAL.find(line)?.destructured ?: return null
        return bytes(number, unit)?.let { it to estimate.isNotEmpty() }
    }

    /** What has arrived of a file whose size the server doesn't tell, such as `[download]   1.00MiB at  500.00KiB/s (00:00:02)`. */
    fun receivedSize(line: String): Long? = RECEIVED.find(line)?.destructured?.let { (number, unit) -> bytes(number, unit) }

    private fun bytes(number: String, unit: String): Long? {
        val factor = when (unit) {
            "KiB" -> 1L shl 10
            "MiB" -> 1L shl 20
            "GiB" -> 1L shl 30
            "TiB" -> 1L shl 40
            else -> 1L
        }
        return number.toDoubleOrNull()?.let { (it * factor).toLong() }
    }

    private val TOTAL = Regex("""% of\s+(~?)\s*([\d.]+)(B|KiB|MiB|GiB|TiB)\b""")
    private val RECEIVED = Regex("""^\[download]\s+([\d.]+)(B|KiB|MiB|GiB|TiB)\s+at\b""")
}
