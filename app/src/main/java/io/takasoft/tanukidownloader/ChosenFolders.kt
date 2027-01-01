package io.takasoft.tanukidownloader

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Saves and finds files in folders that the user opened in Android's folder picker, on the phone, an SD card, or a USB
 * drive. Android gives this app lasting access to such a folder and everything in it, until the user takes that away or
 * removes the app. MediaStore never tells it about these files, because it only shows an app its own.
 *
 * Folders that were used earlier stay readable, so their files still count as saved and can be played.
 *
 * All functions block.
 */
internal class ChosenFolders(private val context: Context) {
    private val resolver = context.contentResolver
    private val ownFiles = OwnFiles(File(context.filesDir, OwnFiles.FILE_NAME))

    // ---- choosing

    /**
     * What to remember for a folder that the user just picked, or null when the app can't save there. A folder that
     * MediaStore can write to is remembered by its path. Every other one needs the picker's permission, which is kept.
     */
    fun choose(tree: Uri, kind: MediaKind): SaveFolder? = try {
        when (tree.authority) {
            STORAGE -> {
                val (root, path) = split(DocumentsContract.getTreeDocumentId(tree))
                val storage = storageOf(root)
                val onPhone = if (root == DOCUMENTS) listOf("Documents", path).filter { it.isNotEmpty() }.joinToString("/") else path
                // MediaStore finds no videos or songs in a folder that hides them.
                if (storage == Storage.PHONE && SaveFolders.isShared(onPhone, kind) && !hides(tree)) SaveFolder(onPhone)
                else {
                    val known = tree in trees()
                    resolver.takePersistableUriPermission(tree, READ_WRITE)
                    if (usable(tree)) SaveFolder(storage.location(onPhone), tree.toString())
                    else {
                        if (!known) resolver.releasePersistableUriPermission(tree, READ_WRITE)
                        null
                    }
                }
            }
            DOWNLOADS -> downloadsPath(tree)?.takeIf { SaveFolders.isShared(it, kind) && !hides(tree) }?.let { SaveFolder(it) }
            else -> null
        }
    } catch (e: IOException) {
        Log.w(TAG, "the picked folder can't be used", e)
        null
    } catch (e: RuntimeException) {
        // Android reports a folder that disappeared meanwhile, or that it doesn't hand out, in several ways.
        Log.w(TAG, "the picked folder can't be used", e)
        null
    }

    /** The path of a folder that was picked under "Downloads" in the picker's menu, where folders have numbers instead of paths. */
    private fun downloadsPath(tree: Uri): String? {
        val id = DocumentsContract.getTreeDocumentId(tree)
        if (id == "downloads") return SaveFolders.DOWNLOAD
        val path = if (id.startsWith("raw:")) id.removePrefix("raw:") else {
            // Android only tells where a file is once it is open.
            val probe = create(tree, unfinishedName())
            try {
                open(probe, "w").use { Os.readlink("/proc/self/fd/${it.fd}") }.substringBeforeLast('/')
            } catch (e: ErrnoException) {
                throw IOException("Could not find the folder's path", e)
            } finally {
                DocumentsContract.deleteDocument(resolver, probe)
            }
        }
        return ON_PHONE.find(path)?.groupValues?.get(1)
    }

    /** What the settings should say about [folder], or null when all is well. */
    fun note(folder: SaveFolder): FolderNote? {
        val tree = folder.tree?.let(Uri::parse) ?: return null
        return when {
            !usable(tree) -> FolderNote.GONE
            Storage.of(folder.location) == Storage.USB -> FolderNote.USB
            hides(tree) -> FolderNote.HIDDEN
            else -> null
        }
    }

    /** Whether files can be saved in [tree] right now. */
    private fun usable(tree: Uri): Boolean = tree in trees() && try {
        canCreateIn(tree)
    } catch (e: RuntimeException) {
        Log.i(TAG, "a chosen folder isn't available: ${e.message}")
        false
    }

    private fun canCreateIn(tree: Uri): Boolean = query(folderOf(tree), Document.COLUMN_FLAGS) { it.getInt(0) }
        .orEmpty().any { it and Document.FLAG_DIR_SUPPORTS_CREATE != 0 }

