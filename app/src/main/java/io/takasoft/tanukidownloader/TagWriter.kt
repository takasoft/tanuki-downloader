package io.takasoft.tanukidownloader

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Writes tags into downloads with the FFmpeg that youtubedl-android bundles. Every step copies the
 * streams without re-encoding into a new file, so a failed step leaves the input untouched.
 *
 * Call these after [YtDlpRuntime.initFfmpeg] or [YtDlpRuntime.prepareFfmpeg], which unpack FFmpeg on first run.
 */
internal class TagWriter(private val context: Context, timeoutMs: Long = TimeUnit.MINUTES.toMillis(5)) {
    private val ffmpeg = BundledFfmpeg(context, timeoutMs)
    private val rewriter = SavedFileRewriter(context)

    /**
     * Applies [edits] and an optional [cover] to [file] in place. If adding the cover fails, the edits
     * are tried without it, and if those fail too, [file] stays as yt-dlp made it, so tagging never
     * fails a download. Returns whether the file was changed.
     */
    fun tagDownload(file: File, edits: TagEdits, cover: File?, work: File): Boolean {
        if (edits.isEmpty && cover == null) return false
        val output = File(work, "tagged-${UUID.randomUUID()}.${file.extension}")
        try {
            if (cover != null) {
                if (run(TagCommands.write(file, output, edits, cover), work)) return replace(file, output)
                Log.w(TAG, "could not add cover art, saving without it")
            }
            if (!edits.isEmpty) {
                if (run(TagCommands.write(file, output, edits), work)) return replace(file, output)
                Log.w(TAG, "could not write tags, saving the file as yt-dlp made it")
            }
            return false
        } finally {
            output.delete()
        }
    }

    private fun replace(file: File, with: File): Boolean = try {
        Files.move(with.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        true
    } catch (e: IOException) {
        Log.w(TAG, "could not replace ${file.name} with its tagged copy", e)
        false
    }

    /** The global tags of [file], or null when FFmpeg can't read them. */
    fun readTags(file: File, work: File): Map<String, String>? {
        val output = File(work, "tags-${UUID.randomUUID()}.txt")
        try {
            if (!run(TagCommands.read(file, output), work)) return null
            return FfMetadata.parse(output.readText())
        } finally {
            output.delete()
        }
    }

    /** The grouping tag of a saved file, or null when it has none or can't be read. */
    fun savedGrouping(uri: Uri, extension: String, work: File): String? {
        rewriter.recover()
        val copy = File(work, "saved-${UUID.randomUUID()}.$extension")
        return try {
            if (!copyFrom(uri, copy)) null else readTags(copy, work)?.get("grouping")
        } finally {
            copy.delete()
        }
    }

    /**
     * Adds [membership]'s line to the grouping tag of a file this app already saved, without
     * downloading it again. All other tags and the cover art are copied as they are. The file is
     * replaced only after the new copy reads back correctly, and [SavedFileRewriter] puts the original
     * back if writing it fails or is cut off. Files the app can't write, for example after a
     * reinstall, are skipped, and so are files that it didn't save.
     */
    fun addPlaylist(saved: MediaStoreSaver.Saved, membership: PlaylistMembership, work: File): Result {
        val extension = saved.displayName.substringAfterLast('.', "")
        if (extension.isEmpty() || !saved.own) return Result.SKIPPED
        // A write that was cut off earlier must not become the source of the new copy.
        rewriter.recover()
        val original = File(work, "original.$extension")
        val updated = File(work, "updated.$extension")
        if (!copyFrom(saved.uri, original)) return Result.SKIPPED
        val tags = readTags(original, work) ?: return Result.FAILED
        val current = tags["grouping"]
        val grouping = PlaylistGrouping.merged(current, membership)
        if (grouping == current) return Result.UNCHANGED
        if (!run(TagCommands.write(original, updated, TagEdits(grouping = grouping)), work)) return Result.FAILED
        if (readTags(updated, work)?.get("grouping") != grouping || updated.length() == 0L) {
            Log.w(TAG, "the updated copy did not read back correctly")
            return Result.FAILED
        }
        return try {
            rewriter.rewrite(saved, original, updated)
            Result.UPDATED
        } catch (e: IOException) {
            Log.w(TAG, "could not write the updated tags back", e)
            Result.FAILED
        } catch (e: RuntimeException) {
            Log.w(TAG, "not able to change ${saved.displayName}", e)
            Result.SKIPPED
        }
    }

    enum class Result { UPDATED, UNCHANGED, SKIPPED, FAILED }

    /** Copies [uri] into [file]. False when the file is gone or this app may not read it. */
    private fun copyFrom(uri: Uri, file: File): Boolean = try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { input.copyTo(it) }
        } != null
    } catch (e: FileNotFoundException) {
        false
    } catch (e: RuntimeException) {
        // No longer allowed, or gone from a chosen folder.
        false
    }

    private fun run(arguments: List<String>, work: File): Boolean = ffmpeg.run(arguments, work).ok

    private companion object {
        const val TAG = "TagWriter"
    }
}
