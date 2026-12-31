package io.takasoft.tanukidownloader

import android.net.Uri
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.Normalizer
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** One playlist item. The custom fields are the user's tag edits from the playlist page. */
data class PlaylistEntry(
    /** Null when the listing has none, see [name]. */
    val title: String?,
    /** The canonical watch link, or null when the video can't be downloaded. */
    val url: String?,
    val customTitle: String? = null,
    val customArtist: String? = null,
    val customAlbum: String? = null,
    /** Null when the listing doesn't say, which older yt-dlp versions never do. */
    val channel: String? = null,
    val durationSeconds: Long? = null,
) {
    val videoId: String? get() = url?.substringAfter("v=")
    /** What the page calls it. Without any title, that is its place in the playlist, from its [index]. */
    internal fun name(index: Int, words: Words): String = customTitle ?: when {
        title == null -> words.text(R.string.unnamed_song, index + 1)
        // YouTube puts these in place of the title, and the app asks for them in English.
        url == null && title == Playlist.PRIVATE -> words.text(R.string.private_video)
        url == null && title == Playlist.DELETED -> words.text(R.string.deleted_video)
        else -> title
    }
    val edited: Boolean get() = customTitle != null || customArtist != null || customAlbum != null
}

/**
 * The playlist page's content and what the user has done with it.
 *
 * Checked items are the ones that download. Every item that isn't saved yet starts checked. [choices] holds
 * only what the user checked or unchecked, so another format, or a download that finishes meanwhile, updates
 * the rest and leaves those alone. A saved item can only be checked with [overwrite] on, because nothing would
 * be downloaded otherwise. The saved items that don't download get the playlist's name, see [namedIndexed].
 */