    private fun hides(tree: Uri): Boolean = list(tree).orEmpty().any { it.name == ".nomedia" }

    /** Every folder that the app may still use, also the ones that were chosen earlier. */
    private fun trees(): List<Uri> = resolver.persistedUriPermissions
        .filter { it.isReadPermission && it.isWritePermission && it.uri.authority == STORAGE }.map { it.uri }

    /** The folders that can be used right now. It changes when a card or drive comes or goes. */
    fun available(): Set<Uri> = trees().filter(::usable).toSet()

    // ---- saving

    /**
     * Copies [file] into [folder]. It is written under a hidden name and gets its real one when it is complete, because
     * nothing outside MediaStore's own folders can keep other apps from seeing an unfinished file. [removeUnfinished]
     * deletes what is left after the app was killed.
     */
    @Throws(IOException::class)
    fun save(file: File, kind: MediaKind, folder: SaveFolder, title: String?): MediaStoreSaver.Saved {
        val tree = Uri.parse(folder.tree)
        val name = if (title == null) file.name else DownloadNames.renamedFile(file.name, title)
        val unfinished = unfinishedName()
        writing += unfinished
        var target: Uri? = null
        try {
            // Android can still allow it for a moment after the lasting access is gone, but the file would be lost to the app then.
            if (tree !in trees()) throw IOException("The app has no lasting access to the chosen folder")
            val part = create(tree, unfinished)
            target = part
            write(file, part)
            // Android picks a free name and then renames, so two files with one name must not do that at once.
            val saved = synchronized(renaming) { DocumentsContract.renameDocument(resolver, part, name) }
                ?: throw IOException("The file kept its temporary name")
            target = saved
            val entry = entry(saved) ?: throw IOException("The saved file is not there")
            if (entry.size != file.length()) throw IOException("The saved file has ${entry.size} bytes instead of ${file.length()}")
            ownFiles.add(saved)
            listChanged()
            Log.i(TAG, "saved $unfinished")
            return details(entry, kind)
        } catch (e: Exception) {
            target?.let(::deleteQuietly)
            throw if (e is IOException) e else IOException(e.message, e)
        } finally {
            writing -= unfinished
        }
    }

