package io.takasoft.tanukidownloader

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/**
 * Replaces the content of a file the app already saved without risking the original.
 *
 * Android can't swap a file atomically and keep its URI, so the file is written in place. If the
 * app is killed or the phone loses power during that write, the file is left cut off. To survive that,
 * the original and a small record of the write are first flushed to [folder], which Android neither
 * clears like a cache nor backs up. They are removed only after the new content has been flushed and
 * read back. Anything still there when the app starts again is an unfinished write, and [recover]
 * puts the original back.
 */
internal class SavedFileRewriter(private val context: Context) {
    private val folder = File(context.noBackupFilesDir, FOLDER)
    private val resolver = context.contentResolver
    private val store = SavedFiles(context)

    /**
     * Writes [updated] over [saved], which must still have the content of [original]. [original] is
     * moved away and becomes the backup. If this throws, the file has its original content, or the
     * backup is kept for the next [recover] when even putting it back failed.
     */
    @Throws(IOException::class)
    fun rewrite(saved: MediaStoreSaver.Saved, original: File, updated: File) = synchronized(lock) {
        val record = Record(saved.uri, saved.displayName, sha256(original.inputStream()), sha256(updated.inputStream()))
        // Another app may have edited the file while its new copy was being made.
        if (contentHash(saved.uri) != record.originalHash) throw IOException("The saved file changed in the meantime")
        val entry = File(folder, UUID.randomUUID().toString())
        Files.createDirectories(entry.toPath())
        try {
            Files.move(original.toPath(), File(entry, BACKUP).toPath())
            flush(File(entry, BACKUP))
            writeRecord(entry, record)
        } catch (e: IOException) {
            discard(entry)
            throw e
        }
        TestHooks.onRewriteStep?.invoke(RewriteStep.RECORDED)
        try {
            write(saved.uri, updated)
            if (contentHash(saved.uri) != record.updatedHash) throw IOException("The new content did not read back")
        } catch (e: IOException) {
            recoverEntry(entry)
            throw e
        } catch (e: RuntimeException) {
            recoverEntry(entry)
            throw e
        }
        TestHooks.onRewriteStep?.invoke(RewriteStep.WRITTEN)
        discard(entry)
    }

    /** Puts back the original of every write that was cut off. Safe to call at any time, and quick when there is none. */
    fun recover() = synchronized(lock) { folder.listFiles().orEmpty().forEach(::recoverEntry) }

    /** Finishes one entry. It is kept for the next try when the file can't be read or written right now, for example without its SD card. */
    private fun recoverEntry(entry: File) {
        try {
            // The saved file is never touched before its record is complete, so without one there is nothing to undo.
            if (!File(entry, RECORD).isFile) return discard(entry)
            val record = readRecord(entry)
            if (store.nameOf(record.uri) != record.name) {
                Log.w(TAG, "a file with an unfinished write is gone")
                return discard(entry)
            }
            val current = contentHash(record.uri)
            if (current != record.originalHash && current != record.updatedHash) {
                write(record.uri, File(entry, BACKUP))
                if (contentHash(record.uri) != record.originalHash) throw IOException("The original did not read back")
                Log.w(TAG, "put back the original after an unfinished write")
            }
            discard(entry)
        } catch (e: IOException) {
            Log.e(TAG, "could not finish an interrupted write, keeping its backup", e)
        } catch (e: JSONException) {
            Log.e(TAG, "could not read the record of an interrupted write, keeping its backup", e)
        } catch (e: RuntimeException) {
            // No longer allowed, or the card was pulled out just now.
            Log.e(TAG, "could not finish an interrupted write, keeping its backup", e)
        }
    }

    private fun write(uri: Uri, file: File) {
        // "wt" truncates first, so a shorter file doesn't keep the old file's tail.
        val target = resolver.openFileDescriptor(uri, "wt") ?: throw IOException("Could not open the saved file for writing")
        ParcelFileDescriptor.AutoCloseOutputStream(target).use { output ->
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                val half = file.length() / 2
                var written = 0L
                while (true) {
                    val count = input.read(buffer, 0, if (written < half) minOf(buffer.size.toLong(), half - written).toInt() else buffer.size)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    written += count
                    if (written == half) TestHooks.onRewriteStep?.invoke(RewriteStep.HALFWAY)
                }
            }
            target.fileDescriptor.sync()
        }
    }

    private fun contentHash(uri: Uri): String =
        sha256(resolver.openInputStream(uri) ?: throw FileNotFoundException("Could not open the saved file"))

    private fun sha256(stream: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        stream.use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** What an unfinished write needs to be undone. */
    private data class Record(val uri: Uri, val name: String, val originalHash: String, val updatedHash: String)

    private fun writeRecord(entry: File, record: Record) {
        val partial = File(entry, "$RECORD.partial")
        FileOutputStream(partial).use { output ->
            output.write(JSONObject().put("uri", record.uri.toString()).put("name", record.name)
                .put("original", record.originalHash).put("updated", record.updatedHash).toString().toByteArray())
            output.fd.sync()
        }
        // The rename makes the record appear complete or not at all.
        Files.move(partial.toPath(), File(entry, RECORD).toPath(), StandardCopyOption.ATOMIC_MOVE)
        flush(entry)
        flush(folder)
        flush(checkNotNull(folder.parentFile))
    }

    private fun readRecord(entry: File): Record = JSONObject(File(entry, RECORD).readText()).run {
        Record(Uri.parse(getString("uri")), getString("name"), getString("original"), getString("updated"))
    }

    /** Removes the record first, so a kill halfway through never leaves a record without its backup. */
    private fun discard(entry: File) {
        Files.deleteIfExists(File(entry, RECORD).toPath())
        flush(entry)
        entry.deleteRecursively()
    }

    /** Flushes a file or a folder's entries to storage, so they survive a power loss. */
    private fun flush(file: File) {
        try {
            val descriptor = Os.open(file.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(descriptor)
            } finally {
                Os.close(descriptor)
            }
        } catch (e: ErrnoException) {
            throw IOException("Could not flush ${file.name}", e)
        }
    }

    companion object {
        private const val TAG = "SavedFileRewriter"
        internal const val FOLDER = "unfinished-writes"
        private const val BACKUP = "original"
        private const val RECORD = "record.json"
        /** One write or recovery at a time in the whole process, so recovery never sees a write that is still running. */
        private val lock = Any()
    }
}

/** The points of a rewrite where a test can stop it. */
internal enum class RewriteStep { RECORDED, HALFWAY, WRITTEN }
