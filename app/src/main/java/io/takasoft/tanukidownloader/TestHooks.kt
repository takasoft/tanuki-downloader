package io.takasoft.tanukidownloader

import com.yausername.youtubedl_android.YoutubeDL

/**
 * Lets device tests point the app at a local fixture server, so they run whole user journeys
 * offline and don't depend on YouTube being reachable.
 *
 * Every field is null in normal use and nothing in the app sets them. Each one replaces exactly one
 * network source, and everything after that point (yt-dlp, FFmpeg, MediaStore) runs as it does for
 * users. See "Tests" in the README.
 */
internal object TestHooks {
    /** Maps a link to the address yt-dlp downloads instead. */
    @Volatile var videoSource: ((url: String) -> String)? = null

    /** How many bytes of a file without a known size are downloaded, instead of [Downloads.MAX_UNKNOWN_BYTES]. */
    @Volatile var maxUnknownBytes: Long? = null

    /**
     * Answers yt-dlp's flat playlist listing (`--dump-single-json`) for a playlist link, in the same
     * JSON shape. yt-dlp's YouTube playlist extractor needs YouTube, so this is the one step a fixture
     * replaces rather than redirects. The playlist's videos still download through [videoSource].
     */
    @Volatile var playlistJson: ((playlistUrl: String, limit: Int?) -> String)? = null

    /**
     * Replaces the servers of oEmbed answers (`/oembed` for YouTube, `/oembed/<site>` for others) and `https://i.ytimg.com`
     * for thumbnails (`/vi/<id>/hqdefault.jpg`) in link previews and audio cover art.
     */
    @Volatile var previewBase: String? = null

    /** Answers instead of the yt-dlp update, which needs GitHub. */
    @Volatile var ytDlpUpdate: (() -> YoutubeDL.UpdateStatus)? = null

    /** Replaces both `https://api.github.com` and `https://github.com` for the app's own updates. */
    @Volatile var updateServer: String? = null

    /** The fingerprint that counts as the project's own, so test builds take updates signed with the same test key. */
    @Volatile var updateSigner: String? = null

    /** Changes the arguments of the app's own FFmpeg steps, so tests can make one slow or run without end. */
    @Volatile var ffmpegArguments: ((List<String>) -> List<String>)? = null

    /** Called when half of a file is written into a chosen folder. Tests kill the process there, or take the folder away. */
    @Volatile var onFolderSaveHalfway: (() -> Unit)? = null

    /**
     * Called at each point of writing new tags into an already saved file. Tests throw or kill the
     * process there to check that the original comes back.
     */
    @Volatile var onRewriteStep: ((RewriteStep) -> Unit)? = null
}