data class PlaylistSelection(
    val entries: List<PlaylistEntry>,
    val choices: Map<Int, Boolean> = emptyMap(),
    /** The videos that are already in the save folders, by format. */
    val savedIds: Map<MediaKind, Set<String>> = emptyMap(),
    /** Saved files whose own picture is shown, so those need no network. */
    val pictures: Map<String, Uri> = emptyMap(),
    /** True when a mix was cut off at [PlaylistLinks.MIX_LIMIT] items. */
    val capped: Boolean = false,
    /** The playlist's own title, written into each file's grouping tag. */
    val title: String? = null,
    /** The YouTube playlist ID. */
    val id: String? = null,
    val channel: String? = null,
    /** The search text. It only filters what is shown and never changes what is checked. */
    val query: String = "",
    /** Whether saved items may be downloaded again. It is the main screen's choice, so it is kept there. */
    val overwrite: Boolean = false,
) {
    fun isSaved(index: Int, kind: MediaKind): Boolean = entries[index].videoId in savedIds[kind].orEmpty()

    /** Whether the item can be checked. */
    fun canDownload(index: Int, kind: MediaKind): Boolean = entries[index].url != null && (overwrite || !isSaved(index, kind))

    fun selected(kind: MediaKind): Set<Int> = entries.indices.filterTo(LinkedHashSet()) { index ->
        canDownload(index, kind) && (choices[index] ?: !isSaved(index, kind))
    }

    /** Selected entries with their index in the whole playlist, which gives each one its position. */
    fun selectedIndexed(kind: MediaKind): List<Pair<Int, PlaylistEntry>> = selected(kind).map { it to entries[it] }

    /** The playlist's name as it goes into a file's tags, or null when it has none. */
    val tagName: String? get() = title?.let(PlaylistGrouping::cleanName)?.ifEmpty { null }

    /** Saved entries that don't download, with their index. They only get the playlist's name. */
    fun namedIndexed(kind: MediaKind): List<Pair<Int, PlaylistEntry>> {
        if (tagName == null) return emptyList()
        val selected = selected(kind)
        return entries.indices.filter { isSaved(it, kind) && it !in selected }.map { it to entries[it] }
    }

    fun toggle(index: Int, kind: MediaKind): PlaylistSelection {
        if (index !in entries.indices || !canDownload(index, kind)) return this
        return copy(choices = choices + (index to (index !in selected(kind))))
    }

    /** The items that match the search, by index. Without a search, all of them. */
    fun shown(): List<Int> {
        val words = searchable(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return entries.indices.toList()
        return entries.indices.filter { index ->
            val entry = entries[index]
            val text = searchable(listOfNotNull(entry.title, entry.customTitle, entry.channel, entry.customArtist, entry.customAlbum)
                .joinToString(" "))
            words.all { it in text }
        }
    }

    /** The shown items that can be checked. */
    fun shownAvailable(kind: MediaKind) = shown().filter { canDownload(it, kind) }

    fun allShownSelected(kind: MediaKind): Boolean =
        shownAvailable(kind).let { shown -> shown.isNotEmpty() && selected(kind).containsAll(shown) }

    /** Checks every shown item, or unchecks them when all are checked. Items hidden by a search keep their state. */
    fun toggleShown(kind: MediaKind): PlaylistSelection {
        val check = !allShownSelected(kind)
        return copy(choices = choices + shownAvailable(kind).associateWith { check })
    }

    /** Checks exactly the shown items that aren't saved yet, in this format and after a switch to the other. */
    fun newOnly(): PlaylistSelection = copy(choices = choices - shown().toSet())

    /** Whether leaving the page would lose anything the user did. */
    fun changed(kind: MediaKind): Boolean =
        entries.any { it.edited } || choices.any { (index, checked) -> canDownload(index, kind) && checked == isSaved(index, kind) }

    /** The length of everything that can be downloaded, or null when no length is known. */
    val totalSeconds: Long? get() = entries.filter { it.url != null }.mapNotNull { it.durationSeconds }
        .takeIf { it.isNotEmpty() }?.sum()

    /** Whether [totalSeconds] leaves something out, such as a live stream. */
    val totalIsPartial: Boolean get() = entries.any { it.url != null && it.durationSeconds == null }

    private companion object {
        /** NFKC makes full-width letters and half-width kana match their usual forms. */
        fun searchable(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
    }
}

internal object Playlist {
    private val videoId = Regex("[A-Za-z0-9_-]{11}")
    private val topic = Regex("""\s+-\s+Topic$""")

    /** What YouTube lists in place of the title. yt-dlp asks for English, so this doesn't depend on the phone. */
    const val PRIVATE = "[Private video]"
    const val DELETED = "[Deleted video]"

    /** Far longer than any upload. Larger numbers are mistakes. */
    private const val MAX_SECONDS = 31L * 24 * 60 * 60

    /**
     * Reads yt-dlp's flat listing. Only the entries' titles, IDs, channels, and lengths are used. Pictures
     * are found by video ID, so no address from the page is ever opened.
     */
    fun parse(json: String): PlaylistSelection {
        val playlist = JSONObject(json)
        val entries = playlist.getJSONArray("entries")
        val items = List(entries.length()) { index ->
            val entry = entries.optJSONObject(index)
            val title = entry?.text("title")
            val id = (entry?.opt("id") as? String)?.takeIf { videoId.matches(it) }
            val channel = entry?.channel()
            val duration = (entry?.opt("duration") as? Number)?.toLong()?.takeIf { it in 1..MAX_SECONDS }
            // Private and deleted videos keep their ID, but have nothing else.
            val gone = (title == PRIVATE || title == DELETED) && channel == null && duration == null
            // Use only canonical YouTube video links, never URLs supplied by a playlist entry.
            PlaylistEntry(title, id?.takeUnless { gone }?.let { "https://www.youtube.com/watch?v=$it" },
                channel = channel, durationSeconds = duration)
        }
        // An album lists no channel of its own, but all its songs have the same one.
        val channel = playlist.channel() ?: items.filter { it.url != null }.map { it.channel }.distinct().singleOrNull()
        return PlaylistSelection(items, title = playlist.text("title"), id = playlist.text("id"), channel = channel)
    }

    private fun JSONObject.text(name: String) = (opt(name) as? String)?.trim()?.takeIf { it.isNotEmpty() }

    /** YouTube Music's automatic channels are named `<artist> - Topic`. */
    private fun JSONObject.channel() = (text("channel") ?: text("uploader"))?.replace(topic, "")
}

/**
 * The open playlist page as Android keeps it for an app that it stops in the background: compressed,
 * because all saved state of an app together has to stay well under 1 MB.
 */
internal data class SavedPlaylistPage(
    val url: String,
    val source: LinkSource,
    val overwrite: Boolean,
    val playlist: PlaylistSelection,
) {
    /** Null when the playlist is too large to keep. */
    fun encode(): ByteArray? {
        val entries = JSONArray()
        for (entry in playlist.entries) {
            entries.put(JSONArray(listOf(entry.title, entry.videoId, entry.customTitle, entry.customArtist, entry.customAlbum,
                entry.channel, entry.durationSeconds).map { it ?: JSONObject.NULL }))
        }
        val json = JSONObject().put("url", url).put("source", source.name).put("overwrite", overwrite)
            .put("title", playlist.title).put("id", playlist.id).put("channel", playlist.channel)
            .put("capped", playlist.capped).put("query", playlist.query).put("entries", entries)
            .put("checked", JSONArray(playlist.choices.filterValues { it }.keys))
            .put("unchecked", JSONArray(playlist.choices.filterValues { !it }.keys))
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { it.write(json.toString().toByteArray()) }
        return bytes.toByteArray().takeIf { it.size <= MAX_BYTES }
    }

    companion object {
        private const val MAX_BYTES = 250_000

        /** Null when [bytes] can't be read. What is saved on the phone is looked up again, not kept. */
        fun decode(bytes: ByteArray): SavedPlaylistPage? = try {
            val json = JSONObject(GZIPInputStream(bytes.inputStream()).use { it.readBytes().decodeToString() })
            val rows = json.getJSONArray("entries")
            val entries = List(rows.length()) { index ->
                val row = rows.getJSONArray(index)
                fun text(at: Int) = row.opt(at) as? String
                PlaylistEntry(text(0), text(1)?.let(LinkParser::videoUrl), text(2), text(3), text(4), text(5),
                    (row.opt(6) as? Number)?.toLong())
            }
            fun choices(name: String, checked: Boolean) =
                json.getJSONArray(name).let { list -> List(list.length()) { list.getInt(it) to checked } }
            fun text(name: String) = json.opt(name) as? String
            SavedPlaylistPage(json.getString("url"), LinkSource.valueOf(json.getString("source")), json.getBoolean("overwrite"),
                PlaylistSelection(entries, (choices("checked", true) + choices("unchecked", false)).toMap(),
                    capped = json.getBoolean("capped"), title = text("title"), id = text("id"), channel = text("channel"),
                    query = json.getString("query"), overwrite = json.getBoolean("overwrite")))
        } catch (e: JSONException) {
            null
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}