    private fun write(file: File, target: Uri) {
        val descriptor = open(target, "w")
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
            // The open file tells about the storage it is on, also for a USB drive, which Android hides from apps otherwise.
            val free = try {
                Os.fstatvfs(descriptor.fileDescriptor).let { it.f_bavail * it.f_frsize }
            } catch (e: ErrnoException) {
                Long.MAX_VALUE
            }
            if (free < file.length()) throw IOException("$NO_SPACE: $free bytes are free, but ${file.length()} are needed")
            file.inputStream().use { input ->
                val buffer = ByteArray(256 * 1024)
                var written = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    val before = written
                    written += count
                    if (before < file.length() / 2 && written >= file.length() / 2) TestHooks.onFolderSaveHalfway?.invoke()
                }
            }
            descriptor.fileDescriptor.sync()
        }
    }

    /** Why saving in [folder] failed with [error]. */
    fun problem(folder: SaveFolder, error: IOException): FolderProblem = when {
        NO_SPACE in error.message.orEmpty() || "ENOSPC" in error.message.orEmpty() -> FolderProblem.FULL
        !usable(Uri.parse(folder.tree)) -> FolderProblem.GONE
        else -> FolderProblem.NOT_WRITTEN
    }

    /**
     * Deletes files that were being saved when the app was killed. A folder that isn't available now is looked at when
     * it comes back.
     */
    fun removeUnfinished() {
        for (file in trees().flatMap { list(it).orEmpty() }) {
            if (UNFINISHED.matches(file.name) && file.name !in writing) {
                deleteQuietly(file.uri)
                Log.i(TAG, "removed an unfinished file")
            }
        }
    }

    private fun deleteQuietly(uri: Uri) {
        try {
            resolver.deleteSaved(uri)
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not delete a file", e)
        }
    }

    // ---- finding

    /** The saved copies of a [LinkParser.itemId], newest first. They are known by their names, like all saved files. */
    fun findSaved(kind: MediaKind, itemId: String): List<MediaStoreSaver.Saved> = entries(kind)
        .filter { OutputFiles.videoIdFromName(it.name) == itemId }.map { details(it, kind) }

    /** A file for each item ID, without the tags and length, which would mean opening every file. */
    fun byItemId(kind: MediaKind): Map<String, MediaStoreSaver.Saved> = buildMap {
        for (file in entries(kind)) OutputFiles.videoIdFromName(file.name)?.let { putIfAbsent(it, saved(file, kind)) }
    }

    /** The file that [saved] stands for as it is now, or null when it is gone or its folder isn't available. */
    fun locate(saved: MediaStoreSaver.Saved): MediaStoreSaver.Saved? =
        entry(saved.uri)?.takeIf { it.name == saved.displayName }?.let { saved.copy(sizeBytes = it.size) }

    /**
     * A file with the name and kind of [saved] in any chosen folder, for example because the user moved it there. The same
     * name doesn't make it the app's own.
     */
    fun sameName(saved: MediaStoreSaver.Saved): MediaStoreSaver.Saved? = entries(saved.kind).firstOrNull { it.name == saved.displayName }
        ?.let { saved.copy(uri = it.uri, location = it.location, sizeBytes = it.size, own = ownFiles.has(it.uri)) }

    /** The name of the file at [uri], or null when it is gone for sure. Throws while that can't be known, for example without its SD card. */
    @Throws(IOException::class)
    fun nameOf(uri: Uri): String? = entry(uri)?.name
        ?: if (resolver.isGone(uri)) null else throw IOException("The folder of the saved file isn't available")

    /** Whether the folder of the file at [uri] can be used right now. */
    fun isAvailable(uri: Uri): Boolean = usable(treeOf(uri))

    /** Lets the files of a restored download list count as this app's own again. */
    fun remember(files: List<MediaStoreSaver.Saved>) = ownFiles.add(*files.filter { it.own && isChosen(it.uri) }.map { it.uri }.toTypedArray())

    private class Entry(val uri: Uri, val location: String, val name: String, val type: String, val size: Long, val changed: Long)

    private fun entries(kind: MediaKind): List<Entry> = trees().flatMap { list(it).orEmpty() }
        .filter { !it.name.startsWith('.') && OutputFiles.kindOf(it.name, it.type) == kind }.sortedByDescending { it.changed }
        // The picker has two addresses for folders in Documents.
        .distinctBy { it.location to it.name }

    /**
     * The files in [tree], or null when it isn't available. A playlist asks once per song, and a folder can have
     * thousands of files, so a list is used for a few seconds.
     */
    private fun list(tree: Uri): List<Entry>? {
        val now = SystemClock.elapsedRealtime()
        val changes = changed.get()
        lists[tree]?.let { (read, files) -> if (now - read < LIST_MS) return files }
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val files = try {
            val location = locationOf(tree)
            query(children, *COLUMNS) { row -> entry(DocumentsContract.buildDocumentUriUsingTree(tree, row.getString(0)), location, row) }
        } catch (e: RuntimeException) {
            Log.i(TAG, "a chosen folder can't be read: ${e.message}")
            null
        } ?: return null
        // A file that was saved or deleted while this was read may be missing in it, or still there.
        if (changes == changed.get()) lists[tree] = now to files
        return files
    }

    private fun entry(uri: Uri): Entry? = try {
        query(uri, *COLUMNS) { entry(uri, locationOf(uri), it) }?.firstOrNull()
    } catch (e: RuntimeException) {
        // Android's answer for a file that is gone is often an exception.
        Log.i(TAG, "a file in a chosen folder can't be read: ${e.message}")
        null
    }

    private fun entry(uri: Uri, location: String, row: Cursor) = Entry(uri, location, row.getString(1).orEmpty(), row.getString(2).orEmpty(), row.getLong(3), row.getLong(4))

    private fun <T> query(uri: Uri, vararg columns: String, read: (Cursor) -> T): List<T>? =
        resolver.query(uri, columns, null, null, null)?.use { rows -> buildList { while (rows.moveToNext()) add(read(rows)) } }

    private fun saved(file: Entry, kind: MediaKind) = MediaStoreSaver.Saved(file.uri, file.name,
        OutputFiles.mimeTypeFor(File(file.name)) ?: file.type, file.location, kind, sizeBytes = file.size.takeIf { it > 0 }, own = ownFiles.has(file.uri))

    /** [file] with its tags, length, and resolution, which MediaStore would know for the app's other files. */
    private fun details(file: Entry, kind: MediaKind): MediaStoreSaver.Saved {
        val plain = saved(file, kind).copy(title = file.name.substringBeforeLast('.'))
        val media = MediaMetadataRetriever()
        return try {
            media.setDataSource(context, file.uri)
            fun text(key: Int) = media.extractMetadata(key)?.takeIf { it.isNotBlank() }
            fun number(key: Int) = text(key)?.toLongOrNull()?.takeIf { it > 0 }
            val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            plain.copy(title = text(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: plain.title, artist = text(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                album = if (kind == MediaKind.AUDIO) text(MediaMetadataRetriever.METADATA_KEY_ALBUM) else null,
                resolution = if (kind == MediaKind.VIDEO && width != null && height != null) "$width × $height" else null,
                durationMs = number(MediaMetadataRetriever.METADATA_KEY_DURATION))
        } catch (e: RuntimeException) {
            // Damaged or unusual files. They can still be played and shared.
            Log.i(TAG, "could not read the details of a saved file: ${e.message}")
            plain
        } finally {
            media.release()
        }
    }

    // ---- addresses

    private fun folderOf(tree: Uri): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    private fun treeOf(file: Uri): Uri = DocumentsContract.buildTreeDocumentUri(file.authority, DocumentsContract.getTreeDocumentId(file))

    /** The location of a folder or of a file in it. */
    private fun locationOf(uri: Uri): String {
        val (root, path) = split(DocumentsContract.getTreeDocumentId(uri))
        return storageOf(root).location(if (root == DOCUMENTS) listOf("Documents", path).filter { it.isNotEmpty() }.joinToString("/") else path)
    }

    /** Android lists SD cards to apps, but not USB drives. Only ask for a folder that is available. */
    private fun storageOf(root: String): Storage = when {
        root == PRIMARY || root == DOCUMENTS -> Storage.PHONE
        context.getSystemService(StorageManager::class.java).storageVolumes.any { it.uuid.equals(root, ignoreCase = true) } -> Storage.SD_CARD
        else -> Storage.USB
    }

    private fun create(tree: Uri, name: String): Uri =
        // This type keeps Android from adding another ending to the name.
        DocumentsContract.createDocument(resolver, folderOf(tree), "application/octet-stream", name)
            ?: throw IOException("Android refused to create a file in the chosen folder")

    private fun open(uri: Uri, mode: String): ParcelFileDescriptor =
        resolver.openFileDescriptor(uri, mode) ?: throw IOException("Could not open a file in the chosen folder")

    companion object {
        private const val TAG = "ChosenFolders"
        /** Android's provider for the phone's storage, SD cards, and USB drives. */
        private const val STORAGE = "com.android.externalstorage.documents"
        private const val DOWNLOADS = "com.android.providers.downloads.documents"
        private const val PRIMARY = "primary"
        /** Another name of that provider for the phone's Documents folder. */
        private const val DOCUMENTS = "home"
        private const val READ_WRITE = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        private const val NO_SPACE = "No space left on device"
        private const val LIST_MS = 3_000L
        private val COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        /** The path on the phone's storage in the ways that Android writes it. */
        private val ON_PHONE = Regex("""/(?:emulated|media)/\d+/(.+)$""")
        internal val UNFINISHED = Regex("""\.tanuki-[0-9a-f-]{36}\.part(?: \(\d+\))?""")
        private fun unfinishedName() = ".tanuki-${UUID.randomUUID()}.part"

        /** The unfinished files of saves that are running in this process. */
        private val writing: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val renaming = Any()
        private val changed = AtomicInteger()
        private val lists = ConcurrentHashMap<Uri, Pair<Long, List<Entry>>>()

        /** Whether [uri] is a file in a chosen folder, and not one of MediaStore's. */
        fun isChosen(uri: Uri): Boolean = uri.authority == STORAGE

        /** Whether [uri] is a file in a folder that was opened in the picker. */
        fun isFileInTree(uri: Uri): Boolean = isChosen(uri) && uri.pathSegments.let { it.size == 4 && it[0] == "tree" && it[2] == "document" }

        fun listChanged() {
            changed.incrementAndGet()
            lists.clear()
        }

        /** The storage and the path in an ID such as `primary:Movies/Clips`. */
        internal fun split(id: String): Pair<String, String> = id.substringBefore(':') to id.substringAfter(':', "").trim('/')

        /** Where the picker opens: at the folder in use, or next to the default one, which may not exist yet. */
        fun pickerStart(folder: SaveFolder, kind: MediaKind): Uri = folder.tree?.let(Uri::parse)
            ?.let { DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it)) }
            ?: DocumentsContract.buildDocumentUri(STORAGE, "$PRIMARY:" +
                if (folder == SaveFolders.default(kind)) folder.location.substringBefore('/') else folder.location)
    }
}

