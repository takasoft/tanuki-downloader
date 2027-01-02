package io.takasoft.tanukidownloader

import java.io.File

/** One video's place in a YouTube playlist: the playlist's title and the video's 1-based position in it. */
data class PlaylistMembership(val name: String, val position: Int)

/**
 * The playlists a saved file came from, kept in the standard `grouping` tag (`©grp` in M4A and MP4).
 *
 * The tag holds one line per playlist, separated by `\n`. Each line is `<playlist name> #<position>`,
 * for example `Road Trip #12`, where the position is the video's 1-based place in the original
 * playlist. Readers take the name by removing only the last ` #<digits>`, so a playlist called
 * `Mix #3` at position 5 is written as `Mix #3 #5`. Other apps parse this format, so keep it stable.
 */
object PlaylistGrouping {
    private val positionSuffix = Regex(""" #\d+$""")
    // Line breaks or other control characters in a name would split or corrupt the line.
    private val unsafe = Regex("""[\p{Cntrl}\u0085\u2028\u2029]""")

    /** The name as written: control characters and line breaks become spaces, then it is trimmed. */
    fun cleanName(name: String): String = name.replace(unsafe, " ").trim()

    /** The tag line for [membership], or null when the name is empty after cleaning. */
    fun line(membership: PlaylistMembership): String? {
        require(membership.position >= 1) { "Playlist positions start at 1" }
        val name = cleanName(membership.name)
        return if (name.isEmpty()) null else "$name #${membership.position}"
    }

    /** The non-empty lines of a grouping tag. */
    fun lines(tag: String?): List<String> =
        tag.orEmpty().split('\n').map { it.trimEnd('\r') }.filter { it.isNotBlank() }

    /** The playlist name of one line: everything before its last ` #<digits>`. */
    fun nameOf(line: String): String = line.replace(positionSuffix, "")

    /** The playlists in a grouping tag. A line that doesn't have the format above is left out. */
    fun memberships(tag: String?): List<PlaylistMembership> = lines(tag).mapNotNull { line ->
        val position = positionSuffix.find(line)?.value?.drop(2)?.toIntOrNull()?.takeIf { it >= 1 }
        position?.let { PlaylistMembership(nameOf(line), it) }
    }

    /** The grouping tag for a new download, or null when it isn't from a playlist. */
    fun tagFor(membership: PlaylistMembership?): String? = membership?.let(::line)

    /**
     * [existing] with [membership]'s line added. A line for the same playlist name is replaced in place,
     * so a playlist never appears twice. Returns [existing] unchanged when nothing needs to be added.
     */
    fun merged(existing: String?, membership: PlaylistMembership): String? {
        val line = line(membership) ?: return existing
        val current = lines(existing)
        val name = nameOf(line)
        val same = current.indexOfFirst { nameOf(it) == name }
        val next = when {
            same < 0 -> current + line
            current[same] == line -> return existing
            else -> current.toMutableList().also { it[same] = line }
        }
        return next.joinToString("\n")
    }

    /** All playlists from [tags] merged into one grouping tag, in order, without repeats. */
    fun combined(tags: List<String?>): String? {
        val all = mutableListOf<String>()
        tags.flatMap(::lines).forEach { line ->
            val name = nameOf(line)
            all.removeAll { nameOf(it) == name }
            all += line
        }
        return all.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }
}

/** Reads the global tags from FFmpeg's `ffmetadata` output, undoing its backslash escapes. */
object FfMetadata {
    fun parse(text: String): Map<String, String> {
        val tags = linkedMapOf<String, String>()
        val s = text.replace("\r\n", "\n")
        var i = 0
        while (i < s.length) {
            val first = s[i]
            // Stream and chapter sections follow the global tags, which are all this needs.
            if (first == '[') break
            if (first == ';' || first == '#' || first == '\n') {
                val end = s.indexOf('\n', i)
                i = if (end < 0) s.length else end + 1
                continue
            }
            val key = StringBuilder()
            val value = StringBuilder()
            var target = key
            while (i < s.length && s[i] != '\n') {
                val char = s[i]
                when {
                    // An escaped character, including an escaped line break inside a value.
                    char == '\\' && i + 1 < s.length -> {
                        target.append(s[i + 1])
                        i += 2
                        continue
                    }
                    char == '=' && target === key -> target = value
                    else -> target.append(char)
                }
                i++
            }
            i++
            if (target === value && key.isNotEmpty()) tags.putIfAbsent(key.toString().lowercase(), value.toString())
        }
        return tags
    }
}

