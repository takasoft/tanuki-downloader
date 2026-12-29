package io.takasoft.tanukidownloader

import kotlin.math.roundToInt

/** What a download queue entry says about its video. Free of Android classes, so JVM tests can run it. */
internal object EntryDetails {
    /** The saved file's own title first, because its tags are what a player shows. */
    fun title(item: DownloadItem): String =
        listOfNotNull(item.saved?.title, item.title, item.pageTitle, item.saved?.displayName).firstOrNull { it.isNotBlank() }
            ?: item.url

    /** The artist, or the channel when no artist is known. A playlist has neither. */
    fun artist(item: DownloadItem): String? =
        if (item.itemCount > 1) null
        else listOfNotNull(item.saved?.artist, item.request?.sources?.singleOrNull()?.artist, item.channel)
            .firstOrNull { it.isNotBlank() }

    /**
     * Length, size, and format, for example `3:45`, `48 MB`, `1080p`. Unknown parts are left out. A
     * finished file's values are its own, never what the page said. A playlist's length and size are the
     * totals of its saved files. [size] and [items] turn a number into text.
     */
    fun facts(item: DownloadItem, size: (Long) -> String, items: (Int) -> String): List<String> {
        val file = item.saved
        val playlist = item.itemCount > 1
        val duration = if (file != null && !playlist) file.durationMs else item.durationMs
        val bytes = if (file != null && !playlist) file.sizeBytes else item.sizeBytes
        return listOfNotNull(
            if (playlist) items(item.itemCount) else null,
            duration?.let { (it + 500) / 1000 }?.takeIf { it > 0 }?.let(LinkPreviews::duration),
            bytes?.takeIf { it > 0 }?.let(size),
            format(item),
        )
    }

    private fun format(item: DownloadItem): String {
        val extension = item.saved?.displayName?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() }?.uppercase()
        if (item.kind == MediaKind.AUDIO) return "Audio (${extension ?: "M4A"})"
        return item.saved?.resolution?.let(::resolutionLabel)
            ?: if (extension != null) "Video ($extension)" else formatName(item.kind, item.videoQuality)
    }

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
        val factor = when (unit) {
            "KiB" -> 1L shl 10
            "MiB" -> 1L shl 20
            "GiB" -> 1L shl 30
            "TiB" -> 1L shl 40
            else -> 1L
        }
        return number.toDoubleOrNull()?.let { (it * factor).toLong() to estimate.isNotEmpty() }
    }

    private val TOTAL = Regex("""% of\s+(~?)\s*([\d.]+)(B|KiB|MiB|GiB|TiB)\b""")
}
