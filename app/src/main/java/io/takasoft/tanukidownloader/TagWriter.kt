package io.takasoft.tanukidownloader

import android.content.Context
import android.net.Uri
import android.system.ErrnoException
import android.system.Os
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
 * Call these inside [YtDlpRuntime.use] after [YtDlpRuntime.initFfmpeg], which unpacks FFmpeg on first run.
 */
internal class TagWriter(private val context: Context, private val timeoutMs: Long = TimeUnit.MINUTES.toMillis(5)) {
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
     * back if writing it fails or is cut off. Files the app can no longer write, for example after a
     * reinstall, are skipped.
     */
    fun addPlaylist(saved: MediaStoreSaver.Saved, membership: PlaylistMembership, work: File): Result {
        val extension = saved.displayName.substringAfterLast('.', "")
        if (extension.isEmpty()) return Result.SKIPPED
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
        } catch (e: SecurityException) {
            Log.w(TAG, "no longer allowed to change ${saved.displayName}", e)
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
    } catch (e: SecurityException) {
        false
    }

    /**
     * Runs FFmpeg and reports whether it succeeded. A run that takes longer than [timeoutMs] is killed
     * and counts as failed. Cancelling the download interrupts the wait, which kills it too. Its output
     * goes to a file rather than a pipe, because reading a pipe would block until FFmpeg exits and
     * ignore both.
     */
    private fun run(arguments: List<String>, work: File): Boolean {
        val log = File(work, "ffmpeg-${UUID.randomUUID()}.log")
        val process = bundledFfmpeg(context, work, TestHooks.ffmpegArguments?.invoke(arguments) ?: arguments)
            .redirectErrorStream(true).redirectOutput(log).start()
        try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "FFmpeg took longer than $timeoutMs ms, stopping it")
                return false
            }
            val ok = process.exitValue() == 0
            if (!ok) Log.w(TAG, "FFmpeg failed: ${log.readText().takeLast(2000)}")
            return ok
        } finally {
            if (process.isAlive) kill(process, log)
            log.delete()
        }
    }

    /**
     * Ends [process] with SIGKILL. Android's own destroyForcibly() sends only SIGTERM, which a stuck
     * FFmpeg can ignore, and Android has no public way to ask a [Process] for its ID. The process is
     * found by its output instead, because each run writes to its own [log].
     */
    private fun kill(process: Process, log: File) {
        for (id in File("/proc").list().orEmpty().mapNotNull { it.toIntOrNull() }) {
            val output = try {
                Os.readlink("/proc/$id/fd/1")
            } catch (_: ErrnoException) {
                continue // Already gone, or not this app's process.
            }
            if (output.substringAfterLast('/') == log.name) android.os.Process.sendSignal(id, android.os.Process.SIGNAL_KILL)
        }
        process.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) Log.e(TAG, "FFmpeg is still running after SIGKILL")
    }

    companion object {
        private const val TAG = "TagWriter"

        // youtubedl-android extracts FFmpeg's libraries separately from the executable.
        fun bundledFfmpeg(context: Context, work: File, arguments: List<String>): ProcessBuilder {
            val binary = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
            val packages = File(context.noBackupFilesDir, "youtubedl-android/packages")
            return ProcessBuilder(listOf(binary.absolutePath) + arguments).apply {
                environment()["LD_LIBRARY_PATH"] = "${File(packages, "ffmpeg/usr/lib")}:${File(packages, "python/usr/lib")}"
                environment()["TMPDIR"] = work.absolutePath
            }
        }
    }
}
