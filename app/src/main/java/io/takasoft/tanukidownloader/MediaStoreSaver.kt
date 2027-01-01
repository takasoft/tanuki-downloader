package io.takasoft.tanukidownloader

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.util.Log
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException

/**
 * Copies a finished download into shared storage so it shows up in Files, Photos or Gallery, and
 * music players, in Music, Movies, or Download. [ChosenFolders] has the other folders.
 *
 * Uses MediaStore with IS_PENDING (Android 10+), so no storage permission is needed and other apps
 * never see a half-written file. If the copy fails the pending entry is deleted. The app only reads
 * back files it saved itself, which Android allows without any permission.
 */
class MediaStoreSaver(private val context: Context) {
    class ReplacementCleanupException(val saved: Saved, cause: Throwable?, val problem: FolderProblem? = null) :
        IOException("Could not remove a previous copy", cause)

    data class Saved(
        /** Of a MediaStore row, or of a file in one of the [ChosenFolders]. */
        val uri: Uri,
        val displayName: String,
        val mimeType: String,
        /** The file's folder like [SaveFolder.location], for example "Music/TanukiDownloader". */
        val location: String,
        val kind: MediaKind,
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val resolution: String? = null,
        val durationMs: Long? = null,
        val sizeBytes: Long? = null,
        /** False for a file that something else put into a chosen folder. Its tags are left alone. */
        val own: Boolean = true,
    )

    @Throws(IOException::class)
    fun save(
        file: File,
        kind: MediaKind,
        replace: List<Saved> = emptyList(),
        /** A folder for which [SaveFolders.isShared] holds, for example "Music/TanukiDownloader". */
        relativePath: String = SaveFolders.default(kind).location,
        title: String? = null,
    ): Saved = synchronized(writeLock) { saveNow(file, kind, replace, relativePath, title) }

