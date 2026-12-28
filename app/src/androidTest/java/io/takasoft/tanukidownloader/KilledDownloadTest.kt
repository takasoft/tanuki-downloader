package io.takasoft.tanukidownloader

import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch

/**
 * Kills the app in the middle of a download, then opens it again. The download shows as Interrupted
 * and stays that way until Retry, which saves exactly one file. The steps are separate
 * instrumentation calls, chosen with the `killedDownload` argument: `kill` ends in a crash report
 * because the process dies, and `verify` must pass after it. The release gate runs both.
 */
@SeparateRun
@RunWith(AndroidJUnit4::class)
class KilledDownloadTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val ui = UiDriver(instrumentation)
    private val store = MediaStoreSaver(context)
    private val work = File(context.filesDir, "killed-download")
    private val settings = context.getSharedPreferences("download_settings", Context.MODE_PRIVATE)
    private val notes = context.getSharedPreferences("killed-download-test", Context.MODE_PRIVATE)
    private val history = File(context.filesDir, DownloadHistory.FILE_NAME)

    @get:Rule val artifacts = FailureArtifacts(instrumentation)

    @Test
    fun aKilledDownloadIsInterruptedAndRetrySavesOneFile() {
        val step = InstrumentationRegistry.getArguments().getString("killedDownload")
        assumeTrue("Run with -e killedDownload <step>", step != null)
        when (step) {
            "kill" -> kill()
            "verify" -> verify()
            else -> error("Unknown step $step")
        }
    }

    private fun kill() {
        val id = Fixtures.videoId()
        val tag = Fixtures.tag()
        work.mkdirs()
        Fixtures.initFfmpeg(context)
        val song = Fixtures.song(context, work, "killed", seconds = 4)
        // This step ends without any cleanup, so the next one finds what it needs in these notes.
        check(notes.edit().putString("id", id).putString("tag", tag)
            .putString("kind", settings.getString(KIND, null)).commit())
        val server = FixtureServer()
        server.redirectVideos()
        server.watchPage(id, "Killed Artist - Killed $tag", song)
        server.serve("/media/$id.m4a", FixtureServer.Response.held(song, "audio/mp4", CountDownLatch(1)))
        open()
        ui.select("Audio (M4A)")
        context.startActivity(Intent(Intent.ACTION_SEND).setClass(context, MainActivity::class.java).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "https://youtu.be/$id").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ui.waitFor("part of the song to arrive", timeoutMs = 90_000) {
            workFolders().flatMap { it.listFiles().orEmpty().toList() }.firstOrNull { id in it.name && it.length() > 0 }
        }
        ui.waitFor("the running download in the saved history") {
            Unit.takeIf { history.isFile && id in history.readText() }
        }
        Process.killProcess(Process.myPid())
        error("the process should be dead")
    }

    private fun verify() {
        val id = checkNotNull(notes.getString("id", null)) { "Run the kill step first" }
        val tag = notes.getString("tag", null)
        val link = "https://www.youtube.com/watch?v=$id"
        val server = FixtureServer()
        try {
            assertTrue("the kill should have left a partial download", workFolders().isNotEmpty())
            server.redirectVideos()
            server.watchPage(id, "Killed Artist - Killed $tag", File(work, "killed.m4a"))
            open()
            ui.scrollTo(link)
            ui.scrollTo("Interrupted")
            ui.waitFor("the partial download to be removed") { Unit.takeIf { workFolders().isEmpty() } }
            SystemClock.sleep(3_000)
            assertEquals("nothing may start by itself", emptyList<FixtureServer.Request>(), server.requests())
            assertTrue(store.findSaved(MediaKind.AUDIO, id).isEmpty())

            ui.clickAfterScrolling("Retry")
            val saved = ui.waitFor("the retried song", timeoutMs = 180_000) {
                store.findSaved(MediaKind.AUDIO, id).singleOrNull()?.takeIf { it.title == "Killed $tag" }
            }
            ui.scrollTo(saved.displayName)
            ui.waitUntilGone("Cancel")
            assertEquals(listOf(saved.uri), store.findSaved(MediaKind.AUDIO, id).map { it.uri })
            assertFalse("the interrupted row should be replaced", ui.exists("Interrupted") || ui.exists(link))
            assertNothingLeftBehind()
            ui.clickAfterScrolling("Remove")
            ui.waitUntilGone(saved.displayName)
        } finally {
            TestHooks.videoSource = null
            server.close()
            store.findSaved(MediaKind.AUDIO, id).forEach { context.contentResolver.delete(it.uri, null, null) }
            settings.edit().putString(KIND, notes.getString("kind", null)).commit()
            context.deleteSharedPreferences("killed-download-test")
            work.deleteRecursively()
        }
    }

    private fun open() {
        instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ui.findLabel("Paste a link or type words to search")
    }

    private companion object {
        const val KIND = "preferred_media_kind"
    }
}
