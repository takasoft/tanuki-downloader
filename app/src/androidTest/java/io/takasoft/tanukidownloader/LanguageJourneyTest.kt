package io.takasoft.tanukidownloader

import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

/**
 * The app in Japanese and Spanish. The other journeys run in English, whatever the device's language is.
 *
 * With `-e screenshots true` the walk through the screens also covers English, large text, and a phone on its side, and
 * saves pictures of everything in the app's external files folder under `languages`. `-e only ja-200%,es-200%-sideways`
 * limits that to some of the walks.
 */
@RunWith(AndroidJUnit4::class)
class LanguageJourneyTest : Journey() {
    private val history = File(context.filesDir, DownloadHistory.FILE_NAME)
    private val pictures = InstrumentationRegistry.getArguments().getString("screenshots") == "true"
    private val english = AppWords.english(context)

    @Before
    fun needsItsOwnLanguage() = assumeTrue("an app has its own language from Android 13 on", Build.VERSION.SDK_INT >= 33)

    @After
    fun backToEnglish() {
        AppLanguage.set(context, "en-US")
        if (!pictures) return
        largeText("1.0")
    }

    @Test fun everyScreenIsInJapanese() = walk("ja")

    @Test fun everyScreenIsInSpanish() = walk("es")

    @Test
    fun everyScreenForPictures() {
        assumeTrue("pictures need -e screenshots true", pictures)
        val failures = mutableListOf<AssertionError>()
        val only = InstrumentationRegistry.getArguments().getString("only")?.split(",")
        for (language in listOf("es", "ja", "en")) {
            for ((scale, sideways) in listOf("2.0" to false, "1.0" to true, "2.0" to true) + if (language == "en") listOf("1.0" to false) else emptyList()) {
                largeText(scale)
                val name = "-${scale.first()}00%" + if (sideways) "-sideways" else ""
                if (only != null && "$language$name" !in only) continue
                // The other pictures are still wanted when one walk doesn't get through.
                runCatching { walk(language, name, sideways) }.onFailure { failures += AssertionError("$language$name", it) }
                // While the app is open. Android's home screen doesn't turn, and puts back what was set before it showed.
                instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
                finishActivities()
            }
        }
        failures.firstOrNull()?.let { throw it.apply { failures.drop(1).forEach(::addSuppressed) } }
    }

    /**
     * Android rebuilds the screen for a new language. A download that waits, one that failed, the text in the link box, and
     * an open playlist with its choices all stay, and what the queue says about them changes along.
     */
    @Test
    fun aNewLanguageKeepsEverythingThatIsThere() {
        val tag = Fixtures.tag()
        val waiting = Fixtures.videoId()
        created += MediaKind.AUDIO to waiting
        server.watchPage(waiting, "Waiting song $tag", Fixtures.song(context, work, "waiting", seconds = 3))
        val failed = DownloadItem("failed", "https://www.youtube.com/watch?v=${Fixtures.videoId()}", MediaKind.AUDIO, 1, phase = Phase.Failed,
            problem = Problem.DROPPED, errorDetail = "ERROR: Got error", pageTitle = "Failed song $tag", createdAt = 1, finishedAt = 2)
        DownloadHistoryStore(history).write(listOf(failed.toRecord()))
        context.getSharedPreferences("download_settings", 0).edit().putBoolean("preview_pasted_links", false)
            .putBoolean("start_on_wifi", false).putBoolean("queue_links", true).putString("preferred_media_kind", "AUDIO").commit()
        launch()
        ui.pasteLink("https://www.youtube.com/watch?v=$waiting")
        ui.findLabel("Waiting. Tap Start to download.")
        ui.waitFor("the waiting song to be saved in the queue") { Unit.takeIf { "Waiting" in history.readText() } }
        val saved = history.readText()
        ui.enterText("Paste a link or type words to search", "some words")

        for (language in listOf("ja", "es", "en")) {
            val words = switchTo(language)
            ui.findLabel(words.text(R.string.link_box))
            assertTrue(ui.nodes().any { it.isEditable && it.text?.toString() == "some words" })
            ui.scrollTo(words.text(R.string.waiting_for_start))
            ui.scrollTo(words.text(R.string.error_dropped))
            assertEquals("nothing in the saved queue depends on the language", saved, history.readText())
            toTop()
        }

        // A playlist's page, with a search and a choice.
        TestHooks.playlistJson = { _, _ -> listing("Trip $tag", List(3) { JSONObject().put("id", Fixtures.videoId()).put("title", "Song ${it + 1} $tag") } + JSONObject().put("id", Fixtures.videoId())) }
        ui.pasteLink("https://www.youtube.com/playlist?list=PL$tag")
        ui.findLabel("Item 4", timeoutMs = 30_000)
        ui.click("Song 2 $tag")
        ui.findLabel("3 selected")
        for (language in listOf("es", "ja")) {
            val words = switchTo(language)
            ui.findLabel("Trip $tag")
            ui.findLabel(words.text(R.string.playlist_selected, 3))
            ui.findLabel(words.text(R.string.unnamed_song, 4))
        }
        val japanese = AppWords.inLanguage(context, Locale.JAPANESE)
        ui.click(japanese.text(R.string.back))
        ui.click(japanese.text(R.string.leave))

        // It still downloads, and the file and its folder are the same as in English.
        ui.enterText(japanese.text(R.string.link_box), "")
        ui.clickAfterScrolling(japanese.text(R.string.start))
        val file = awaitSaved(MediaKind.AUDIO, waiting)
        assertEquals("Music/TanukiDownloader", file.location)
        assertEquals("Waiting song $tag [$waiting].m4a", file.displayName)
    }

