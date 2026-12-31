package io.takasoft.tanukidownloader

import android.app.Application
import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch

/** The settings page: every setting on it, folder edits that aren't saved yet, and links that arrive while it is open. */
@RunWith(AndroidJUnit4::class)
class SettingsJourneyTest : Journey() {
    private val settings = context.getSharedPreferences("download_settings", Context.MODE_PRIVATE)

    /** Each setting is changed on the page, saved under the name that released versions use, and still set after a restart. */
    @Test
    fun everySettingCanBeChangedAndIsKept() {
        launch()
        openSettings()
        for ((label, on) in listOf(SHARED to false, PASTED to true, SEARCH to false)) {
            assertEquals(label, on, isOn(label))
            click(label)
        }
        assertTrue(isOn("Download now"))
        click("Add to queue")
        assertTrue(isOn("Start on Wi-Fi"))
        click("Start on Wi-Fi")
        assertTrue(isOn("3"))
        click("2")
        ui.scrollTo("Music subfolder")
        ui.enterText("Music subfolder", " Songs/New ")
        click("Movies")
        ui.scrollTo("Movies subfolder")
        ui.enterText("Movies subfolder", "")
        assertFalse("folders wait for Save", settings.contains("audio_folder") || settings.contains("video_root"))
        ui.clickAfterScrolling("Save")
        ui.waitFor("the folders to be saved") { Unit.takeIf { settings.contains("audio_folder") } }
        assertEquals(mapOf("preview_shared_links" to true, "preview_pasted_links" to false, "preview_search_links" to true, "queue_links" to true,
            "start_on_wifi" to false, "parallel_downloads" to 2, "audio_folder" to "Songs/New", "video_folder" to "", "video_root" to "MOVIES"),
            settings.all.toMap())

        finishActivities()
        launch()
        ui.scrollTo("Save to: Movies")
        openSettings()
        for (label in listOf(SHARED, SEARCH, "Add to queue", "2")) assertTrue(label, isOn(label))
        ui.scrollTo("Music goes to Music/Songs/New, and videos go to Movies.")
        assertTrue(isOn("Movies"))
        // Back up the page, to the ones that are off.
        closeSettings()
        openSettings()
        for (label in listOf(PASTED, "Download now", "Start on Wi-Fi", "3")) assertFalse(label, isOn(label))
    }

    /** Settings that version 2026.12.30-0115 saved from its menu still apply, and looking at the page changes none of them. */
    @Test
    fun settingsOfTheVersionWithTheMenuStillApply() {
        settings.edit().putString("audio_folder", "TanukiDownloader/Old").putString("video_folder", "TanukiDownloader").putString("video_root", "MOVIES")
            .putInt("parallel_downloads", 2).putBoolean("start_on_wifi", false).putBoolean("queue_links", true)
            .putBoolean("preview_shared_links", true).putBoolean("preview_pasted_links", false).putBoolean("preview_search_links", true).commit()
        val before = settings.all.toMap()
        launch()
        ui.scrollTo("Save to: Movies/TanukiDownloader")
        openSettings()
        for ((label, on) in listOf(SHARED to true, PASTED to false, SEARCH to true, "Download now" to false, "Add to queue" to true,
            "Start on Wi-Fi" to false, "2" to true, "3" to false)) assertEquals(label, on, isOn(label))
        ui.scrollTo("Music goes to Music/TanukiDownloader/Old, and videos go to Movies/TanukiDownloader.")
        closeSettings()
        assertEquals(before, settings.all.toMap())
    }

