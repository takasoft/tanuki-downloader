package io.takasoft.tanukidownloader

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Really kills the app while it copies a song into a chosen folder, then checks that opening the app deletes the
 * unfinished file and nothing else. The steps are separate instrumentation calls, chosen with the `killedFolderSave`
 * argument: `kill` ends in a crash report because the process dies, and `verify` must pass after it. The release gate
 * runs both on devices with a folder picker. Without the argument the test is skipped.
 */
@SeparateRun
@RunWith(AndroidJUnit4::class)
class KilledFolderSaveTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val ui = UiDriver(instrumentation)
    private val access = FolderAccess(instrumentation, ui)
    private val work = File(context.filesDir, "killed-folder-save")
    private val notes = context.getSharedPreferences("killed-folder-save-test", Context.MODE_PRIVATE)

    @get:Rule val artifacts = FailureArtifacts(instrumentation)

    @Test
    fun anUnfinishedFileIsRemovedAfterTheAppWasKilled() {
        val step = InstrumentationRegistry.getArguments().getString("killedFolderSave")
        assumeTrue("Run with -e killedFolderSave <step>", step != null)
        when (step) {
            "kill" -> kill()
            "verify" -> verify()
            else -> error("Unknown step $step")
        }
    }

    private fun kill() {
        val name = "TanukiTest-${Fixtures.tag()}"
        check(notes.edit().putString("folder", name).commit())
        access.make("/sdcard/$name")
        open()
        var picked: Uri? = null
        access.pick("primary:$name") { _, tree -> picked = tree }
        val tree = ui.waitFor("the picked folder") { picked }
        val folder = checkNotNull(ChosenFolders(context).choose(tree, MediaKind.AUDIO))
        Fixtures.initFfmpeg(context)
        work.mkdirs()
        val store = SavedFiles(context)
        fun save(title: String) {
            val song = Fixtures.song(context, work, "$title [${Fixtures.videoId()}]", seconds = 5)
            check(store.save(song, MediaKind.AUDIO, emptyList(), folder, null).problem == null)
        }
        save("Complete")
        TestHooks.onFolderSaveHalfway = { Process.killProcess(Process.myPid()) }
        save("Cut off")
        error("the process should be dead")
    }

    private fun verify() {
        val name = checkNotNull(notes.getString("folder", null)) { "Run the kill step first" }
        val path = "/sdcard/$name"
        try {
            val before = access.names(path)
            assertEquals("the kill should have left an unfinished file", 1, before.count(ChosenFolders.UNFINISHED::matches))
            assertEquals(before.toString(), 2, before.size)
            // Only the app's normal start cleans up. Nothing here calls it.
            val screen = open()
            val left = ui.waitFor("the unfinished file to be removed") { access.names(path).takeIf { it.size == 1 } }
            assertTrue(left.toString(), left.single().startsWith("Complete ["))
            instrumentation.runOnMainSync { screen.finish() }
        } finally {
            access.revoke(access.tree("primary:$name"))
            access.delete(path)
            File(context.filesDir, OwnFiles.FILE_NAME).delete()
            context.deleteSharedPreferences("killed-folder-save-test")
            work.deleteRecursively()
        }
    }

    private fun open() = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
