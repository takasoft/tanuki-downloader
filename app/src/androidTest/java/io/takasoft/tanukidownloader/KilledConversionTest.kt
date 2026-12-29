package io.takasoft.tanukidownloader

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Process
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Kills the app in the middle of a conversion, then opens it again. No part of a song is left, the video
 * is unchanged, and Retry makes the song. The steps are separate instrumentation calls, chosen with the
 * `killedConversion` argument: `kill` ends in a crash report because the process dies, and `verify` must
 * pass after it. The release gate runs both.
 */
@SeparateRun
@RunWith(AndroidJUnit4::class)
class KilledConversionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val ui = UiDriver(instrumentation)
    private val store = MediaStoreSaver(context)
    private val work = File(context.filesDir, "killed-conversion")
    private val notes = context.getSharedPreferences("killed-conversion-test", Context.MODE_PRIVATE)
    private val history = File(context.filesDir, DownloadHistory.FILE_NAME)

    @get:Rule val artifacts = FailureArtifacts(instrumentation)

    @Test
    fun aKilledConversionLeavesNothingAndCanBeRetried() {
        val step = InstrumentationRegistry.getArguments().getString("killedConversion")
        assumeTrue("Run with -e killedConversion <step>", step != null)
        when (step) {
            "kill" -> kill()
            "verify" -> verify()
            else -> error("Unknown step $step")
        }
    }

    private fun kill() {
        val id = Fixtures.videoId()
        work.mkdirs()
        Fixtures.initFfmpeg(context)
        val video = File(work, "Killed clip [$id].mp4")
        check(Fixtures.video(context, work, "killed", seconds = 30, title = "Killed clip").renameTo(video))
        // This step ends without any cleanup, so the next one finds what it needs in these notes.
        check(notes.edit().putString("id", id).commit())
        val saved = store.save(video, MediaKind.VIDEO)
        val url = "https://www.youtube.com/watch?v=$id"
        val options = DownloadOptions(MediaKind.VIDEO, VideoQuality.AUTO, false, saved.location)
        val others = DownloadHistoryStore(history).read()
        DownloadHistoryStore(history).write(others + DownloadItem("killed-$id", url, MediaKind.VIDEO, 1, phase = Phase.Done, status = "Saved",
            saved = saved, request = DownloadRequest(listOf(DownloadSource(url, null)), options), createdAt = 1, finishedAt = 2).toRecord())
        // Being killed while the song is written to the Music folder leaves a hidden, unfinished file like this one.
        val unfinished = context.contentResolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "Unfinished [$id].m4a")
                put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, SaveFolders().relativePath(MediaKind.AUDIO))
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            })
        context.contentResolver.openOutputStream(checkNotNull(unfinished))!!.use { it.write(ByteArray(10_000)) }

        TestHooks.previewBase = "http://127.0.0.1:9"
        // Reads the video at playback speed, so it is still running when the app is killed.
        TestHooks.ffmpegArguments = { listOf("-re") + it }
        open()
        ui.clickAfterScrolling("Convert to audio")
        ui.waitFor("part of the song to be written", timeoutMs = 60_000) {
            workFolders().flatMap { it.listFiles().orEmpty().toList() }.firstOrNull { it.extension == "m4a" }
        }
        ui.waitFor("the running conversion in the saved history") {
            Unit.takeIf { DownloadHistory.decode(history.readText()).any { it.source == LinkSource.CONVERTED && it.url == url && it.finishedAt == null } }
        }
        Process.killProcess(Process.myPid())
        error("the process should be dead")
    }

    private fun verify() {
        val id = checkNotNull(notes.getString("id", null)) { "Run the kill step first" }
        TestHooks.previewBase = "http://127.0.0.1:9"
        try {
            assertTrue("the kill should have left a working folder", workFolders().isNotEmpty())
            open()
            ui.scrollTo("Interrupted")
            ui.waitFor("the leftovers to be removed") { Unit.takeIf { workFolders().isEmpty() } }
            ui.waitFor("the unfinished file to be removed") { runCatching { assertNothingLeftBehind() }.getOrNull() }
            assertTrue(store.findSaved(MediaKind.AUDIO, id).isEmpty())
            val video = store.findSaved(MediaKind.VIDEO, id).single()
            val content = context.contentResolver.openInputStream(video.uri)!!.use { it.readBytes() }
            assertArrayEquals("the video must not change", File(work, video.displayName).readBytes(), content)

            ui.clickAfterScrolling("Retry")
            val song = ui.waitFor("the song", timeoutMs = 60_000) {
                store.findSaved(MediaKind.AUDIO, id).singleOrNull()?.takeIf { it.title == "Killed clip" }
            }
            assertTrue("${song.durationMs}", song.durationMs!! in 29_000..31_000)
            ui.waitUntilGone("Cancel")
            assertFalse("the interrupted entry should be replaced", ui.exists("Interrupted"))
            ui.waitFor("the working folder to be removed") { runCatching { assertNothingLeftBehind() }.getOrNull() }
            repeat(2) { ui.clickAfterScrolling("Remove") }
            ui.waitFor("both entries to leave the history") { Unit.takeIf { id !in history.readText() } }
        } finally {
            TestHooks.previewBase = null
            for (kind in MediaKind.entries) store.findSaved(kind, id).forEach { context.contentResolver.delete(it.uri, null, null) }
            context.deleteSharedPreferences("killed-conversion-test")
            work.deleteRecursively()
        }
    }

    private fun open() {
        instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ui.findLabel("Paste a link or type words to search")
    }
}