    /** A folder name that can't be used says so at its field and can't be saved. Back asks before edits are thrown away. */
    @Test
    fun foldersAreOnlyUsedAfterSaveAndBackAsksFirst() {
        launch()
        openSettings()
        ui.scrollTo("Music subfolder")
        ui.enterText("Music subfolder", "Bad:Name")
        ui.scrollTo("Use visible folder names separated by /, for example Albums/Live.")
        ui.scrollTo("Save")
        assertFalse(enabled("Save"))
        ui.pressBack()
        ui.findLabel("They can't be saved like this, because a folder name isn't valid.")
        assertFalse(ui.exists("Save"))
        ui.click("Keep editing")
        ui.waitUntilGone("Keep editing")
        ui.findLabel("Bad:Name", editable = true)

        // The arrow asks too. A half-typed name is thrown away on request, and the saved one is back.
        ui.enterText("Music subfolder", "Half")
        ui.click("Back")
        ui.findLabel("Save music in Music/Half and videos in Download/TanukiDownloader from now on?")
        ui.click("Don't save")
        ui.findLabel(LINK_BOX)
        assertEquals(emptyMap<String, Any?>(), settings.all.toMap())
        openSettings()
        ui.scrollTo("Music subfolder")
        ui.findLabel("TanukiDownloader", editable = true)

        // Undo and Use defaults only fill in the fields.
        ui.enterText("Music subfolder", "Albums")
        ui.clickAfterScrolling("Undo changes")
        ui.waitUntilGone("Undo changes")
        ui.enterText("Music subfolder", "Albums/Live")
        ui.click("Back")
        ui.click("Save")
        ui.findLabel(LINK_BOX)
        ui.select("Audio (M4A)")
        ui.scrollTo("Save to: Music/Albums/Live")
        openSettings()
        ui.clickAfterScrolling("Use defaults")
        ui.findLabel("These folders aren't used until you tap Save.")
        assertEquals("Albums/Live", settings.getString("audio_folder", null))
        ui.clickAfterScrolling("Save")
        ui.waitUntilGone("Undo changes")
        assertEquals("TanukiDownloader", settings.getString("audio_folder", null))
        // Nothing would be lost now, so Back leaves at once.
        ui.pressBack()
        ui.findLabel(LINK_BOX)
    }

    /** Turning the phone keeps the page and what is typed on it, and an update of yt-dlp goes on and says how it ended. */
    @Test
    fun rotationKeepsThePageItsEditsAndTheUpdate() {
        val finish = CountDownLatch(1)
        TestHooks.ytDlpUpdate = { finish.await(); YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE }
        try {
            launch()
            openSettings()
            ui.scrollTo("Music subfolder")
            ui.enterText("Music subfolder", "Typed/Hal")
            ui.clickAfterScrolling("Update yt-dlp now")
            ui.findLabel("Updating yt-dlp…")
            assertFalse(enabled("Updating yt-dlp…"))
            turned {
                ui.findLabel("Settings")
                ui.scrollTo("Updating yt-dlp…")
                assertFalse(enabled("Updating yt-dlp…"))
                finish.countDown()
                ui.scrollTo("yt-dlp is up to date.")
            }
            TestHooks.ytDlpUpdate = { throw YoutubeDLException("offline") }
            ui.clickAfterScrolling("Update yt-dlp now")
            ui.scrollTo("Could not update yt-dlp. Check your connection and try again.")
            assertFalse(ui.exists("yt-dlp is up to date."))
            ui.click("Back")
            ui.findLabel("Save music in Music/Typed/Hal and videos in Download/TanukiDownloader from now on?")
            turned { ui.findLabel("Save music in Music/Typed/Hal and videos in Download/TanukiDownloader from now on?") }
            ui.click("Don't save")
            ui.findLabel(LINK_BOX)
        } finally {
            finish.countDown()
            TestHooks.ytDlpUpdate = null
        }
    }

