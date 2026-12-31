package io.takasoft.tanukidownloader

import android.os.Environment

/** The shared folder that holds downloaded videos. Audio always goes under Music. */
enum class VideoRoot {
    DOWNLOAD,
    MOVIES;

    /** The physical top folder, "Download" or "Movies". Read at runtime because android.jar stubs have no values. */
    val directory: String get() = when (this) {
        DOWNLOAD -> Environment.DIRECTORY_DOWNLOADS
        MOVIES -> Environment.DIRECTORY_MOVIES
    }
}

/**
 * Where new downloads are saved, as a subfolder under Music for audio and under [videoRoot] for
 * videos. Files already saved elsewhere are left where they are.
 */
data class SaveFolders(
    val audio: String = DEFAULT_SUBFOLDER,
    val video: String = DEFAULT_SUBFOLDER,
    val videoRoot: VideoRoot = VideoRoot.DOWNLOAD,
) {
    fun subfolder(kind: MediaKind): String = if (kind == MediaKind.AUDIO) audio else video

    fun root(kind: MediaKind): String = if (kind == MediaKind.AUDIO) Environment.DIRECTORY_MUSIC else videoRoot.directory

    /** The MediaStore RELATIVE_PATH without a trailing slash, for example "Download/TanukiDownloader". */
    fun relativePath(kind: MediaKind): String =
        listOf(root(kind), subfolder(kind).trim()).filter { it.isNotEmpty() }.joinToString("/")

    val valid: Boolean get() = DownloadNames.validFolder(audio) && DownloadNames.validFolder(video)

    /** The folders without spaces around their names, which is how they are saved. */
    fun trimmed() = copy(audio = audio.trim(), video = video.trim())

    companion object {
        const val DEFAULT_SUBFOLDER = "TanukiDownloader"

        /** Reads saved preferences. Missing or unknown values fall back to the defaults. */
        fun fromPreferences(audio: String?, video: String?, videoRoot: String?): SaveFolders = SaveFolders(
            audio ?: DEFAULT_SUBFOLDER,
            video ?: DEFAULT_SUBFOLDER,
            VideoRoot.entries.firstOrNull { it.name == videoRoot } ?: VideoRoot.DOWNLOAD,
        )
    }
}
