package io.takasoft.tanukidownloader

import org.json.JSONObject

/** One playlist item. The custom fields are the user's tag edits from the review list. */
data class PlaylistEntry(
    val title: String,
    val url: String?,
    val customTitle: String? = null,
    val customArtist: String? = null,
    val customAlbum: String? = null,
)

data class PlaylistSelection(
    val entries: List<PlaylistEntry>,
    val selected: Set<Int> = selectableEntries(entries),
    /** True when a mix was cut off at [PlaylistLinks.MIX_LIMIT] items. */
    val capped: Boolean = false,
    /** The playlist's own title, written into each file's grouping tag. */
    val title: String? = null,
    /** The YouTube playlist ID. */
    val id: String? = null,
) {
    val allSelected: Boolean get() = selected == selectableEntries(entries)

    fun toggle(index: Int): PlaylistSelection {
        if (entries.getOrNull(index)?.url == null) return this
        return copy(selected = if (index in selected) selected - index else selected + index)
    }

    fun toggleAll(): PlaylistSelection =
        copy(selected = if (allSelected) emptySet() else selectableEntries(entries))

    fun selectedEntries(): List<PlaylistEntry> = entries.filterIndexed { index, entry ->
        index in selected && entry.url != null
    }

    fun selectedUrls(): List<String> = selectedEntries().mapNotNull { it.url }

    /** Selected entries with their index in the whole playlist, which gives each one its position. */
    fun selectedIndexed(): List<Pair<Int, PlaylistEntry>> =
        entries.withIndex().filter { it.index in selected && it.value.url != null }.map { it.index to it.value }

    companion object {
        private fun selectableEntries(entries: List<PlaylistEntry>): Set<Int> =
            entries.indices.filter { entries[it].url != null }.toSet()
    }
}

internal object Playlist {
    private val videoId = Regex("[A-Za-z0-9_-]{11}")

    fun parse(json: String): PlaylistSelection {
        val playlist = JSONObject(json)
        val entries = playlist.getJSONArray("entries")
        val items = List(entries.length()) { index ->
            val entry = entries.optJSONObject(index)
            val title = (entry?.opt("title") as? String)?.takeIf { it.isNotBlank() } ?: "Item ${index + 1}"
            val id = (entry?.opt("id") as? String)?.takeIf { videoId.matches(it) }
            // Use only canonical YouTube video links, never URLs supplied by a playlist entry.
            PlaylistEntry(title, id?.let { "https://www.youtube.com/watch?v=$it" })
        }
        return PlaylistSelection(items, title = (playlist.opt("title") as? String)?.trim()?.takeIf { it.isNotEmpty() },
            id = (playlist.opt("id") as? String)?.takeIf { it.isNotBlank() })
    }
}