/**
 * The files that this app saved in chosen folders, one address per line. Android keeps such a list only for MediaStore's
 * files. Other files there can look the same, for example ones from yt-dlp on a computer. They count as saved too, but the
 * app never changes their tags by itself.
 */
internal class OwnFiles(private val file: File) {
    fun has(uri: Uri): Boolean = synchronized(lock) { uri.toString() in read() }

    fun add(vararg uris: Uri) = synchronized(lock) {
        val new = uris.map { it.toString() }.distinct() - read()
        if (new.isEmpty()) return@synchronized
        try {
            file.appendText(new.joinToString("") { "$it\n" })
            known = file.path to read() + new
        } catch (e: IOException) {
            // The saved file is fine. It only won't get the names of other playlists.
            Log.w("OwnFiles", "could not remember a saved file", e)
        }
    }

    private fun read(): Set<String> {
        known?.let { (path, files) -> if (path == file.path && file.isFile) return files }
        val files = try {
            file.readLines().filter { it.isNotEmpty() }.toSet()
        } catch (e: FileNotFoundException) {
            emptySet()
        } catch (e: IOException) {
            // Not being sure means leaving the files alone.
            Log.w("OwnFiles", "could not read the list of own files", e)
            return emptySet()
        }
        known = file.path to files
        return files
    }