    /** A list that released versions saved, with their English sentences, reads right in every language. */
    @Test
    fun aListFromAReleasedVersionFollowsTheLanguage() {
        val old = checkNotNull(javaClass.getResource("/history-2026.12.30-1914-to-2026.12.31-1333.json")).readText()
        // The ones that wait would start on Wi-Fi.
        context.getSharedPreferences("download_settings", 0).edit().putBoolean("start_on_wifi", false).commit()
        for (language in listOf("en", "ja", "es")) {
            AppLanguage.set(context, language)
            finishActivities()
            history.writeText(old)
            launchIn(language)
            val words = AppWords.inLanguage(context, Locale.forLanguageTag(language))
            // From the newest entry down.
            ui.scrollTo(words.text(R.string.error_song_not_saved))
            ui.scrollTo(words.text(R.string.error_video_gone))
            ui.scrollTo(words.text(R.string.error_dropped))
            ui.scrollTo(words.text(R.string.error_drm))
            ui.scrollTo(words.text(R.string.status_interrupted_saved, 2, 5))
            ui.scrollTo(words.text(R.string.status_replaced))
            ui.scrollTo(words.text(R.string.status_existing_song))
            assertNoEnglish(words)
        }
    }

    /** The row in the settings opens Android's page for the app's language. The small emulator image has none, and then the app says so. */
    @Test
    fun theSettingsLeadToAndroidsLanguagePage() {
        launch()
        openSettings()
        ui.clickAfterScrolling("Choose language")
        ui.waitFor("Android's page or a message") {
            Unit.takeIf { ui.root()?.packageName?.toString()?.let { it != context.packageName } == true ||
                "Android has no language page for this app" in shell("dumpsys notification") }
        }
        if (ui.root()?.packageName?.toString() != context.packageName) ui.pressBack()
        ui.findLabel("Settings")
    }

    // ---- the walk

