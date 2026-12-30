package io.takasoft.tanukidownloader

/**
 * Splits pasted or shared text that holds several links into single-video downloads.
 *
 * Text with zero or one link is not a batch and keeps the existing single-link flow, including
 * playlist review. In a batch, playlist links are skipped because reviewing several playlists at
 * once would need a separate selection step. Each rejected, duplicate, or playlist link gets its
 * own notice so nothing disappears silently.
 */
data class BatchPlan(val urls: List<String>, val notices: List<String>, /** Video IDs that only waited until now. */ val started: List<String> = emptyList()) {
    val summary: String get() = summary(wait = false)

    /** What happened to the links. With [wait], they were added to the queue without starting. */
    fun summary(wait: Boolean): String {
        val count = urls.size + started.size
        val downloads = "$count download${if (count == 1) "" else "s"}"
        return buildString {
            append(when {
                count == 0 -> "Nothing was queued."
                wait -> "Added $downloads to the queue."
                else -> "Queued $downloads in order."
            })
            if (notices.isNotEmpty()) {
                append(" Skipped ${notices.size}:")
                notices.forEach { append("\n• ").append(it) }
            }
        }
    }
}

object DownloadBatch {
    /** True when the text has more than one http(s) link and should be queued as a batch. */
    fun isBatch(text: String?): Boolean = LinkParser.links(text).size > 1

    /**
     * Keeps valid single-video links in input order. [alreadyQueued] holds video IDs that are
     * waiting or downloading in the same format, so pasting the same list twice does not queue
     * duplicates. Links to videos in [waiting] start the entries that they already have.
     */
    fun plan(text: String?, alreadyQueued: Set<String> = emptySet(), waiting: Set<String> = emptySet()): BatchPlan {
        val started = mutableListOf<String>()
        val urls = mutableListOf<String>()
        val notices = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (raw in LinkParser.links(text)) {
            when (val link = LinkParser.parse(raw)) {
                is LinkResult.Invalid -> notices += "$raw: ${link.reason}"
                is LinkResult.Valid -> when {
                    link.isPlaylist -> notices += "${link.url}: Playlists are not queued in a batch. Paste the playlist on its own to review it."
                    else -> {
                        val id = checkNotNull(LinkParser.videoId(link.url))
                        when {
                            !seen.add(id) -> notices += "${link.url}: Duplicate of an earlier link."
                            id in waiting -> started += id
                            id in alreadyQueued -> notices += "${link.url}: Already in the queue."
                            else -> urls += link.url
                        }
                    }
                }
            }
        }
        return BatchPlan(urls, notices, started)
    }
}
