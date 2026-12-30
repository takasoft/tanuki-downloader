package io.takasoft.tanukidownloader

import android.content.Context
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Runs the FFmpeg and FFprobe that youtubedl-android bundles. They must be unpacked first, with
 * [YtDlpRuntime.initFfmpeg] or [YtDlpRuntime.prepareFfmpeg].
 *
 * A run that takes longer than [timeoutMs] is killed and counts as failed. One that reports its
 * progress may take longer, as long as it keeps moving.
 */
internal class BundledFfmpeg(private val context: Context, private val timeoutMs: Long = TimeUnit.MINUTES.toMillis(5)) {
    /** [log] is everything the program printed, for error details. */
    class Result(val ok: Boolean, val log: String)

    /**
     * Runs FFmpeg. With [onProgress], it is told the finished length in milliseconds a few times a
     * second. Interrupting the thread, which cancelling a download does, kills FFmpeg at once.
     */
    fun run(arguments: List<String>, work: File, onProgress: ((Long) -> Unit)? = null): Result {
        val actual = TestHooks.ffmpegArguments?.invoke(arguments) ?: arguments
        if (onProgress == null) return start(FFMPEG, actual, work, null) {}
        val progress = File(work, "progress-${UUID.randomUUID()}.txt")
        try {
            return start(FFMPEG, listOf("-nostats", "-progress", progress.absolutePath) + actual, work, progress, onProgress)
        } finally {
            progress.delete()
        }
    }

    fun probe(arguments: List<String>, work: File): Result = start(FFPROBE, arguments, work, null) {}

    /**
     * The output goes to a file rather than a pipe, because reading a pipe would block until the
     * program exits and ignore both the time limit and a cancel.
     */
    private fun start(program: String, arguments: List<String>, work: File, progress: File?, onProgress: (Long) -> Unit): Result {
        val log = File(work, "ffmpeg-${UUID.randomUUID()}.log")
        val process = command(context, work, arguments, program).redirectErrorStream(true).redirectOutput(log).start()
        try {
            var deadline = SystemClock.elapsedRealtime() + timeoutMs
            var reached = 0L
            while (!process.waitFor(if (progress == null) timeoutMs else POLL_MS, TimeUnit.MILLISECONDS)) {
                val now = SystemClock.elapsedRealtime()
                val position = progress?.let(::finishedMs) ?: 0
                if (position > reached) {
                    reached = position
                    deadline = now + timeoutMs
                    onProgress(position)
                } else if (now >= deadline) {
                    Log.w(TAG, "$program made no progress for $timeoutMs ms, stopping it")
                    return Result(false, log.readText() + "\nStopped after ${timeoutMs / 1000} seconds without progress")
                }
            }
            val ok = process.exitValue() == 0
            val text = log.readText()
            if (!ok) Log.w(TAG, "$program failed: ${text.takeLast(2000)}")
            return Result(ok, text)
        } finally {
            if (process.isAlive) kill(process, log)
            log.delete()
        }
    }

    /** The last position FFmpeg wrote. The file grows with each report, so only its end is read. */
    private fun finishedMs(progress: File): Long? {
        if (!progress.isFile) return null
        val tail = RandomAccessFile(progress, "r").use { file ->
            file.seek((file.length() - 1024).coerceAtLeast(0))
            ByteArray((file.length() - file.filePointer).toInt()).also(file::readFully).decodeToString()
        }
        return POSITION.findAll(tail).lastOrNull()?.groupValues?.get(1)?.toLongOrNull()?.div(1000)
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
        private const val TAG = "BundledFfmpeg"
        private const val FFMPEG = "libffmpeg.so"
        private const val FFPROBE = "libffprobe.so"
        private const val POLL_MS = 250L
        // A line break at the end, so a half-written number is never read.
        private val POSITION = Regex("""out_time_us=(\d+)\s*\n""")

        // youtubedl-android extracts FFmpeg's libraries separately from the executable.
        fun command(context: Context, work: File, arguments: List<String>, program: String = FFMPEG): ProcessBuilder {
            val binary = File(context.applicationInfo.nativeLibraryDir, program)
            val packages = File(context.noBackupFilesDir, "youtubedl-android/packages")
            return ProcessBuilder(listOf(binary.absolutePath) + arguments).apply {
                environment()["LD_LIBRARY_PATH"] = "${File(packages, "ffmpeg/usr/lib")}:${File(packages, "python/usr/lib")}"
                environment()["TMPDIR"] = work.absolutePath
            }
        }
    }
}