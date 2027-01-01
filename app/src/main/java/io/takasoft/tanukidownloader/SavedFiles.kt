package io.takasoft.tanukidownloader

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import android.util.Size
import java.io.File
import java.io.IOException

/**
 * The app's saved files, wherever they are: in Android's shared folders, which [MediaStoreSaver] writes to, or in
 * [ChosenFolders]. A file is found in every folder that was ever used, so a changed setting loses nothing.
 */
internal class SavedFiles(private val context: Context) {
    private val shared = MediaStoreSaver(context)
    private val chosen = ChosenFolders(context)

    /** A new file, and why it is in the default folder when [problem] isn't null. */
    data class Result(val file: MediaStoreSaver.Saved, val problem: FolderProblem? = null)

    /**
     * Saves a copy of [file] in [folder] and then deletes the copies in [replace]. A finished download is never lost
     * because of a chosen folder: when that can't be used, the file goes to the default one.
     */
    @Throws(IOException::class)
    fun save(file: File, kind: MediaKind, replace: List<MediaStoreSaver.Saved>, folder: SaveFolder, title: String?): Result {
        if (folder.tree == null) return Result(shared.save(file, kind, replace, folder.location, title))
        val saved = try {
            chosen.save(file, kind, folder, title)
        } catch (e: IOException) {
            val problem = chosen.problem(folder, e)
            Log.w(TAG, "could not save in the chosen folder, which is $problem", e)
            return try {
                Result(shared.save(file, kind, replace, SaveFolders.default(kind).location, title), problem)
            } catch (e: MediaStoreSaver.ReplacementCleanupException) {
                throw MediaStoreSaver.ReplacementCleanupException(e.saved, e.cause, problem)
            }
        }
        shared.removeOld(saved, replace)
        return Result(saved)
    }

    /** The saved copies of a [LinkParser.itemId], with this app's own first, so a new download can skip or replace them. */
    @Throws(IOException::class)
    fun findSaved(kind: MediaKind, itemId: String): List<MediaStoreSaver.Saved> =
        (chosen.findSaved(kind, itemId) + shared.findSaved(kind, itemId)).sortedByDescending { it.own }
            // MediaStore also lists the app's songs in a folder that was picked for videos, and the other way around.
            .distinctBy { it.location to it.displayName }

    /** One saved file of [kind] for each video ID. */
    @Throws(IOException::class)
    fun byVideoId(kind: MediaKind): Map<String, MediaStoreSaver.Saved> = shared.byVideoId(kind) + chosen.byItemId(kind)

    /**
     * Finds files that the download history remembers, see [MediaStoreSaver.locate]. Files that were moved between
     * folders are found by their names. Missing files map to null.
     */
    @Throws(IOException::class)
    fun locate(files: List<MediaStoreSaver.Saved>): Map<MediaStoreSaver.Saved, MediaStoreSaver.Saved?> {
        val inShared = shared.locate(files)
        val found = files.associateWith { file ->
            (if (ChosenFolders.isChosen(file.uri)) chosen.locate(file) else null) ?: inShared[file] ?: chosen.sameName(file)
        }
        chosen.remember(found.values.filterNotNull())
        return found
    }

    /** The name of the file at [uri], or null when it is gone. Throws when that can't be known right now. */
    @Throws(IOException::class)
    fun nameOf(uri: Uri): String? = if (ChosenFolders.isChosen(uri)) chosen.nameOf(uri) else shared.findSaved(uri)?.displayName

    /** Whether the folder of the file at [uri] is there. Only a chosen one can be missing. */
    fun folderAvailable(uri: Uri): Boolean = !ChosenFolders.isChosen(uri) || chosen.isAvailable(uri)

    /** The path of the file behind [uri], or null when the app may not use it. Chosen folders can't be opened by path. */
    fun path(uri: Uri): File? = if (ChosenFolders.isChosen(uri)) null else shared.path(uri)

    /** Deletes what is left of saves that were cut off. [before] is explained at [MediaStoreSaver.removeUnfinished]. */
    fun removeUnfinished(before: Long) {
        chosen.removeUnfinished()
        shared.removeUnfinished(before)
    }

    private companion object {
        const val TAG = "SavedFiles"
    }
}

/** The picture of a saved file: a song's cover art, or a frame of a video. */
internal object SavedPictures {
    @Throws(IOException::class)
    fun load(context: Context, uri: Uri, size: Size): Bitmap {
        if (!ChosenFolders.isChosen(uri)) return context.contentResolver.loadThumbnail(uri, size, null)
        // Android's provider for chosen folders only makes pictures of pictures.
        val media = MediaMetadataRetriever()
        try {
            media.setDataSource(context, uri)
            media.embeddedPicture?.let { bytes -> RemoteThumbnails.decode(bytes, size.width)?.let { return it } }
            val middle = (media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) * 1000 / 2
            return media.getScaledFrameAtTime(middle, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, size.width, size.height)
                ?: throw IOException("The file has no picture")
        } catch (e: RuntimeException) {
            throw IOException("Could not read a picture from the file", e)
        } finally {
            media.release()
        }
    }
}
