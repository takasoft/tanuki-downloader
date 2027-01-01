package io.takasoft.tanukidownloader

/**
 * Splits pasted or shared text that holds several links into single-video downloads.
 *
 * Text with zero or one link is not a batch and keeps the existing single-link flow, including
 * playlist review. In a batch, playlist links are skipped because reviewing several playlists at
 * once would need a separate selection step. Each rejected, duplicate, or playlist link gets its
 * own notice so nothing disappears silently.
 */
data class BatchPlan(val urls: List<String>, val skipped: List<SkippedLink>, /** What only waited until now, by [LinkParser.itemId]. */ val started: List<String> = emptyList()) {
    /** What happened to the links. With [wait], they were added to the queue without starting. */
    fun result(wait: Boolean = false) = BatchResult(urls.size + started.size, wait, skipped)
}

object DownloadBatch {
    /** True when the text has more than one http(s) link and should be queued as a batch. */
    fun isBatch(text: String?): Boolean = LinkParser.links(text).size > 1

    /**
     * Keeps valid single-video links in input order. [alreadyQueued] holds the [LinkParser.itemId]s that are
     * waiting or downloading in the same format, so pasting the same list twice does not queue
     * duplicates. Links to videos in [waiting] start the entries that they already have.
     */
    fun plan(text: String?, alreadyQueued: Set<String> = emptySet(), waiting: Set<String> = emptySet()): BatchPlan {
        val started = mutableListOf<String>()
        val urls = mutableListOf<String>()
        val skipped = mutableListOf<SkippedLink>()
        val seen = mutableSetOf<String>()
        for (raw in LinkParser.links(text)) {
            when (val link = LinkParser.parse(raw)) {
                is LinkResult.Invalid -> skipped += SkippedLink(raw, link.reason)
                is LinkResult.Valid -> when {
                    link.isPlaylist -> skipped += SkippedLink(link.url, Problem.BATCH_PLAYLIST)
                    else -> {
                        val id = checkNotNull(LinkParser.itemId(link.url))
                        when {
                            !seen.add(id) -> skipped += SkippedLink(link.url, Problem.REPEATED_LINK)
                            id in waiting -> started += id
                            id in alreadyQueued -> skipped += SkippedLink(link.url, Problem.ALREADY_QUEUED)
                            else -> urls += link.url
                        }
                    }
                }
            }
        }
        return BatchPlan(urls, skipped, started)
    }
}
