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
    private val savedId = Regex(""" \[([A-Za-z0-9_-]+)](?: \(\d+\))?\.[^.]+$""")

    // MediaStore may append a numeric suffix to avoid a display-name collision.
    fun videoIdFromName(name: String): String? = savedId.find(name)?.groupValues?.get(1)

    fun pickResult(dir: File): File? =
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.length() > 0 }
            .filterNot { f -> tempSuffixes.any { f.name.endsWith(it, ignoreCase = true) } }
            .filterNot { it.name.contains(".part-Frag", ignoreCase = true) }
            .maxByOrNull { it.length() }

    fun mimeTypeFor(file: File): String = when (file.extension.lowercase()) {
        "mp4" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "opus" -> "audio/ogg"
        else -> "application/octet-stream"
    }
}
