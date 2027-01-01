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
 * Links to other sites than YouTube give an `itemId`, see [LinkParser.itemId]. yt-dlp decides whether it can read
 * them. Only one finished video is taken: a page with several videos or a live stream stops before it downloads
 * anything, see [OutputLog].
 *
 * Nothing here signs in, loads cookies, or tries to get around DRM or other
 * access controls. Content that needs those simply fails with an error.
 */
object YtDlpOptions {
    const val AUDIO_FORMAT = "ba[ext=m4a]/ba/b"

    /** yt-dlp ends with a line that has one of these when it stops for it. */
    const val ONE_VIDEO = "n_entries<?2"
    const val NOT_LIVE = "!is_live"

    /** Two are enough to see that there are several. Otherwise yt-dlp would first list a whole channel. */
    private val onlyOne = listOf("--no-playlist" to null, "--playlist-end" to "2")

    /** yt-dlp numbers the videos of an unknown site's page, also when there is only one. */
    private val withoutNumber = "--replace-in-metadata" to listOf("title", """ \(1\)$""", "")

    private fun videoOptions(quality: VideoQuality, otherSite: Boolean): List<Pair<String, String?>> {
        // Many sites don't tell the height.
        val height = if (otherSite) "[height<=?${quality.maxHeight}]" else "[height<=${quality.maxHeight}]"
        val fallback = "bv*$height+ba/bv*$height"
        val format = if (quality == VideoQuality.AUTO) {
            // A site can have nothing but a larger one. YouTube always has others.
            "bv*$height[ext=mp4]+ba[ext=m4a]/b$height[ext=mp4]/$fallback" + if (otherSite) "/wv*+ba/w" else ""
        } else fallback
        val options = listOf("-f" to format, "--merge-output-format" to "mp4")
        return if (quality == VideoQuality.AUTO) options else options + listOf(
            "--format-sort-force" to null,
            "-S" to "height,vext:mp4,aext:m4a",
        )
    }

    private const val RELEASE_DATE = """%(release_date,release_year|)s:^(?P<meta_date>[0-9]{4}(?:[0-9]{4})?)$"""

    private val audioTagOptions = listOf(
        "title:" + SongNames.pattern(artist = "?P<guessed_artist>", title = "?P<guessed_track>"),
        """%(channel,uploader|)s:^(?P<topic_artist>\S.*?)\s+-\s+Topic\s*$""",
        // Fill a tag only if the corresponding structured metadata is missing.
        "%(track|)s\t%(guessed_track|)s:^\\t(?P<meta_title>.+)$",
        "%(artist,artists,creator,creators|)s\t%(topic_artist,guessed_artist|)s:^\\t(?P<meta_artist>.+)$",
        RELEASE_DATE,
    ).map { "--parse-metadata" to it }

    /**
     * Without these, yt-dlp writes the whole link into the file. Links to other sites can be private, and the file may
     * be shared.
     */
    private val noLinkInTags = listOf("comment", "purl").map { "--parse-metadata" to ":(?P<meta_$it>)" }

    /** Has yt-dlp write what it knows about the video to [file] as JSON, right before it downloads. */
    fun detailsTo(file: File, otherSite: Boolean = false): List<String> = listOf("--print-to-file",
        "before_dl:%(.{title,channel,uploader,artist,duration${if (otherSite) ",thumbnail,ext" else ""}})j", file.absolutePath)

    /** For reading a video's details as one JSON object, without downloading. */
    fun details(otherSite: Boolean): List<String> = listOf("--dump-single-json", "--skip-download") +
        if (otherSite) commands(onlyOne) + "--flat-playlist" + titleCommand() else listOf("--no-playlist")

    private fun commands(options: List<Pair<String, String?>>) = options.flatMap { listOfNotNull(it.first, it.second) }

    private fun titleCommand() = listOf(withoutNumber.first) + withoutNumber.second

    /** What a download from another site needs on top of [build], in command-line order. */
    fun forOtherSite(): List<String> = titleCommand() +
        commands(listOf("--break-match-filters" to ONE_VIDEO, "--match-filters" to NOT_LIVE) + noLinkInTags)

    /**
     * Each entry is an option name with an optional value, in command-line order. Playlist names and
     * the user's own tags are written afterwards by [TagWriter], never through a yt-dlp template, so
     * their text can't be read as a pattern.
     */
    fun build(
        kind: MediaKind,
        outputDir: File,
        quality: VideoQuality = VideoQuality.AUTO,
        /** For a link to another site. */
        itemId: String? = null,
    ): List<Pair<String, String?>> {
        val otherSite = itemId != null
        val common = (if (otherSite) onlyOne else listOf("--no-playlist" to null)) + listOf(
            "--no-mtime" to null,
            "--newline" to null,
            "--embed-metadata" to null,
            // Title is truncated to 120 bytes so long titles stay within file-name limits.
            "-o" to File(outputDir, "%(title).120B [${itemId ?: "%(id)s"}].%(ext)s").absolutePath,
        )
        val formatOptions = when (kind) {
            MediaKind.VIDEO -> videoOptions(quality, otherSite)
            MediaKind.AUDIO -> listOf(
                "-f" to AUDIO_FORMAT,
                "-x" to null,
                "--audio-format" to "m4a",
                "--audio-quality" to "0",
                // Other sites' titles can be anything, so they aren't split into artist and title.
            ) + if (otherSite) listOf("--parse-metadata" to RELEASE_DATE) else audioTagOptions
        }
        return formatOptions + common
    }
}