    /**
     * A shared link does the same as without the page and comes on screen: a video's queue entry, a preview, and a
     * playlist's page. Folder edits that weren't saved are not used for it, and are still there afterwards.
     */
    @Test
    fun aLinkSharedWhileThePageIsOpenIsShown() {
        val tag = Fixtures.tag()
        val id = Fixtures.videoId()
        server.watchPage(id, "Settings Artist - Shared $tag", Fixtures.song(context, work, "song-$id", seconds = 3))
        created += MediaKind.AUDIO to id
        launch()
        ui.select("Audio (M4A)")
        openSettings()
        ui.scrollTo("Music subfolder")
        ui.enterText("Music subfolder", "Not Saved")
        share("https://youtu.be/$id")
        ui.waitFor("the shared link's entry on screen") {
            Unit.takeIf { ui.nodes().any { it.isVisibleToUser && it.text?.startsWith("Shared link") == true } }
        }
        assertEquals("Music/TanukiDownloader", awaitSaved(MediaKind.AUDIO, id).location)

        openSettings()
        ui.scrollTo("Not Saved")
        ui.clickAfterScrolling("Undo changes")
        ui.waitUntilGone("Undo changes")
        closeSettings()
        openSettings()
        click(SHARED)
        val previewed = Fixtures.videoId()
        server.previewPages(previewed, "Previewed $tag", "Settings Channel")
        share("https://youtu.be/$previewed")
        ui.findLabel("Previewed $tag", timeoutMs = 60_000)
        assertFalse(ui.exists("Back"))
        assertTrue(store.findSaved(MediaKind.AUDIO, previewed).isEmpty())

        openSettings()
        TestHooks.playlistJson = { _, _ ->
            JSONObject().put("_type", "playlist").put("id", "PLset$tag").put("title", "Shared List $tag").put("entries",
                JSONArray(List(2) { JSONObject().put("id", Fixtures.videoId()).put("title", "Item $it") })).toString()
        }
        share("https://www.youtube.com/playlist?list=PLset$tag")
        ui.findLabel("Shared List $tag", timeoutMs = 30_000)
        ui.findLabel("2 selected")
        ui.pressBack()
        ui.findLabel(LINK_BOX)

        // A tap on the progress notification shows the queue.
        openSettings()
        context.startActivity(Intent(MainActivity.SHOW_QUEUE).setClass(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ui.waitFor("the queue on screen") {
            Unit.takeIf { ui.nodes().any { it.isVisibleToUser && it.text?.startsWith("Shared link") == true } }
        }
    }

    /** Android stops the app in the background and starts it again: the page is open again, unless the user closed it. */
    @Test
    fun thePageReturnsAfterAndroidStoppedTheApp() {
        val stores = List(3) { ViewModelStore() }
        fun open(store: ViewModelStore, handle: SavedStateHandle): DownloadViewModel {
            var vm: DownloadViewModel? = null
            instrumentation.runOnMainSync {
                vm = ViewModelProvider(store, viewModelFactory {
                    initializer { DownloadViewModel(context.applicationContext as Application, handle) }
                })[DownloadViewModel::class.java]
            }
            return checkNotNull(vm)
        }
        fun stop(store: ViewModelStore, handle: SavedStateHandle): SavedStateHandle {
            var saved: Bundle? = null
            instrumentation.runOnMainSync {
                saved = handle.savedStateProvider().saveState()
                store.clear()
            }
            return SavedStateHandle.createHandle(saved, null)
        }
        try {
            val handle = SavedStateHandle()
            val first = open(stores[0], handle)
            assertFalse(first.state.value.settingsOpen)
            instrumentation.runOnMainSync { first.openSettings() }
            val again = stop(stores[0], handle)
            val second = open(stores[1], again)
            assertTrue(second.state.value.settingsOpen)
            instrumentation.runOnMainSync { second.closeSettings() }
            assertFalse(open(stores[2], stop(stores[1], again)).state.value.settingsOpen)
        } finally {
            instrumentation.runOnMainSync { stores.forEach { it.clear() } }
        }
    }

    // ---- the page on screen

    /** The switch or choice named [label], scrolled to if needed. */
    private fun control(label: String): AccessibilityNodeInfo {
        ui.scrollTo(label)
        return ui.waitFor("the control $label") {
            ui.nodes().filter { it.text?.toString() == label }
                .firstNotNullOfOrNull { node -> generateSequence(node) { it.parent }.firstOrNull { it.isCheckable } }
        }
    }

    private fun isOn(label: String) = control(label).isChecked

    /** Taps a switch or choice and waits until it shows the change. */
    private fun click(label: String) {
        val on = isOn(label)
        assertTrue(control(label).performAction(AccessibilityNodeInfo.ACTION_CLICK))
        ui.waitFor("$label to change") { Unit.takeIf { isOn(label) != on } }
    }

    private fun enabled(label: String) = ui.waitFor("the button $label") {
        ui.nodes().firstOrNull { it.text?.toString() == label }?.let { node ->
            generateSequence(node) { it.parent }.firstOrNull { it.isClickable || !it.isEnabled }
        }
    }.isEnabled

    /** Runs [check] with the phone on its side, once Android has rebuilt the screen for that. */
    private fun turned(check: () -> Unit) {
        fun awaitScreen(orientation: Int) = ui.waitFor("the rebuilt screen") {
            var ready = false
            instrumentation.runOnMainSync {
                ready = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .any { it.resources.configuration.orientation == orientation }
            }
            Unit.takeIf { ready }
        }
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_90)
        try {
            awaitScreen(Configuration.ORIENTATION_LANDSCAPE)
            check()
        } finally {
            instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
        }
        awaitScreen(Configuration.ORIENTATION_PORTRAIT)
    }

    private companion object {
        const val LINK_BOX = "Paste a link or type words to search"
        const val SHARED = "Shared from other apps"
        const val PASTED = "Pasted or typed"
        const val SEARCH = "\"Use this link\" in search"
    }
}
