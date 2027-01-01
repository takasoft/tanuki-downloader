package io.takasoft.tanukidownloader

import androidx.annotation.StringRes

/**
 * A folder that new files are saved in. Without [tree], [location] is a path that MediaStore can write to, such as
 * `Movies/Clips`. With it, the user opened the folder in Android's picker, and [tree] is the address that it gave.
 * [location] is then the folder's path on its [Storage], see [Storage.location].
 */
data class SaveFolder(val location: String, val tree: String? = null)

/** Where a folder is. The names are part of saved locations, so don't rename them. */
internal enum class Storage(@StringRes val text: Int) {
    PHONE(R.string.phone_storage),
    SD_CARD(R.string.sd_card),
    USB(R.string.usb_drive);

    /** [path] on this storage as it is saved, for example `SD_CARD:Clips`. A path on the phone stays plain, unless it is the top. */
    fun location(path: String): String = if (this == PHONE && path.isNotEmpty()) path else "$name:$path"

    companion object {
        fun of(location: String): Storage = entries.firstOrNull { location.startsWith("${it.name}:") } ?: PHONE
    }
}

/** A saved location as the user reads it, for example `SD card/Clips`. */
internal fun Words.folder(location: String): String {
    val storage = Storage.entries.firstOrNull { location.startsWith("${it.name}:") } ?: return location
    val path = location.substringAfter(':')
    return if (path.isEmpty()) text(storage.text) else "${text(storage.text)}/$path"
}

/** Where new downloads are saved. Files that are already saved stay where they are. */
data class SaveFolders(
    val audio: SaveFolder = default(MediaKind.AUDIO),
    val video: SaveFolder = default(MediaKind.VIDEO),
) {
    fun of(kind: MediaKind): SaveFolder = if (kind == MediaKind.AUDIO) audio else video

    fun with(kind: MediaKind, folder: SaveFolder) = if (kind == MediaKind.AUDIO) copy(audio = folder) else copy(video = folder)

    companion object {
        const val DEFAULT_SUBFOLDER = "TanukiDownloader"
        // Android's own names for these folders, which are the same on every phone.
        const val MUSIC = "Music"
        const val MOVIES = "Movies"
        const val DOWNLOAD = "Download"

        private const val OLD_AUDIO = "audio_folder"
        private const val OLD_VIDEO = "video_folder"
        private const val OLD_VIDEO_ROOT = "video_root"

        fun default(kind: MediaKind) = SaveFolder("${if (kind == MediaKind.AUDIO) MUSIC else MOVIES}/$DEFAULT_SUBFOLDER")

        private fun locationKey(kind: MediaKind) = "save_folder_${kind.name.lowercase()}"
        private fun treeKey(kind: MediaKind) = "save_folder_${kind.name.lowercase()}_tree"

        /** Reads the saved choice with [value]. Settings of versions without a folder picker still count, see [old]. */
        fun read(value: (String) -> String?): SaveFolders {
            val old = old(value(OLD_AUDIO), value(OLD_VIDEO), value(OLD_VIDEO_ROOT))
            fun folder(kind: MediaKind) = value(locationKey(kind))?.let { SaveFolder(it, value(treeKey(kind))) } ?: old.of(kind)
            return SaveFolders(folder(MediaKind.AUDIO), folder(MediaKind.VIDEO))
        }

        /** What to save for [kind], with null for values to remove. The old settings go, so they can't come back. */
        fun values(kind: MediaKind, folder: SaveFolder): Map<String, String?> =
            mapOf(locationKey(kind) to folder.location, treeKey(kind) to folder.tree) +
                if (kind == MediaKind.AUDIO) mapOf(OLD_AUDIO to null) else mapOf(OLD_VIDEO to null, OLD_VIDEO_ROOT to null)

        /**
         * The folders of older versions, which had a typed subfolder in Music, and one in Download or Movies. They always
         * saved all three values together, so `Download/TanukiDownloader` doesn't tell whether someone picked it. It was
         * the default for videos, so it counts as not picked and becomes today's default. Everything else was a choice and stays.
         */
        fun old(audio: String?, video: String?, videoRoot: String?): SaveFolders {
            fun path(root: String, subfolder: String) = SaveFolder(if (subfolder.isBlank()) root else "$root/${subfolder.trim()}")
            return SaveFolders(
                path(MUSIC, audio ?: DEFAULT_SUBFOLDER),
                when {
                    videoRoot == "MOVIES" -> path(MOVIES, video ?: DEFAULT_SUBFOLDER)
                    video == null || video.trim() == DEFAULT_SUBFOLDER -> default(MediaKind.VIDEO)
                    else -> path(DOWNLOAD, video)
                },
            )
        }

        /**
         * Whether MediaStore can save [kind] in [path], a folder on the phone. That needs no permission and hides
         * unfinished files completely, so a picked folder is used this way where possible.
         */
        fun isShared(path: String, kind: MediaKind): Boolean =
            path.substringBefore('/') in setOf(if (kind == MediaKind.AUDIO) MUSIC else MOVIES, DOWNLOAD) &&
                DownloadNames.validFolder(path.substringAfter('/', ""))
    }
}

/**
 * Why a file is in the default folder although another one was chosen. The download list keeps the names, so don't
 * rename one.
 */
enum class FolderProblem(@StringRes val text: Int) {
    GONE(R.string.folder_gone),
    FULL(R.string.folder_full),
    NOT_WRITTEN(R.string.folder_not_written),
}

/** What the settings say about a folder. */
enum class FolderNote(@StringRes val text: Int, val wrong: Boolean) {
    /** The card or drive isn't there, the permission is gone, or the folder was deleted. New files go to the default folder. */
    GONE(R.string.folder_note_gone, true),
    /** Android's picker also lists folders of other apps, which can't keep what this app promises. */
    REFUSED(R.string.folder_note_refused, true),
    HIDDEN(R.string.folder_note_hidden, false),
    USB(R.string.folder_note_usb, false),
}