    private fun saveNow(
        file: File,
        kind: MediaKind,
        replace: List<Saved>,
        relativePath: String,
        title: String?,
    ): Saved {
        require(SaveFolders.isShared(relativePath, kind))
        val resolver = context.contentResolver
        // Android's own list, because MediaStore adds another ending to a name that doesn't go with the type.
        val mimeType = OutputFiles.mimeTypeFor(file)
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())?.takeIf { it.startsWith(kind.name.lowercase() + "/") }
            ?: throw IOException("Android has no ${kind.name.lowercase()} type for .${file.extension} files")
        val collection = collection(kind)
        val folder = relativePath
        // MediaStore rejects Download as a path for videos and songs, so files there are created through Downloads.
        val insertInto = if (relativePath.substringBefore('/') == SaveFolders.DOWNLOAD) {
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else collection
        val name = if (title == null) file.name else DownloadNames.renamedFile(file.name, title)
        val values = ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, name)
            put(MediaColumns.MIME_TYPE, mimeType)
            put(MediaColumns.RELATIVE_PATH, folder)
            put(MediaColumns.IS_PENDING, 1)
        }
        val pending = resolver.insert(insertInto, values)
            ?: throw IOException("Android refused to create the file in $folder")
        try {
            resolver.openOutputStream(pending)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            } ?: throw IOException("Could not open $folder for writing")
            val published = resolver.update(pending, ContentValues().apply { put(MediaColumns.IS_PENDING, 0) },
                null, null)
            if (published != 1) throw IOException("Could not publish the saved file")
            Log.i(TAG, "published $pending")
        } catch (e: Exception) {
            resolver.delete(pending, null, null)
            throw if (e is IOException) e else IOException(e.message, e)
        }
        // A Downloads row has the same ID in the Video or Audio view. Use that URI so opening and
        // sharing treat it like any other saved file.
        val normalized = ContentUris.withAppendedId(collection, ContentUris.parseId(pending))
        val visible = resolver.query(normalized, arrayOf(MediaColumns._ID), null, null, null)?.use { it.count > 0 } == true
        if (!visible) Log.w(TAG, "Saved $pending is not visible as $normalized")
        val uri = if (visible) normalized else pending
        // Publishing scans the file, so the listed row carries its tagged title and artist.
        val saved = (if (visible) runCatching { findSaved(uri) }.getOrNull() else null)
            ?: readFileDetails(uri, kind) { row ->
                Saved(uri, row.getString(0), mimeType, folder, kind, title = title, resolution = row.resolution(),
                    sizeBytes = file.length())
            }
        Log.i(TAG, "read back $uri")
        removeOld(saved, replace)
        return saved
    }

    /** Deletes the copies that [saved] replaces. The new one is there already and stays if this fails. */
    @Throws(ReplacementCleanupException::class)
    internal fun removeOld(saved: Saved, replace: List<Saved>) {
        try {
            replace.forEach { context.contentResolver.deleteSaved(it.uri) }
        } catch (e: RuntimeException) {
            throw ReplacementCleanupException(saved, e)
        }
    }

    private fun <T> readFileDetails(uri: Uri, kind: MediaKind, read: (Cursor) -> T): T {
        val columns = arrayOf(MediaColumns.DISPLAY_NAME)
        val projection = if (kind == MediaKind.VIDEO) columns + resolutionColumns else columns
        return context.contentResolver.query(uri, projection, null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) read(cursor) else null }
            ?: throw IOException("The saved file is no longer available")
    }

    private fun Cursor.resolution(): String? {
        val widthColumn = getColumnIndex(MediaColumns.WIDTH)
        val heightColumn = getColumnIndex(MediaColumns.HEIGHT)
        if (widthColumn < 0 || heightColumn < 0) return null
        val width = getInt(widthColumn)
        val height = getInt(heightColumn)
        return if (width > 0 && height > 0) "$width × $height" else null
    }

    /** This app's saved copies of a [LinkParser.itemId], newest first, so a new download can skip or replace them. */
    fun findSaved(kind: MediaKind, videoId: String): List<Saved> = query(kind, videoId, null)
        .filter { OutputFiles.videoIdFromName(it.displayName) == videoId }

    internal fun findSaved(uri: Uri): Saved? {
        val id = uri.lastPathSegment?.toLongOrNull() ?: return null
        val kind = MediaKind.entries.firstOrNull { ContentUris.withAppendedId(collection(it), id) == uri } ?: return null
        return query(kind, null, uri).singleOrNull()
    }

    /** The file behind [uri], or null when it is gone. Apps may only open their own files by path from Android 11 on. */
    internal fun path(uri: Uri): File? = context.contentResolver.query(uri, arrayOf(MediaColumns.DATA), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0)?.let(::File) else null }

    /**
     * Deletes files that were still being saved when the app was killed. Android hides them from other
     * apps, but keeps them for a week. Only those added [before] this time, in seconds since 1970, are
     * deleted, so a save that starts in the meantime is safe.
     */
    fun removeUnfinished(before: Long) {
        val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        // Newer Android versions have a query argument for this, but Android 10 only knows this way.
        @Suppress("DEPRECATION") val all = MediaStore.setIncludePending(files)
        val unfinished = context.contentResolver.query(all, arrayOf(MediaColumns._ID),
            "${MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaColumns.IS_PENDING} = 1 AND ${MediaColumns.DATE_ADDED} < ?",
            arrayOf(context.packageName, before.toString()), null)?.use {
            buildList { while (it.moveToNext()) add(ContentUris.withAppendedId(files, it.getLong(0))) }
        }.orEmpty()
        unfinished.forEach { context.contentResolver.delete(it, null, null) }
        if (unfinished.isNotEmpty()) Log.i(TAG, "removed ${unfinished.size} unfinished files")
    }

    /**
     * Finds files the download history remembers, with one query per kind. A file is matched by its
     * URI and name, then by folder and name, then by name alone, because a restore on another phone
     * gives files new URIs (and an old URI may now be a different file). Missing files map to null.
     */
    internal fun locate(files: List<Saved>): Map<Saved, Saved?> {
        val current = files.map { it.kind }.distinct().associateWith { kind -> query(kind, null, null) }
        val byUri = current.values.flatten().associateBy { it.uri }
        // Rows come newest first. Reversed, the newest copy of a repeated name wins.
        val byPath = current.mapValues { (_, rows) -> rows.asReversed().associateBy { it.location to it.displayName } }
        val byName = current.mapValues { (_, rows) -> rows.asReversed().associateBy { it.displayName } }
        return files.associateWith { file ->
            byUri[file.uri]?.takeIf { it.displayName == file.displayName }
                ?: byPath[file.kind]?.get(file.location to file.displayName)
                ?: byName[file.kind]?.get(file.displayName)
        }
    }

    /** The newest of this app's own files of [kind] for each video ID, read with one query. */
    internal fun byVideoId(kind: MediaKind): Map<String, Saved> = buildMap {
        for (file in query(kind, null, null)) OutputFiles.videoIdFromName(file.displayName)?.let { putIfAbsent(it, file) }
    }

    /** This app's own published files of [kind], newest first. */
    private fun query(kind: MediaKind, videoId: String?, fileUri: Uri?): List<Saved> {
        val collection = collection(kind)
        val columns = arrayOf(MediaColumns._ID, MediaColumns.DISPLAY_NAME, MediaColumns.MIME_TYPE,
            MediaColumns.TITLE, MediaColumns.RELATIVE_PATH, MediaColumns.DURATION, MediaColumns.SIZE)
        val projection = when (kind) {
            MediaKind.AUDIO -> columns + arrayOf(MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM)
            MediaKind.VIDEO -> columns + arrayOf(MediaStore.Video.Media.ARTIST) + resolutionColumns
        }
        val selection = "${MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaColumns.IS_PENDING} = 0" +
            if (videoId == null) "" else " AND ${MediaColumns.DISPLAY_NAME} LIKE ?"
        val args = if (videoId == null) arrayOf(context.packageName) else arrayOf(context.packageName, "%[$videoId]%")
        val cursor = context.contentResolver.query(fileUri ?: collection, projection, selection, args,
            "${MediaColumns._ID} DESC") ?: throw IOException("Could not read saved media")
        return cursor.use {
            buildList {
                while (it.moveToNext()) {
                    val uri = ContentUris.withAppendedId(collection, it.getLong(0))
                    val folder = it.getString(4).orEmpty().trimEnd('/')
                    val artist = knownTag(it.getString(7))
                    val album = if (kind == MediaKind.AUDIO) knownTag(it.getString(8)) else null
                    add(Saved(uri, it.getString(1), it.getString(2), folder, kind, it.getString(3), artist, album,
                        it.resolution(), it.getLong(5).takeIf { ms -> ms > 0 }, it.getLong(6).takeIf { size -> size > 0 }))
                }
            }
        }
    }

    private fun knownTag(value: String?): String? =
        value?.takeUnless { it.isBlank() || it == MediaStore.UNKNOWN_STRING }

    private fun collection(kind: MediaKind): Uri = when (kind) {
        MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        MediaKind.AUDIO -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }

    companion object {
        private const val TAG = "MediaStoreSaver"
        private val resolutionColumns = arrayOf(MediaColumns.WIDTH, MediaColumns.HEIGHT)

        /**
         * Parallel downloads can finish together. Publishing pending rows with the same name at the
         * same moment can make MediaStore drop rows, so saves run one at a time. Each save is a local
         * file copy, so waiting is short.
         */
        private val writeLock = Any()
    }
}
