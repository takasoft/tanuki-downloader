package io.takasoft.tanukidownloader

import java.io.File

/**
 * Picks the finished file from a per-download working folder. Each download gets
 * its own empty folder, so after yt-dlp exits the largest completed media file is
 * the result. Partial and intermediate files (before merge or audio extraction)
 * are ignored.
 */
object OutputFiles {
    private val tempSuffixes = listOf(".part", ".ytdl", ".temp", ".tmp")
    /** A [LinkParser.itemId] in the name of a file: a YouTube ID, or another site's name and a checksum. */
    const val ITEM_ID = "[A-Za-z0-9_-]+|[a-z0-9.-]+ [0-9a-f]{10}"
    private val savedId = Regex(""" \[($ITEM_ID)](?: \(\d+\))?\.[^.]+$""")
    private val video = setOf("mp4", "webm", "mkv", "mov", "m4v", "avi", "flv", "3gp", "3g2", "ogv", "mpg", "mpeg", "ts", "wmv")
    private val audio = setOf("m4a", "mp3", "opus", "ogg", "oga", "aac", "flac", "wav", "wma", "weba", "mka", "m4b", "aiff", "ape")

    // MediaStore may append a numeric suffix to avoid a display-name collision.
    fun videoIdFromName(name: String): String? = savedId.find(name)?.groupValues?.get(1)

    fun pickResult(dir: File): File? =
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.length() > 0 }
            .filterNot { f -> tempSuffixes.any { f.name.endsWith(it, ignoreCase = true) } }
            .filterNot { it.name.contains(".part-Frag", ignoreCase = true) }
            .maxByOrNull { it.length() }

    /**
     * Why a file with this [extension] can't be saved as [kind], or null when it can. yt-dlp also takes documents and
     * pictures from other sites for direct links to a video. A video is fine for audio, which is made from its sound.
     */
    fun problemWith(extension: String, kind: MediaKind): Problem? = when (extension.lowercase()) {
        in video -> null
        in audio -> Problem.FORMAT.takeIf { kind == MediaKind.VIDEO }
        else -> Problem.NO_VIDEO_ON_PAGE
    }

    /** Whether the file [name] is a video or a song, or null for anything else. [type] is what Android takes it for. */
    fun kindOf(name: String, type: String): MediaKind? = when (name.substringAfterLast('.', "").lowercase()) {
        in video -> MediaKind.VIDEO
        in audio -> MediaKind.AUDIO
        else -> MediaKind.entries.firstOrNull { type.startsWith("${it.name.lowercase()}/") }
    }

    /** The type that the app's usual files have, or null for the rarer ones, which Android knows. */
    fun mimeTypeFor(file: File): String? = when (file.extension.lowercase()) {
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "opus" -> "audio/ogg"
        else -> null
    }
}