    private fun walk(language: String, name: String = "", sideways: Boolean = false) {
        AppLanguage.set(context, language)
        val words = AppWords.inLanguage(context, Locale.forLanguageTag(language))
        val tag = "Sample"
        fun text(id: Int, vararg values: Any) = words.text(id, *values)
        var number = 0
        fun look(what: String) {
            assertNoEnglish(words)
            if (pictures) picture("$language$name-${(++number).toString().padStart(2, '0')}-$what")
        }

        finishActivities()
        context.getSharedPreferences("updates", 0).edit().clear().commit()
        history.writeText(entries())
        // The ones that wait keep waiting.
        context.getSharedPreferences("download_settings", 0).edit().putBoolean("start_on_wifi", false).commit()
        val releases = FakeReleases(context, server)
        releases.install()
        val newest = releases.version(1)
        releases.publish(FakeReleases.Entry(newest, "- One change"))
        launchIn(language)
        seek(text(R.string.update_available, newest))
        if (pictures) {
            // Only a screen that is open turns.
            instrumentation.uiAutomation.setRotation(if (sideways) UiAutomation.ROTATION_FREEZE_90 else UiAutomation.ROTATION_FREEZE_0)
            ui.waitFor("the screen to turn") {
                val window = Rect().also { ui.root()?.getBoundsInScreen(it) }
                Unit.takeIf { !window.isEmpty && window.width() > window.height() == sideways }
            }
        }
        look("update-banner")
        press(text(R.string.update_available, newest))
        seek(text(R.string.app_update))
        look("update")
        press(text(R.string.back))
        press(text(R.string.skip_version))
        ui.waitUntilGone(text(R.string.update_available, newest))
        toTop()
        look("main")

        // Several links at once, of which none can be used.
        ui.pasteLink("https://me:word@videos.example/1 https://www.youtube.com/playlist?list=PL1")
        seek(Regex("^" + Regex.escape(text(R.string.batch_none))))
        seek(text(R.string.copy_error_details))
        look("skipped-links")

        // A preview of a song that is saved already.
        val id = Fixtures.videoId()
        created += MediaKind.AUDIO to id
        store.save(Fixtures.song(context, work, "$tag Song [$id]", seconds = 3), MediaKind.AUDIO)
        server.watchPage(id, "$tag Artist - $tag Song", Fixtures.song(context, work, "preview", seconds = 3), duration = "PT4M7S")
        server.previewPages(id, "$tag Artist - $tag Song", "$tag Channel")
        toTop()
        ui.pasteLink("https://www.youtube.com/watch?v=$id")
        seek(Regex("^4:07"), timeoutMs = 150_000)
        toTop()
        look("preview")
        seek(text(R.string.cancel))
        look("preview-choices")
        press(text(R.string.cancel))
        toTop()

        // Another site: a page without a video, and a clip from its preview to the saved file.
        server.clipPage("/words", "$tag Words")
        ui.pasteLink("https://videos.example/words")
        seek(text(R.string.error_no_video_on_page), timeoutMs = 150_000)
        toTop()
        look("no-video")
        press(text(R.string.cancel))
        toTop()
        val scene = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888).also { picture ->
            val canvas = Canvas(picture)
            canvas.drawColor(Color.rgb(250, 205, 130))
            canvas.drawCircle(900f, 230f, 110f, Paint().apply { color = Color.rgb(235, 105, 60) })
            canvas.drawOval(-200f, 430f, 800f, 1000f, Paint().apply { color = Color.rgb(70, 120, 110) })
            canvas.drawOval(500f, 490f, 1600f, 1000f, Paint().apply { color = Color.rgb(45, 90, 95) })
        }
        val still = File(work, "scene.png").apply { writeBytes(scene.encoded()) }
        val clip = File(work, "scene.mp4")
        Fixtures.ffmpeg(context, work, "-loop", "1", "-framerate", "6", "-i", still.absolutePath, "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100",
            "-t", "95", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "96k", clip.absolutePath)
        server.serve("/scene.png", FixtureServer.Response.bytes(still.readBytes(), "image/png"))
        server.serve("/scene.mp4", FixtureServer.Response.file(clip, "video/mp4"))
        server.clipPage("/clips/evening", "$tag Evening in the Hills", "/scene.mp4", picture = server.url("/scene.png"))
        val clipLink = "https://videos.example/clips/evening"
        created += MediaKind.VIDEO to LinkParser.itemId(clipLink)!!
        ui.pasteLink(clipLink)
        seek("$tag Evening in the Hills", timeoutMs = 150_000)
        ui.waitUntilGone(text(R.string.loading_details))
        toTop()
        look("other-site")
        press(text(R.string.download_video))
        awaitSaved(MediaKind.VIDEO, LinkParser.itemId(clipLink)!!)
        seek("$tag Evening in the Hills")
        seek(text(R.string.convert_to_audio))
        look("other-site-saved")
        toTop()

        val listed = List(6) { Fixtures.videoId() }
        TestHooks.playlistJson = { _, _ ->
            listing("$tag Playlist", (listed.take(4) + id).mapIndexed { index, song ->
                JSONObject().put("id", song).put("title", "$tag Song ${index + 1}").put("channel", "$tag Channel").put("duration", 1_800 + index)
            } + JSONObject().put("id", listed[4]).put("title", "[Private video]"))
        }
        ui.pasteLink("https://www.youtube.com/playlist?list=PLsample")
        seek(text(R.string.playlist_search), timeoutMs = 30_000)
        look("playlist")
        press("$tag Song 1")
        seek(text(R.string.edit_tags_for, "$tag Song 2"))
        press(text(R.string.edit_tags_for, "$tag Song 2"))
        seek(text(R.string.edit_tags))
        look("edit-tags")
        press(text(R.string.cancel))
        ui.waitUntilGone(text(R.string.edit_tags))
        press(text(R.string.back))
        seek(text(R.string.leave_playlist))
        look("leave-playlist")
        press(text(R.string.leave))

        // Every kind of entry in the queue.
        seek(text(R.string.download_queue))
        var steps = 0
        do {
            look("queue")
            val more = ui.nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
            SystemClock.sleep(400)
        } while (more && ++steps < 40)
        assertFalse("the queue is longer than expected", steps == 40)

