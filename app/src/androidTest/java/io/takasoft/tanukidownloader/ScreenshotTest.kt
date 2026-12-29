package io.takasoft.tanukidownloader

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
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
        val shared = Fixtures.videoId()
        val searched = Fixtures.videoId()
        // Listed on the playlist page only: two songs that are already saved, a private video, and two more.
        val listed = List(5) { Fixtures.videoId() }
        val added = Fixtures.videoId()
        val later = Fixtures.videoId()
        val created = (ids + shared + listed + added).map { MediaKind.AUDIO to it } + (MediaKind.VIDEO to searched)
        try {
            work.mkdirs()
            out.mkdirs()
            remembered.clear()
            grantNotifications()
            Fixtures.initFfmpeg(context)
            server.redirectVideos()
            TestHooks.previewBase = server.url("")
            val titles = listOf("Sample Artist - Morning Tone", "Sample Artist - Evening Tone", "Test Band - Night Tone")
            ids.forEachIndexed { index, id ->
                server.watchPage(id, titles[index],
                    Fixtures.song(context, work, "tone-$index", seconds = 180 + index * 25, frequency = 330 + index * 110))
                server.previewPages(id, titles[index], "Sample Channel", picture(index))
            }
            server.watchPage(shared, "Test Band - Harbor Tone", Fixtures.song(context, work, "shared", seconds = 225))
            server.previewPages(shared, "Harbor Tone", "Test Band", picture(3))
            // A video of one still picture, so its frame looks like the other thumbnails.
            val still = File(work, "still.png").apply {
                outputStream().use { picture(4, 1280, 720).compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            val clip = File(work, "clip.mp4")
            Fixtures.ffmpeg(context, work, "-loop", "1", "-framerate", "6", "-i", still.absolutePath, "-f", "lavfi", "-i",
                "sine=frequency=440:sample_rate=44100", "-t", "154", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k", clip.absolutePath)
            server.watchPage(searched, "Sample Clip in the Evening", clip, height = 720)
            val more = listOf("Test Band - Saved Tone", "夜のサンプル曲", "[Private video]", "Sample Artist - Long Tone (Live Test)", "Test Band - Last Tone")
            listed.forEachIndexed { index, id -> server.previewPages(id, more[index], "Sample Channel", picture((index + 3) % 5)) }
            for (index in 0..1) {
                store.save(Fixtures.song(context, work, "${more[index]} [${listed[index]}]", seconds = 3), MediaKind.AUDIO)
            }
            TestHooks.playlistJson = { _, _ ->
                JSONObject().put("_type", "playlist").put("id", "PLsample").put("title", "Sample Playlist").put("channel", "Sample Channel")
                    .put("entries", JSONArray((ids + listed).mapIndexed { index, id ->
                        val title = (titles + more)[index]
                        JSONObject().put("_type", "url").put("id", id).put("title", title)
                            .put("url", "https://www.youtube.com/watch?v=$id").apply {
                                if (title != "[Private video]") {
                                    put("duration", 180 + index * 25)
                                    put("channel", if (title.startsWith("Test")) "Test Band - Topic" else "Sample Artist")
                                }
                            }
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
            ui.findLabel("Search songs", timeoutMs = 30_000)
            SystemClock.sleep(1_500)
            capture("3-playlist")
            ui.enterText("Search songs", "test band")
            ui.findLabel("5 selected, 3 not shown")
            capture("3-playlist-search")
            ui.click("Clear search")
            ui.click("Edit tags for ${titles[0]}")
            ui.findLabel("Edit tags")
            ui.enterText("Album (optional)", "Sample Album")
            capture("4-edit-tags")
            ui.click("Save")
            ui.waitUntilGone("Edit tags")
            ui.scrollTo("Test Band - Last Tone")
            ui.click("Test Band - Last Tone")
            ui.click("Sample Artist - Long Tone (Live Test)")
            ui.click("Download 3")
            for (id in ids) {
                ui.waitFor("$id to be saved", timeoutMs = 180_000) {
                    store.findSaved(MediaKind.AUDIO, id).singleOrNull()
                        ?.takeIf { saved -> listOfNotNull(saved.displayName, saved.title).none { it.startsWith(".pending") } }
                }
            }
            fun open(intent: Intent) = context.startActivity(
                intent.setClass(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ui.enterText("Paste a link or type words to search", "")
            open(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://youtu.be/$shared"))
            ui.waitFor("the shared song", timeoutMs = 180_000) { store.findSaved(MediaKind.AUDIO, shared).singleOrNull() }
            ui.select("Video (MP4)")
            open(Intent(YouTubeSearch.ACTION_USE_LINK, Uri.parse("https://www.youtube.com/watch?v=$searched")))
            ui.waitFor("the video", timeoutMs = 180_000) { store.findSaved(MediaKind.VIDEO, searched).singleOrNull() }
            ui.scrollTo("Sample Playlist")
            // Down to the end, so all three entries fit.
            ui.nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            capture("5-queue")

            ui.click(context.getString(R.string.app_menu))
            ui.findLabel("Link previews")
            capture("6-menu")
            ui.click("Link previews")
            SystemClock.sleep(500)
            capture("7-link-previews")
            ui.click("Done")
            ui.waitUntilGone("Done")

            // Added on the emulator's Wi-Fi, so they wait. Mobile data isn't needed for these.
            ui.waitFor("the top of the list") {
                val list = ui.nodes().firstOrNull { it.isScrollable }
                Unit.takeIf { list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) != true }
            }
            ui.select("Audio (M4A)")
            server.watchPage(added, "Sample Artist - Harbor Lights", Fixtures.song(context, work, "added", seconds = 3), duration = "PT3M15S")
            server.previewPages(added, "Sample Artist - Harbor Lights", "Sample Channel", picture(0))
            ui.pasteLink("https://music.youtube.com/watch?v=$added")
            ui.findText(Regex("^3:15"), timeoutMs = 150_000)
            ui.clickAfterScrolling("Add to queue")
            ui.findLabel("Start")
            open(Intent(MainActivity.SHOW_QUEUE))
            capture("8-waiting")
            ui.click(context.getString(R.string.app_menu))
            ui.click(context.getString(R.string.start_on_wifi_on))
            SystemClock.sleep(500)
            capture("9-start-on-wifi")
            ui.click("Done")
            ui.waitUntilGone("Done")

            // A shared link that only waits, as "New links" can be set.
            ui.click(context.getString(R.string.app_menu))
            ui.click(context.getString(R.string.new_links_download))
            ui.select("Add to queue")
            capture("10-new-links")
            ui.click("Done")
            ui.waitUntilGone("Done")
            server.previewPages(later, "Test Band - Later Tone", "Test Band", picture(2))
            open(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://youtu.be/$later"))
            ui.findText(Regex(later))
            capture("11-shared-waiting")

            // A playlist whose songs are all saved already.
            TestHooks.playlistJson = { _, _ ->
                JSONObject().put("_type", "playlist").put("id", "PLevening").put("title", "Evening Playlist").put("channel", "Sample Channel")
                    .put("entries", JSONArray(ids.reversed().mapIndexed { index, id ->
                        JSONObject().put("_type", "url").put("id", id).put("title", titles[2 - index]).put("duration", 230 - index * 25)
                            .put("channel", if (index == 0) "Test Band - Topic" else "Sample Artist")
                    })).toString()
            }
            ui.waitFor("the top of the list") {
                val list = ui.nodes().firstOrNull { it.isScrollable }
                Unit.takeIf { list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) != true }
            }
            ui.pasteLink("https://music.youtube.com/playlist?list=PLevening")
            ui.findLabel("Add playlist name", timeoutMs = 30_000)
            capture("12-playlist-name")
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

    /** A made-up landscape with its own colors for each [index]. */
    private fun picture(index: Int, width: Int = 480, height: Int = 360): Bitmap {
        val (sky, glow, hill) = listOf(
            Triple(0xFF7FB7D9, 0xFFFFE9B8, 0xFF3F6B57), Triple(0xFF2F3E73, 0xFFF2A65A, 0xFF1C2541), Triple(0xFF1B1B3A, 0xFFB8C4FF, 0xFF10101F),
            Triple(0xFF4FA3A5, 0xFFFFF3D6, 0xFF24556B), Triple(0xFF8C4A6B, 0xFFFFC78A, 0xFF3A2140),
        )[index].let { (a, b, c) -> Triple(a.toInt(), b.toInt(), c.toInt()) }
        val w = width.toFloat()
        val h = height.toFloat()
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            val canvas = Canvas(this)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.shader = LinearGradient(0f, 0f, 0f, h, sky, glow, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = null
            paint.color = glow
            canvas.drawCircle(w * 0.68f, h * 0.42f, h * 0.12f, paint)
            paint.color = hill
            canvas.drawOval(-w * 0.3f, h * 0.62f, w * 0.75f, h * 1.5f, paint)
            canvas.drawOval(w * 0.35f, h * 0.7f, w * 1.4f, h * 1.6f, paint)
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
