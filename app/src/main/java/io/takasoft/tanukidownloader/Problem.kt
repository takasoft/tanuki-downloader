package io.takasoft.tanukidownloader

import androidx.annotation.StringRes

/** Something the app tells the user. [Words] has the sentence, so it follows a change of the language. */
sealed interface Message

/** Why a page that was shared from another app can't be opened. */
data class SharedPageProblem(val problem: Problem) : Message

/** What happened to several links at once. With [waiting], they were added to the queue without starting. */
data class BatchResult(val count: Int, val waiting: Boolean, val skipped: List<SkippedLink>) : Message

data class SkippedLink(val link: String, val reason: Problem)

/**
 * What can go wrong. The download list keeps the name of a problem and not its sentence, so an entry reads right in
 * every language. Don't rename one, because saved lists have the old name. New ones can be added at any time.
 */
enum class Problem(@StringRes val text: Int) : Message {
    // What yt-dlp reports, see ErrorMessages.
    DRM(R.string.error_drm),
    PRIVATE_VIDEO(R.string.error_private_video),
    MEMBERS_ONLY(R.string.error_members_only),
    AGE_RESTRICTED(R.string.error_age_restricted),
    SIGN_IN_CHECK(R.string.error_sign_in_check),
    NEEDS_ACCOUNT(R.string.error_needs_account),
    PLAYLIST_TYPE(R.string.error_playlist_type),
    PLAYLIST_GONE(R.string.error_playlist_gone),
    PRIVATE_PLAYLIST(R.string.error_private_playlist),
    PLAYLIST_UNREADABLE(R.string.error_playlist_unreadable),
    UNAVAILABLE(R.string.error_unavailable),
    REGION(R.string.error_region),
    RATE_LIMITED(R.string.error_rate_limited),
    SERVER_STOPPED(R.string.error_server_stopped),
    DROPPED(R.string.error_dropped),
    NETWORK(R.string.error_network),
    REFUSED(R.string.error_refused),
    SITE_BLOCKED(R.string.error_site_blocked),
    NO_VIDEO_ON_PAGE(R.string.error_no_video_on_page),
    SEVERAL_VIDEOS(R.string.error_several_videos),
    LIVE(R.string.error_live),
    FORMAT(R.string.error_format),
    STORAGE_FULL(R.string.error_storage_full),
    NOT_WRITTEN(R.string.error_not_written),
    NOT_CONVERTED(R.string.error_not_converted),
    NO_FILE(R.string.error_no_file),
    UNSUPPORTED(R.string.error_unsupported),
    UNKNOWN(R.string.error_unknown),
    UNKNOWN_INFO(R.string.error_unknown_info),
    UNKNOWN_DOWNLOAD(R.string.error_unknown_download),
    UNKNOWN_CONVERT(R.string.error_unknown_convert),
    UNKNOWN_SAVE(R.string.error_unknown_save),

    // Previews and playlists.
    UNKNOWN_PREVIEW(R.string.error_unknown_preview),
    UNKNOWN_PLAYLIST(R.string.error_unknown_playlist),
    DETAILS_UNREADABLE(R.string.error_details_unreadable),
    PLAYLIST_ANSWER(R.string.error_playlist_answer),
    PLAYLIST_EMPTY(R.string.error_playlist_empty),
    MIX_EMPTY(R.string.error_mix_empty),

    // Converting and saving.
    NO_SOUND(R.string.error_no_sound),
    VIDEO_GONE(R.string.error_video_gone),
    VIDEO_NOT_ALLOWED(R.string.error_video_not_allowed),
    VIDEO_FOLDER_GONE(R.string.error_video_folder_gone),
    NO_SPACE(R.string.error_no_space),
    CONVERSION_FAILED(R.string.error_conversion_failed),
    SONG_NOT_SAVED(R.string.error_song_not_saved),
    OLD_COPY(R.string.error_old_copy),
    NAME_NOT_ADDED(R.string.error_name_not_added),

    // Links and names that the user entered.
    NO_TEXT(R.string.error_no_text),
    NO_LINK(R.string.error_no_link),
    BAD_LINK(R.string.error_bad_link),
    NO_HOST(R.string.error_no_host),
    LINK_WITH_LOGIN(R.string.error_link_with_login),
    NO_PLAYLIST_ID(R.string.error_no_playlist_id),
    ACCOUNT_PLAYLIST(R.string.error_account_playlist),
    NO_VIDEO(R.string.error_no_video),
    NO_NAME(R.string.error_no_name),
    BAD_NAME(R.string.error_bad_name),
    LONG_NAME(R.string.error_long_name),
    BATCH_PLAYLIST(R.string.error_batch_playlist),
    REPEATED_LINK(R.string.error_repeated_link),
    ALREADY_QUEUED(R.string.error_already_queued),
}
