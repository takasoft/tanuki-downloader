package io.takasoft.tanukidownloader

import java.io.File

enum class MediaKind { VIDEO, AUDIO }

enum class VideoQuality(val label: String, val maxHeight: Int) {
    AUTO("Auto", 1080), P480("480p", 480), P720("720p", 720), P1080("1080p", 1080),
}

/**
 * Builds the yt-dlp command-line options for one download.
 *
 * Auto prioritizes MP4 + M4A compatibility. Explicit quality prioritizes the
 * highest reported height at or below the setting, then compatible containers.
 * Audio downloads the best audio stream and converts it to M4A (AAC) only when
 * the source is not already M4A.
 *
 * Nothing here signs in, loads cookies, or tries to get around DRM or other
 * access controls. Content that needs those simply fails with an error.
 */
object YtDlpOptions {
    const val AUDIO_FORMAT = "ba[ext=m4a]/ba/b"

    private fun videoOptions(quality: VideoQuality): List<Pair<String, String?>> {
        val height = "[height<=${quality.maxHeight}]"
        val fallback = "bv*$height+ba/bv*$height"
        val format = if (quality == VideoQuality.AUTO) {
            "bv*$height[ext=mp4]+ba[ext=m4a]/b$height[ext=mp4]/$fallback"
        } else fallback
        val options = listOf("-f" to format, "--merge-output-format" to "mp4")
        return if (quality == VideoQuality.AUTO) options else options + listOf(
            "--format-sort-force" to null,
            "-S" to "height,vext:mp4,aext:m4a",
        )
    }

    private val audioTagOptions = listOf(
        """title:(?i)^(?P<guessed_artist>\S.*?)[ \t]+[-\u2013\u2014][ \t]+(?P<guessed_track>\S.*?)(?:\s+[\[(](?:official (?:music )?video|official audio|lyric video)[\])])?\s*$""",
        """%(channel,uploader|)s:^(?P<topic_artist>\S.*?)\s+-\s+Topic\s*$""",
        // Fill a tag only if the corresponding structured metadata is missing.
        "%(track|)s\t%(guessed_track|)s:^\\t(?P<meta_title>.+)$",
        "%(artist,artists,creator,creators|)s\t%(topic_artist,guessed_artist|)s:^\\t(?P<meta_artist>.+)$",
        """%(release_date,release_year|)s:^(?P<meta_date>[0-9]{4}(?:[0-9]{4})?)$""",
    ).map { "--parse-metadata" to it }

    /** Has yt-dlp write what it knows about the video to [file] as JSON, right before it downloads. */
    fun detailsTo(file: File): List<String> =
        listOf("--print-to-file", "before_dl:%(.{title,channel,uploader,artist,duration})j", file.absolutePath)

    /**
     * Each entry is an option name with an optional value, in command-line order. Playlist names and
     * the user's own tags are written afterwards by [TagWriter], never through a yt-dlp template, so
     * their text can't be read as a pattern.
     */
    fun build(
        kind: MediaKind,
        outputDir: File,
        quality: VideoQuality = VideoQuality.AUTO,
    ): List<Pair<String, String?>> {
        val common = listOf(
            "--no-playlist" to null,
            "--no-mtime" to null,
            "--newline" to null,
            "--embed-metadata" to null,
            // Title is truncated to 120 bytes so long titles stay within file-name limits.
            "-o" to File(outputDir, "%(title).120B [%(id)s].%(ext)s").absolutePath,
        )
        val formatOptions = when (kind) {
            MediaKind.VIDEO -> videoOptions(quality)
            MediaKind.AUDIO -> listOf(
                "-f" to AUDIO_FORMAT,
                "-x" to null,
                "--audio-format" to "m4a",
                "--audio-quality" to "0",
            ) + audioTagOptions
        }
        return formatOptions + common
    }
}
