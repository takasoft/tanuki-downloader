package io.takasoft.tanukidownloader

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Takes the README screenshots with generated media from the [FixtureServer], so they never show
 * real songs, artists, or thumbnails. Skipped unless run with `-e screenshots true`. The images go to
 * `Android/data/<app>/files/screenshots`, and the app's settings and history are put back afterwards.
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @get:Rule val artifacts = FailureArtifacts(instrumentation)
    private val ui = UiDriver(instrumentation)
    private val store = MediaStoreSaver(context)
    private val work = File(context.cacheDir, "screenshot-test")
    private val out = File(context.getExternalFilesDir(null), "screenshots")

    @Test
    fun takeReadmeScreenshots() {
        assumeTrue("screenshots need -e screenshots true",
            InstrumentationRegistry.getArguments().getString("screenshots") == "true")
        val remembered = RememberedState(context)
        val server = FixtureServer()
        val ids = List(3) { Fixtures.videoId() }
        val created = ids.map { MediaKind.AUDIO to it }
        try {
            work.mkdirs()
            out.mkdirs()
            remembered.clear()
            Fixtures.initFfmpeg(context)
            server.redirectVideos()
            TestHooks.previewBase = server.url("")
            val titles = listOf("Sample Artist - Morning Tone", "Sample Artist - Evening Tone", "Test Band - Night Tone")
            ids.forEachIndexed { index, id ->
                server.watchPage(id, titles[index],
                    Fixtures.song(context, work, "tone-$index", seconds = 3, frequency = 330 + index * 110))
                server.previewPages(id, titles[index], "Sample Channel")
            }
            TestHooks.playlistJson = { _, _ ->
                JSONObject().put("_type", "playlist").put("id", "PLsample").put("title", "Sample Playlist")
                    .put("entries", JSONArray(ids.mapIndexed { index, id ->
                        JSONObject().put("_type", "url").put("id", id).put("title", titles[index])
                            .put("url", "https://www.youtube.com/watch?v=$id")
                    })).toString()
            }

            instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ui.findLabel("Paste a link or type words to search")
            ui.select("Audio (M4A)")
            capture("1-main")

            ui.pasteLink("https://music.youtube.com/watch?v=${ids[0]}")
            ui.findLabel(titles[0], timeoutMs = 150_000)
            ui.findLabel("Video thumbnail")
            capture("2-preview")
            ui.clickAfterScrolling("Cancel")
            ui.waitUntilGone(titles[0])

            ui.enterText("Paste a link or type words to search", "")
            ui.pasteLink("https://music.youtube.com/playlist?list=PLsample")
            ui.findLabel("Choose playlist items", timeoutMs = 30_000)
            capture("3-playlist")
            ui.click("Edit tags for ${titles[0]}")
            ui.findLabel("Edit tags")
            ui.enterText("Album (optional)", "Sample Album")
            capture("4-edit-tags")
            ui.click("Save")
            ui.waitUntilGone("Edit tags")
            ui.click("Download 3")
            for (id in ids) {
                ui.waitFor("$id to be saved", timeoutMs = 180_000) {
                    store.findSaved(MediaKind.AUDIO, id).singleOrNull()
                        ?.takeIf { saved -> listOfNotNull(saved.displayName, saved.title).none { it.startsWith(".pending") } }
                }
            }
            ui.enterText("Paste a link or type words to search", "")
            ui.scrollTo("Download queue")
            ui.findLabel("Saved 3 of 3.")
            capture("5-queue")

            ui.click(context.getString(R.string.app_menu))
            ui.findLabel("Link previews")
            capture("6-menu")
            ui.click("Link previews")
            SystemClock.sleep(500)
            capture("7-link-previews")
        } finally {
            instrumentation.runOnMainSync {
                ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED).forEach { it.finish() }
            }
            SystemClock.sleep(1_000)
            TestHooks.previewBase = null
            TestHooks.playlistJson = null
            TestHooks.videoSource = null
            server.close()
            remembered.restore()
            for ((kind, id) in created) {
                for (file in store.findSaved(kind, id)) runCatching { context.contentResolver.delete(file.uri, null, null) }
            }
            work.deleteRecursively()
        }
    }

    /** Closes the keyboard, waits for animations to settle, then saves the screen as a PNG. */
    private fun capture(name: String) {
        // Hiding the keyboard through the window, not with Back, keeps open dialogs and menus up.
        instrumentation.runOnMainSync {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).forEach { activity ->
                WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                    .hide(WindowInsetsCompat.Type.ime())
            }
        }
        SystemClock.sleep(1_500)
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