/** Tags written into a download after yt-dlp finishes. Null fields are left as yt-dlp wrote them. */
data class TagEdits(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val grouping: String? = null,
) {
    val isEmpty: Boolean get() = title == null && artist == null && album == null && grouping == null

    fun metadata(): List<Pair<String, String>> = listOfNotNull(
        title?.let { "title" to it },
        artist?.let { "artist" to it },
        album?.let { "album" to it },
        grouping?.let { "grouping" to it },
    )
}

/** FFmpeg arguments for the tag steps. Every value is a separate argument, so no text is ever parsed as a command. */
object TagCommands {
    /** Prints [input]'s global tags as `ffmetadata` into [output]. */
    fun read(input: File, output: File): List<String> = listOf(
        "-hide_banner", "-nostdin", "-y", "-i", input.absolutePath, "-map", "0:a?", "-map", "0:v?", "-c", "copy",
        "-f", "ffmetadata", output.absolutePath,
    )

    /**
     * Copies [input] to [output] without re-encoding, keeping its streams and tags and setting [edits].
     * With a [cover], the audio streams are kept and the image is added as front cover art.
     */
    fun write(input: File, output: File, edits: TagEdits, cover: File? = null): List<String> = buildList {
        addAll(listOf("-hide_banner", "-nostdin", "-y", "-i", input.absolutePath))
        if (cover != null) addAll(listOf("-i", cover.absolutePath, "-map", "0:a", "-map", "1:v"))
        else addAll(listOf("-map", "0"))
        addAll(listOf("-c", "copy", "-map_metadata", "0"))
        edits.metadata().forEach { (key, value) -> addAll(listOf("-metadata", "$key=$value")) }
        if (cover != null) addAll(listOf("-disposition:v:0", "attached_pic"))
        add(output.absolutePath)
    }
}

/**
 * A song's title and artist, guessed the way an audio download gets them. YouTube has no separate
 * artist for most videos, so `Artist - Title` in the page title is split.
 */
internal object SongNames {
    /**
     * Matches `Artist - Title`, leaving out an ending such as `(Official Video)`. yt-dlp needs the two
     * groups named, which [artist] and [title] add. Kotlin uses them as groups 1 and 2.
     */
    fun pattern(artist: String = "", title: String = ""): String =
        """(?i)^(${artist}\S.*?)[ \t]+[-\u2013\u2014][ \t]+(${title}\S.*?)(?:\s+[\[(](?:official (?:music )?video|official audio|lyric video)[\])])?\s*$"""

    private val artistAndTitle = Regex(pattern())
    private val topic = Regex("""^(\S.*?)\s+-\s+Topic\s*$""")

    /**
     * The tags for a song made from a saved video. [tags] are the video's own and [videoName] is its file
     * name. The user's edits in [source] always win.
     *
     * A page title is only split when it is one: yt-dlp also writes real song titles, such as
     * `Song - Remastered`, when YouTube knows them. Those come with an album, or differ from the page
     * title, which the file is named after. Titles from other sites than YouTube can be anything, so those stay whole.
     */
    fun edits(tags: Map<String, String>, videoName: String, source: DownloadSource, grouping: String?): TagEdits {
        val title = tags["title"]
        val named = letters(videoName.substringBeforeLast(" ["))
        val pageTitle = title?.takeIf { named.isNotEmpty() && letters(it).startsWith(named) }
        val songKnown = source.title != null || LinkParser.site(source.url) != null || tags["album"] != null && source.album == null
        val guess = if (songKnown || pageTitle == null) null else artistAndTitle.find(pageTitle)?.groupValues
        return TagEdits(
            title = source.title ?: guess?.get(2),
            artist = source.artist ?: guess?.get(1) ?: tags["artist"]?.let { topic.find(it)?.groupValues?.get(1) },
            album = source.album,
            grouping = grouping,
        )
    }

    /** File names replace some characters and cut long titles, so only letters and digits are compared. */
    private fun letters(text: String) = text.filter(Char::isLetterOrDigit).lowercase()
}