        press(text(R.string.settings))
        seek(text(R.string.link_previews))
        steps = 0
        do {
            look("settings")
            val more = ui.nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
            SystemClock.sleep(400)
        } while (more && ++steps < 20)
        seek(text(R.string.update_yt_dlp))
        seek(text(R.string.subfolder, "Music"))
        ui.enterText(text(R.string.subfolder, "Music"), "Sample")
        press(text(R.string.back))
        seek(text(R.string.leave_folders))
        look("leave-settings")
        press(text(R.string.dont_save))
        seek(text(R.string.settings))
        assertNull(context.getSharedPreferences("download_settings", 0).getString("audio_folder", null))
    }

    /** One entry for each thing that the queue can say, made of what the released versions wrote and of newer states. */
    private fun entries(): String {
        val old = checkNotNull(javaClass.getResource("/history-2026.12.30-1914-to-2026.12.31-1333.json")).readText()
        val shown = setOf("saved-video", "existing", "playlist-mixed", "OLD_COPY", "cancelled-playlist", "interrupted", "waiting", "waiting-playlist", "UNKNOWN_DOWNLOAD", "NO_SOUND")
        val items = DownloadHistory.decode(old).filter { it.id in shown }.map { if (it.id == "waiting-playlist") it.copy(namedCount = 2, unnamedCount = 1) else it }
        return DownloadHistory.encode(items)
    }

    /**
     * Fails if the screen shows one of the app's texts in English. A text that is the same in both languages doesn't count,
     * and neither do the release notes and yt-dlp's own words.
     */
    private fun assertNoEnglish(words: Words) {
        if (words.locale.language == "en") return
        val ids = R.string::class.java.fields.map { it.getInt(null) }.filter { it != R.string.two_sentences && english.text(it) != words.text(it) }
        fun patterns(words: Words) = ids.map { id -> Regex(words.text(id).split(PLACEHOLDER).joinToString(".+") { Regex.escape(it) }) }
        val (wrong, right) = patterns(english) to patterns(words)
        // Folders keep their names, which can look like an English button.
        assertEquals("English in ${words.locale.language}", emptyList<String>(), ui.screenText().filter { shown ->
            "Sample" !in shown && VideoRoot.entries.none { it.directory == shown } && wrong.any { it.matches(shown) } && right.none { it.matches(shown) }
        })
    }

    private fun largeText(scale: String) {
        shell("settings put system font_scale $scale")
        ui.waitFor("text at $scale") { Unit.takeIf { context.applicationContext.resources.configuration.fontScale == scale.toFloat() } }
    }

    private fun switchTo(language: String): Words {
        AppLanguage.set(context, language)
        return AppWords.inLanguage(context, Locale.forLanguageTag(language))
    }

    /** [launch] looks for English. */
    private fun launchIn(language: String) {
        instrumentation.startActivitySync(android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        ui.findLabel(AppWords.inLanguage(context, Locale.forLanguageTag(language)).text(R.string.link_box))
    }

    private fun toTop() = ui.waitFor("the top of the list") {
        val list = ui.nodes().firstOrNull { it.isScrollable }
        Unit.takeIf { list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) != true }
    }

    /** Finds a text that is on screen or anywhere in the list, down to its end and again from the top. */
    private fun seek(pattern: Regex, timeoutMs: Long = 60_000): AccessibilityNodeInfo = ui.waitFor("$pattern in the list", timeoutMs) {
        val all = ui.nodes()
        val found = all.firstOrNull { it.isVisibleToUser && (it.text ?: it.contentDescription)?.let(pattern::containsMatchIn) == true }
        if (found == null) all.firstOrNull { it.isScrollable }?.let { list ->
            if (!list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) toTop()
        }
        found
    }

    private fun seek(label: String, timeoutMs: Long = 60_000) = seek(Regex("^${Regex.escape(label)}$"), timeoutMs)

    /** Again if the screen changes between finding the button and tapping it. */
    private fun press(label: String) = ui.waitFor("a tap on $label", timeoutMs = 90_000) {
        val button = generateSequence(seek(label)) { it.parent }.firstOrNull { it.isClickable }
        Unit.takeIf { button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }
    }

    private fun listing(title: String, songs: List<JSONObject>) =
        JSONObject().put("_type", "playlist").put("id", "PLsample").put("title", title).put("channel", "Sample Channel").put("entries", JSONArray(songs)).toString()

    private fun picture(name: String) {
        SystemClock.sleep(700)
        val folder = File(context.getExternalFilesDir(null), "languages").apply { mkdirs() }
        File(folder, "$name.png").outputStream().use { checkNotNull(instrumentation.uiAutomation.takeScreenshot()).compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        val PLACEHOLDER = Regex("""%\d+\$[a-z]""")
    }
}
