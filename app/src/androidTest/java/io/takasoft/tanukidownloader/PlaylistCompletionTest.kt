package io.takasoft.tanukidownloader

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * A playlist row must reach "Saved 3 of 3." soon after its last file is saved. The app's own state and
 * the text on screen are checked separately, each with its own limit, so a failure says whether the
 * download got stuck or only the screen did. `-e playlistRuns 20` repeats it to look for rare stalls.
 */
@RunWith(AndroidJUnit4::class)
class PlaylistCompletionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val ui = UiDriver(instrumentation)
    private val store = MediaStoreSaver(context)
    private val work = File(context.cacheDir, "playlist-completion-test")

    @get:Rule val artifacts = FailureArtifacts(instrumentation)

    @Test
    fun aPlaylistFinishesSoonAfterItsLastFileIsSaved() {
        val runs = InstrumentationRegistry.getArguments().getString("playlistRuns")?.toInt() ?: 1
        val remembered = RememberedState(context)
        val server = FixtureServer()
        val created = mutableListOf<String>()
        var activity: MainActivity? = null
        try {
            work.mkdirs()
            remembered.clear()
            Fixtures.initFfmpeg(context)
            server.redirectVideos()
            TestHooks.previewBase = server.url("")
            val songs = List(3) { Fixtures.song(context, work, "tone-$it", seconds = 3, frequency = 330 + it * 110) }
            var ids = emptyList<String>()
            TestHooks.playlistJson = { _, _ ->
                JSONObject().put("_type", "playlist").put("id", "PLcompletion").put("title", "Completion")
                    .put("entries", JSONArray(ids.mapIndexed { index, id ->
                        JSONObject().put("_type", "url").put("id", id).put("title", "Tone ${index + 1}")
                            .put("url", "https://www.youtube.com/watch?v=$id")
                    })).toString()
            }
            val screen = instrumentation.startActivitySync(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = screen
            val vm = ViewModelProvider(screen)[DownloadViewModel::class.java]
            ui.findLabel("Paste a link or type words to search")
            ui.select("Audio (M4A)")
            repeat(runs) { run ->
                ids = List(3) { Fixtures.videoId() }
                created += ids
                ids.forEachIndexed { index, id ->
                    server.watchPage(id, "Tone ${index + 1}", songs[index])
                    server.previewPages(id, "Tone ${index + 1}", "Channel")
                }
                ui.pasteLink("https://music.youtube.com/playlist?list=PLcompletion&run=$run")
                ui.findLabel("Choose playlist items", timeoutMs = 30_000)
                ui.click("Download 3")
                for (id in ids) {
                    ui.waitFor("$id to be saved", timeoutMs = 180_000) { store.findSaved(MediaKind.AUDIO, id).singleOrNull() }
                }
                val saved = SystemClock.elapsedRealtime()
                fun item() = vm.state.value.downloads.last()
                try {
                    ui.waitFor("the app to finish the playlist", FINISH_LIMIT_MS) { item().takeIf { it.phase == Phase.Done } }
                } catch (e: AssertionError) {
                    Thread.getAllStackTraces().forEach { (thread, stack) ->
                        Log.e(TAG, "run ${run + 1} stuck at ${item().status}: $thread\n  ${stack.joinToString("\n  ")}")
                    }
                    throw e
                }
                val finished = SystemClock.elapsedRealtime()
                assertEquals("Saved 3 of 3.", item().status)
                ui.enterText("Paste a link or type words to search", "")
                ui.scrollTo("Download queue")
                ui.findLabel("Saved 3 of 3.", timeoutMs = SCREEN_LIMIT_MS)
                Log.i(TAG, "run ${run + 1}: finished ${finished - saved} ms after the last file, " +
                    "on screen ${SystemClock.elapsedRealtime() - finished} ms later")
                instrumentation.runOnMainSync { vm.clearFinished() }
                ui.waitUntilGone("Saved 3 of 3.")
            }
        } finally {
            activity?.let { screen -> instrumentation.runOnMainSync { screen.finish() } }
            SystemClock.sleep(1_000)
            TestHooks.previewBase = null
            TestHooks.playlistJson = null
            TestHooks.videoSource = null
            server.close()
            remembered.restore()
            for (id in created) {
                for (file in store.findSaved(MediaKind.AUDIO, id)) runCatching { context.contentResolver.delete(file.uri, null, null) }
            }
            work.deleteRecursively()
        }
    }

    private companion object {
        const val TAG = "PlaylistCompletion"
        /** The work left after the last file is a MediaStore read and deleting a small folder. */
        const val FINISH_LIMIT_MS = 30_000L
        const val SCREEN_LIMIT_MS = 10_000L
    }
}