    companion object {
        /** Listed in the backup rules, so keep it. */
        const val FILE_NAME = "files-in-chosen-folders.txt"
        private val lock = Any()
        private var known: Pair<String, Set<String>>? = null
    }
}

/** Deletes a saved file wherever it is. One that is gone already is fine. */
internal fun ContentResolver.deleteSaved(uri: Uri) {
    if (!ChosenFolders.isChosen(uri)) {
        delete(uri, null, null)
        return
    }
    try {
        check(DocumentsContract.deleteDocument(this, uri)) { "Android did not delete the file" }
    } catch (e: FileNotFoundException) {
        if (!isGone(uri)) throw IllegalStateException("Could not delete a file in a chosen folder", e)
    } catch (e: RuntimeException) {
        if (!isGone(uri)) throw e
    } finally {
        ChosenFolders.listChanged()
    }
}

/**
 * Whether the file at [uri] isn't in its chosen folder any more. Android gives the same answers for a missing file, a missing
 * SD card, and lost access, so only a folder that can be read and doesn't have the file tells.
 */
private fun ContentResolver.isGone(uri: Uri): Boolean {
    fun names(address: Uri) = query(address, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
        ?.use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }
    val folder = DocumentsContract.getTreeDocumentId(uri)
    val name = DocumentsContract.getDocumentId(uri).substringAfterLast('/').substringAfterLast(':')
    return try {
        val files = names(DocumentsContract.buildChildDocumentsUriUsingTree(uri, folder))
        // Android lists nothing when the card is pulled out just then, so the folder has to be there afterwards too.
        files != null && name !in files && !names(DocumentsContract.buildDocumentUriUsingTree(uri, folder)).isNullOrEmpty()
    } catch (e: RuntimeException) {
        false
    }
}
