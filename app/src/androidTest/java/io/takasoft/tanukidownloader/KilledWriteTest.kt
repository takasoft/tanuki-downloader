package io.takasoft.tanukidownloader

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Really kills the app while it writes a playlist tag into a saved song, then checks that opening the
 * app puts the song back. The steps are separate instrumentation calls, chosen with the `killedWrite`
 * argument: `kill` ends in a crash report because the process dies, and `verify` must pass after it.
 * The release gate runs both. Without the argument the test is skipped.
 */
@SeparateRun
@RunWith(AndroidJUnit4::class)
class KilledWriteTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @get:Rule val artifacts = FailureArtifacts(instrumentation)
    private val copy = File(context.filesDir, "killed-write-copy")
    private val notes = context.getSharedPreferences("killed-write-test", Context.MODE_PRIVATE)

    @Test
    fun aSongSurvivesTheAppBeingKilledMidWrite() {
        val step = InstrumentationRegistry.getArguments().getString("killedWrite")
        assumeTrue("Run with -e killedWrite <step>", step != null)
        when (step) {
            "kill" -> kill()
            "verify" -> verify()
            else -> error("Unknown step $step")
        }
    }

    private fun kill() {
        val work = File(context.cacheDir, "killed-write").apply { mkdirs() }
        Fixtures.initFfmpeg(context)
        val song = Fixtures.song(context, work, "killed", seconds = 5)
        val named = File(work, "Killed test [${Fixtures.videoId()}].m4a")
        check(song.renameTo(named))
        val saved = MediaStoreSaver(context).save(named, MediaKind.AUDIO)
        named.copyTo(copy, overwrite = true)
        check(notes.edit().putString("uri", saved.uri.toString()).commit())
        TestHooks.onRewriteStep = { if (it == RewriteStep.HALFWAY) Process.killProcess(Process.myPid()) }
        TagWriter(context).addPlaylist(saved, PlaylistMembership("Other", 2), work)
        error("the process should be dead")
    }

    private fun verify() {
        val uri = Uri.parse(checkNotNull(notes.getString("uri", null)) { "Run the kill step first" })
        fun content() = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        try {
            assertTrue("the kill should have cut the song off", content().size < copy.length())
            // Only the app's normal start repairs it. Nothing here calls the repair itself.
            val screen = instrumentation.startActivitySync(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            UiDriver(instrumentation).waitFor("the song to be repaired") { content().takeIf { it.contentEquals(copy.readBytes()) } }
            instrumentation.runOnMainSync { screen.finish() }
            assertArrayEquals(copy.readBytes(), content())
            UiDriver(instrumentation).waitFor("the backup to be removed") {
                File(context.noBackupFilesDir, SavedFileRewriter.FOLDER).listFiles().orEmpty().size.takeIf { it == 0 }
            }
            assertEquals(1, context.contentResolver.delete(uri, null, null))
        } finally {
            copy.delete()
            context.deleteSharedPreferences("killed-write-test")
            File(context.cacheDir, "killed-write").deleteRecursively()
        }
    }
}
