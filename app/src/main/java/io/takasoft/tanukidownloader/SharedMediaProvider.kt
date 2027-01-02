package io.takasoft.tanukidownloader

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/** Provides read-only, filename-bearing URIs without copying the saved file into a share cache. */
class SharedMediaProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Shared media is read-only")
        val source = sourceUri(uri) ?: throw FileNotFoundException("Invalid shared media URI")
        return withProviderIdentity {
            try {
                requireNotNull(context).contentResolver.openFileDescriptor(source, "r")
            } catch (e: RuntimeException) {
                // Access can be taken away after a file was shared, and a file in a chosen folder can be gone.
                null
            } ?: throw FileNotFoundException("Shared media is no longer available")
        }
    }

    override fun getType(uri: Uri): String? {
        val source = sourceUri(uri) ?: return null
        // Android's provider for chosen folders goes by its own list, which calls some songs something else.
        if (ChosenFolders.isChosen(source)) OutputFiles.mimeTypeFor(File(uri.lastPathSegment.orEmpty()))?.let { return it }
        return withProviderIdentity {
            try {
                requireNotNull(context).contentResolver.getType(source)
            } catch (e: RuntimeException) {
                null
            }
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val source = sourceUri(uri) ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val metadata = withProviderIdentity {
            try {
                requireNotNull(context).contentResolver.query(
                    source, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null,
                )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) to cursor.getLong(1) else null }
            } catch (e: RuntimeException) {
                null
            }
        } ?: return null
        return MatrixCursor(columns).apply {
            addRow(columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> metadata.first
                    OpenableColumns.SIZE -> metadata.second
                    else -> null
                }
            })
        }
    }

    // The recipient is granted only the wrapper URI. Read the file as this app.
    private inline fun <T> withProviderIdentity(block: () -> T): T {
        val token = Binder.clearCallingIdentity()
        try {
            return block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    companion object {
        private const val FOLDER = "folder"

        /**
         * Maps a wrapper URI back to the MediaStore item it stands for. Paths are `kind/id/name`
         * for the primary volume, and `kind/volume/id/name` for SD cards and USB drives. A file in one of the
         * [ChosenFolders] has no such ID, so its path is `folder/address/name`. Another app can only open the
         * addresses that this app has handed to it, because the provider isn't exported.
         */
        internal fun sourceUri(uri: Uri): Uri? {
            val parts = uri.pathSegments
            if (parts.size == 3 && parts[0] == FOLDER) return Uri.parse(parts[1]).takeIf(ChosenFolders::isFileInTree)
            val (kind, volume, id) = sharedMediaPath(uri.pathSegments) ?: return null
            val collection = when (kind) {
                MediaKind.AUDIO -> MediaStore.Audio.Media.getContentUri(volume)
                MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(volume)
            }
            return ContentUris.withAppendedId(collection, id)
        }

        internal fun uriFor(context: Context, file: MediaStoreSaver.Saved): Uri {
            if (ChosenFolders.isChosen(file.uri)) {
                return Uri.Builder().scheme("content").authority("${context.packageName}.sharedmedia")
                    .appendPath(FOLDER).appendPath(file.uri.toString()).appendPath(file.displayName).build()
            }
            val volume = file.uri.pathSegments.firstOrNull() ?: MediaStore.VOLUME_EXTERNAL_PRIMARY
            return Uri.Builder().scheme("content").authority("${context.packageName}.sharedmedia")
                .appendPath(if (file.kind == MediaKind.AUDIO) "audio" else "video")
                .apply { if (volume != MediaStore.VOLUME_EXTERNAL_PRIMARY) appendPath(volume) }
                .appendPath(ContentUris.parseId(file.uri).toString())
                .appendPath(file.displayName)
                .build()
        }
    }
}

private val volumeName = Regex("[a-z0-9_-]+")

/** Parses a wrapper path into its kind, MediaStore volume, and row id, or null if it is malformed. */
internal fun sharedMediaPath(parts: List<String>): Triple<MediaKind, String, Long>? {
    val volume = when (parts.size) {
        3 -> MediaStore.VOLUME_EXTERNAL_PRIMARY
        // "external" is a merged view, not a real volume, so it is never a valid source.
        4 -> parts[1].takeIf { volumeName.matches(it) && it != MediaStore.VOLUME_EXTERNAL } ?: return null
        else -> return null
    }
    val kind = when (parts[0]) {
        "audio" -> MediaKind.AUDIO
        "video" -> MediaKind.VIDEO
        else -> return null
    }
    val id = parts[parts.size - 2].toLongOrNull()?.takeIf { it > 0 } ?: return null
    return Triple(kind, volume, id)
}
