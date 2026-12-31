package io.takasoft.tanukidownloader

/**
 * Reads the English sentences in download lists from versions up to 2026.12.31-1333, which saved those instead of a
 * [Note] and a [Problem]. The sentences are what those versions wrote, so they never change, whatever the app says now.
 */
internal object OldHistory {
    private const val REPORT = " The reason isn't clear. Tap Retry. If it keeps failing, use Copy error details to report it."
    private const val REPORT_CONVERSION = " Tap Retry. If it keeps failing, use Copy error details to report it."

    private val problems = mapOf(
        "This video is DRM protected and can't be downloaded." to Problem.DRM,
        "This video is private." to Problem.PRIVATE_VIDEO,
        "This video is for channel members only." to Problem.MEMBERS_ONLY,
        "This video is age-restricted and needs a signed-in account, which this app doesn't use." to Problem.AGE_RESTRICTED,
        "YouTube asked for a sign-in check. This app doesn't sign in. Try again later." to Problem.SIGN_IN_CHECK,
        "YouTube doesn't let apps open this kind of playlist. Open it in YouTube, play a song from it, " +
            "and share that song, or use a regular playlist." to Problem.PLAYLIST_TYPE,
        "This playlist doesn't exist, or it's private." to Problem.PLAYLIST_GONE,
        "This playlist is private." to Problem.PRIVATE_PLAYLIST,
        "This playlist couldn't be read. It may be private, or a type this app doesn't support." to Problem.PLAYLIST_UNREADABLE,
        "This video is unavailable." to Problem.UNAVAILABLE,
        "This video isn't available in your region." to Problem.REGION,
        "YouTube is limiting requests from this connection. Wait a while, then tap Retry." to Problem.RATE_LIMITED,
        "YouTube's server stopped responding during the download. Tap Retry." to Problem.SERVER_STOPPED,
        "The connection dropped during the download and didn't recover. Check your connection, then tap Retry." to Problem.DROPPED,
        "Network error. Check your connection and try again." to Problem.NETWORK,
        "YouTube refused the download. This often passes on its own, and the downloader updates " +
            "itself daily. Try again later." to Problem.REFUSED,
        "The selected format is unavailable. Try switching between video and audio or choosing a higher video quality." to Problem.FORMAT,
        "The phone is out of storage space." to Problem.STORAGE_FULL,
        "Couldn't write the download to the phone's storage. Check free space, then tap Retry." to Problem.NOT_WRITTEN,
        "Couldn't convert the downloaded file. Tap Retry, or try the other format." to Problem.NOT_CONVERTED,
        "The download finished, but no file was made. Tap Retry." to Problem.NO_FILE,
        "That link isn't supported." to Problem.UNSUPPORTED,
        "Download failed.$REPORT" to Problem.UNKNOWN,
        "Download failed while getting the video info.$REPORT" to Problem.UNKNOWN_INFO,
        "Download failed while downloading.$REPORT" to Problem.UNKNOWN_DOWNLOAD,
        "Download failed while converting.$REPORT" to Problem.UNKNOWN_CONVERT,
        "Download failed while saving.$REPORT" to Problem.UNKNOWN_SAVE,
        "This video has no sound, so there is nothing to convert." to Problem.NO_SOUND,
        "This video is no longer on the phone, so it can't be converted." to Problem.VIDEO_GONE,
        "Android no longer lets this app read this video, so it can't be converted. " +
            "This happens when the app was reinstalled after the video was saved." to Problem.VIDEO_NOT_ALLOWED,
        "The phone is out of storage space. Free up some space, then tap Retry." to Problem.NO_SPACE,
        "This video could not be converted.$REPORT_CONVERSION" to Problem.CONVERSION_FAILED,
        "The song could not be saved.$REPORT_CONVERSION" to Problem.SONG_NOT_SAVED,
        "An old copy could not be removed." to Problem.OLD_COPY,
        "The playlist name could not be added." to Problem.NAME_NOT_ADDED,
    )

    fun problem(error: String): Problem? = problems[error]

    /** Every other status follows from the entry's phase and counts. */
    fun note(status: String): Note? = when {
        status == "Already downloaded" || status == "Already saved as audio" -> Note.EXISTING
        status == "Already downloading" -> Note.DUPLICATE
        status == "Saved the new copy." -> Note.REPLACED
        SUMMARY.containsMatchIn(status) -> Note.COUNTED
        else -> null
    }

    /** How the summary of a playlist ends when not every video was saved. A stopped one has no more than the count. */
    private val SUMMARY = Regex("""^Saved \d+ of \d+\. .*(downloading|failed)\.$""")
}
