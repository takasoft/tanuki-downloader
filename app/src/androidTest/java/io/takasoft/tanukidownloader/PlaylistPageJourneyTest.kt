package io.takasoft.tanukidownloader

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch

/** The playlist page: what it lists, picking songs on it, and the files and tags that come out. */
@RunWith(AndroidJUnit4::class)
class PlaylistPageJourneyTest : Journey() {
    /**
     * A playlist with a song that is already saved and a private video. The page says so, the user edits
     * one song's tags and unchecks another, and only the picked ones are saved, each with its place in the
     * original playlist. The saved song isn't downloaded again and gets the playlist's name too.
     */
    @Test
    fun pickedSongsAreSavedWithTheirOriginalPositions() {
        val tag = Fixtures.tag()
        val ids = List(5) { Fixtures.videoId() }
        val names = List(5) { "Page Song ${it + 1} $tag" }
        for (index in listOf(0, 1, 2, 4)) {
            server.watchPage(ids[index], "Page Artist - ${names[index]}",
                Fixtures.song(context, work, "page-$index", seconds = 3, frequency = 330 + index * 50))
            created += MediaKind.AUDIO to ids[index]
        }
        val before = store.save(Fixtures.song(context, work, "Saved $tag [${ids[1]}]", seconds = 3, title = names[1]), MediaKind.AUDIO)
        TestHooks.playlistJson = { _, _ ->
            listing("Page Mix: 100% $tag", ids.mapIndexed { index, id ->
                if (index == 3) JSONObject().put("id", id).put("title", "[Private video]")
                else JSONObject().put("id", id).put("title", names[index]).put("duration", 1_800 + index).put("channel", "Page Artist - Topic")
            })
        }

        launch()
        ui.select("Audio (M4A)")
        ui.pasteLink("https://www.youtube.com/playlist?list=PLpage$tag")
        ui.findLabel("Page Mix: 100% $tag", timeoutMs = 30_000)
        ui.findLabel("5 songs · 2 h 0 min")
        ui.findLabel("1 already downloaded · 1 unavailable")
        ui.findLabel("3 selected")
        assertEquals(listOf(true, false, true, false, true), names.indices.map { row(it + 1).isChecked })
        assertFalse("a private video can't be chosen", row(4).isEnabled)
        assertFalse(ui.exists("Edit tags for [Private video]"))
        ui.findLabel("You already have the saved songs, so they aren't downloaded again. They only get this playlist's name.")
        assertFalse("checking a saved song would do nothing", row(2).isEnabled)
        assertFalse(ui.exists("Edit tags for ${names[1]}"))
        assertFalse(ui.exists("New only"))
        ui.findLabel("Page Artist · 30:00")

        // The song isn't saved as a video, so there it is new again. The song unchecked by hand stays so.
        click(row(3))
        ui.findLabel("2 selected")
        ui.click("Change format")
        ui.click("Video (MP4) · 720p")
        ui.findLabel("3 selected")
        ui.findLabel("1 unavailable")
        assertEquals(listOf(true, true, false, false, true), names.indices.map { row(it + 1).isChecked })
        ui.click("Change format")
        ui.click("Audio (M4A)")
        ui.findLabel("2 selected")
        assertFalse(row(2).isChecked)

        ui.click("Edit tags for ${names[4]}")
        ui.findLabel("Edit tags")
        ui.enterText("Artist (optional)", "Edited Artist $tag")
        ui.click("Save")
        ui.findLabel("Edited Artist $tag · 30:04")
        ui.click("Download 2")

        val saved = listOf(0, 4).map { awaitSaved(MediaKind.AUDIO, ids[it]) }
        ui.findLabel("Saved 2 of 2.", timeoutMs = 60_000)
        ui.findLabel("1 song that you already had now has the playlist's name.")
        assertEquals(listOf("Page Mix: 100% $tag #1", "Page Mix: 100% $tag #5"), saved.map(::groupingOf))
        assertEquals(listOf("Page Artist", "Edited Artist $tag"), saved.map { it.artist })
        assertTrue("the unchecked song isn't downloaded", store.findSaved(MediaKind.AUDIO, ids[2]).isEmpty())
        val kept = store.findSaved(MediaKind.AUDIO, ids[1]).single()
        assertEquals(before.uri, kept.uri)
        assertEquals("Page Mix: 100% $tag #2", groupingOf(kept))
        assertEquals(names[1], kept.title)
        assertEquals("nothing is downloaded for it", 0, requests(ids[1]))
        assertNothingLeftBehind()
    }

    /**
     * With every song saved, the button only adds the playlist's name. It works without the internet, waits for
     * nothing, and claims no download. The songs keep the playlists they had, and the entry is still there after
     * a restart.
     */
    @Test
    fun aPlaylistOfSavedSongsOnlyAddsItsName() {
        val tag = Fixtures.tag()
        val songs = List(3) { savedSong("Kept ${it + 1} $tag") }
        fun open(name: String, order: List<String>) {
            TestHooks.playlistJson = { _, _ ->
                listing(name, order.map { id -> JSONObject().put("id", id).put("title", "Kept $id") })
            }
            ui.pasteLink("https://www.youtube.com/playlist?list=PL${name.filter(Char::isLetterOrDigit)}")
            ui.findLabel("3 already downloaded", timeoutMs = 30_000)
            ui.findLabel("0 selected")
        }
        launch()
        ui.select("Audio (M4A)")
        open("First $tag", songs)
        assertFalse("there is nothing to wait for", button("Add to queue").isEnabled)
        assertFalse(button("Select all").isEnabled)
        ui.click("Add playlist name")
        ui.findLabel("3 songs that you already had now have the playlist's name.", timeoutMs = 60_000)
        open("Second $tag", songs.reversed())
        ui.click("Add playlist name")
        ui.waitFor("both playlists in every song", timeoutMs = 60_000) {
            Unit.takeIf {
                songs.map { groupingOf(store.findSaved(MediaKind.AUDIO, it).single()) } ==
                    List(3) { "First $tag #${it + 1}\nSecond $tag #${3 - it}" }
            }
        }
        awaitFinished()
        assertEquals(listOf(0, 0, 0), songs.map(::requests))
        assertNothingLeftBehind()

        finishActivities()
        launch()
        ui.scrollTo("Second $tag")
        ui.scrollTo("First $tag")
        assertFalse(ui.nodes().any { it.text?.startsWith("Saved ") == true || it.text?.contains("items") == true })
        val entries = history()
        assertEquals(listOf(Phase.Done, Phase.Done), entries.map { it.phase })
        assertEquals(listOf(3, 3), entries.map { it.namedCount })
    }

    /**
     * Two playlists share a song, and the second is downloaded while the first still loads that song. It is
     * downloaded once and has both names in the end.
     */
    @Test
    fun aSongThatTwoPlaylistsShareIsDownloadedOnceAndGetsBothNames() {
        val tag = Fixtures.tag()
        val release = CountDownLatch(1)
        val shared = song("Shared $tag", release)
        val own = List(2) { song("Own $it $tag") }
        launch()
        ui.select("Audio (M4A)")
        try {
            for ((index, name) in listOf("Left $tag", "Right $tag").withIndex()) {
                TestHooks.playlistJson = { _, _ ->
                    listing(name, listOf(own[index], shared).map { JSONObject().put("id", it).put("title", "Song $it") })
                }
                ui.pasteLink("https://www.youtube.com/playlist?list=PL$index$tag")
                ui.findLabel("2 selected", timeoutMs = 30_000)
                ui.click("Download 2")
                ui.waitFor("the shared song to load", timeoutMs = 90_000) { Unit.takeIf { requests(shared) == 1 } }
            }
            awaitSaved(MediaKind.AUDIO, own[1])
        } finally {
            release.countDown()
        }
        val file = awaitSaved(MediaKind.AUDIO, shared)
        awaitFinished()
        assertEquals("Left $tag #2\nRight $tag #2", groupingOf(file))
        assertEquals(1, requests(shared))
        assertEquals(listOf("Saved 2 of 2.", "Saved 1 of 2. Skipped 1 already saved or downloading."), history().map { it.status })
        assertNothingLeftBehind()
    }

    /**
     * With overwrite on, a saved song can be checked and is downloaded again. It keeps the playlist it had. The
     * other saved song only gets the name.
     */
    @Test
    fun withOverwriteOnlyCheckedSavedSongsAreDownloadedAgain() {
        val tag = Fixtures.tag()
        val ids = List(2) { savedSong("Again ${it + 1} $tag", playlist = "Older $tag") }
        for (id in ids) server.watchPage(id, "Again Artist - New $id", Fixtures.song(context, work, "new-$id", seconds = 6))
        val before = ids.map { store.findSaved(MediaKind.AUDIO, it).single() }
        TestHooks.playlistJson = { _, _ -> listing("Newer $tag", ids.map { JSONObject().put("id", it).put("title", "Again $it") }) }
        launch()
        ui.select("Audio (M4A)")
        // The box keeps its link when the page is closed, and overwrite belongs to it.
        ui.pasteLink("https://www.youtube.com/playlist?list=PLagain$tag")
        ui.findLabel("0 selected", timeoutMs = 30_000)
        ui.click("Back")
        ui.clickAfterScrolling("Overwrite existing files")
        ui.click("Review playlist")
        ui.findLabel("Overwrite is on, so saved songs that you check are downloaded again. The others only get this playlist's name.", timeoutMs = 30_000)
        click(row(1))
        ui.findLabel("1 selected")
        ui.click("New only")
        ui.findLabel("0 selected")
        click(row(1))
        ui.click("Download 1")
        ui.findLabel("1 song that you already had now has the playlist's name.", timeoutMs = 90_000)
        awaitFinished()
        val after = ids.map { store.findSaved(MediaKind.AUDIO, it).single() }
        assertEquals("New ${ids[0]}", after[0].title)
        assertEquals("the other file stays", before[1].uri, after[1].uri)
        assertEquals(List(2) { "Older $tag #7\nNewer $tag #${it + 1}" }, after.map(::groupingOf))
        assertEquals(listOf(1, 0), ids.map(::requests))
        assertNothingLeftBehind()
    }

    /**
     * "Add to queue" changes nothing yet, not even the saved songs' names. They come with the start. A saved song
     * that is gone by then is only counted.
     */
    @Test
    fun aWaitingPlaylistNamesTheSavedSongsWhenItStarts() {
        val tag = Fixtures.tag()
        val new = song("New $tag")
        val saved = List(2) { savedSong("Here ${it + 1} $tag") }
        TestHooks.playlistJson = { _, _ ->
            listing("Later $tag", (saved + new).map { JSONObject().put("id", it).put("title", "Later $it") })
        }
        launch()
        ui.select("Audio (M4A)")
        ui.pasteLink("https://www.youtube.com/playlist?list=PLlater$tag")
        ui.findLabel("1 selected", timeoutMs = 30_000)
        ui.click("Add to queue")
        ui.scrollTo("Start")
        SystemClock.sleep(3_000)
        assertEquals(listOf(null, null), saved.map { groupingOf(store.findSaved(MediaKind.AUDIO, it).single()) })
        context.contentResolver.delete(store.findSaved(MediaKind.AUDIO, saved[1]).single().uri, null, null)

        // What is still to do is kept with the entry when the app stops.
        finishActivities()
        launch()
        ui.clickAfterScrolling("Start")
        val file = awaitSaved(MediaKind.AUDIO, new)
        awaitFinished()
        assertEquals("Later $tag #3", groupingOf(file))
        assertEquals("Later $tag #1", groupingOf(store.findSaved(MediaKind.AUDIO, saved[0]).single()))
        ui.scrollTo("1 song that you already had now has the playlist's name.")
        ui.scrollTo("1 saved song could not get the playlist's name.")
        assertEquals(listOf(0, 1), listOf(saved[0], new).map(::requests))
        assertNothingLeftBehind()
    }

    /**
     * 300 songs: only pictures near the screen are asked for, a search hides songs without unchecking
     * them, a rotation keeps everything, and Back asks before it throws choices away.
     */
    @Test
    fun aLongPlaylistStaysQuickAndKeepsTheUsersChoices() {
        val tag = Fixtures.tag()
        val ids = List(300) { Fixtures.videoId() }
        val picture = ByteArrayOutputStream().also {
            Bitmap.createBitmap(480, 360, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(40, 120, 200)) }
                .compress(Bitmap.CompressFormat.JPEG, 80, it)
        }.toByteArray()
        ids.forEach { server.serve("/vi/$it/hqdefault.jpg", FixtureServer.Response.bytes(picture, "image/jpeg")) }
        TestHooks.playlistJson = { _, _ ->
            listing("Long $tag", ids.mapIndexed { index, id ->
                JSONObject().put("id", id).put("title", if (index == 249) "Needle $tag" else "Long Song ${index + 1}")
                    .put("duration", 200).put("channel", "Channel")
            })
        }
        fun pictures() = server.requests().filter { it.path.startsWith("/vi/") }.map { it.path }.toSet().size

        launch()
        ui.pasteLink("https://www.youtube.com/playlist?list=PLlong$tag")
        ui.findLabel("300 selected", timeoutMs = 30_000)
        ui.waitFor("the first pictures") { Unit.takeIf { pictures() >= 5 } }
        SystemClock.sleep(1_500)
        assertTrue("asked for ${pictures()} pictures", pictures() <= 25)

        ui.enterText("Search songs", "needle")
        ui.findLabel("300 selected, 299 not shown")
        ui.click("Clear shown")
        ui.findLabel("299 selected, 299 not shown")
        assertFalse(row(250).isChecked)
        ui.click("Clear search")
        ui.findLabel("299 selected")

        repeat(3) { scrollList() }
        val top = ui.waitFor("a row") { firstRow() }
        assertTrue("scrolled to $top", top > 10)
        instrumentation.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90)
        try {
            ui.waitFor("the turned screen") { Unit.takeIf { bounds().let { it.width() > it.height() } } }
            ui.findLabel("299 selected")
            val turned = ui.waitFor("a row") { firstRow() }
            assertTrue("row $top became $turned", turned in top - 3..top + 3)
        } finally {
            instrumentation.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_0)
        }
        ui.waitFor("the upright screen") { Unit.takeIf { bounds().let { it.width() < it.height() } } }
        // The turned screen is a new window. Android drops Back while that one doesn't have the focus yet.
        ui.waitFor("the focus") { Unit.takeIf { hasFocus() } }

        back()
        ui.findLabel("Leave this playlist?")
        ui.click("Stay")
        ui.waitUntilGone("Leave this playlist?")
        ui.findLabel("299 selected")
        ui.click("Select all")
        ui.findLabel("300 selected")
        // Nothing would be lost now, so Back leaves at once.
        back()
        ui.findLabel("Paste a link or type words to search")
        assertFalse(ui.exists("Leave this playlist?"))
    }

    /** A mix says that it was cut off, and its songs can still be picked. */
    @Test
    fun aMixSaysThatItShowsOnlyTheFirstSongs() {
        val limits = mutableListOf<Int?>()
        TestHooks.playlistJson = { _, limit ->
            limits += limit
            listing("Mix - Sample", List(checkNotNull(limit)) {
                JSONObject().put("id", Fixtures.videoId()).put("title", "Mix Song ${it + 1}")
            })
        }
        launch()
        ui.pasteLink("https://www.youtube.com/playlist?list=RD${Fixtures.videoId()}")
        ui.findLabel("This mix keeps going, so only its first 50 songs are shown.", timeoutMs = 30_000)
        assertEquals("one request", listOf<Int?>(PlaylistLinks.MIX_LIMIT), limits)
        ui.click("Clear all")
        ui.findLabel("0 selected")
        click(row(2))
        ui.findLabel("Download 1")
        // Leaving asks, because one song was picked by hand.
        ui.click("Back")
        ui.click("Leave")
        ui.findLabel("Paste a link or type words to search")
    }

    /** Android stops the app in the background and starts it again: the page comes back from the saved state. */
    @Test
    fun thePageReturnsAfterAndroidStoppedTheApp() {
        val tag = Fixtures.tag()
        val ids = List(3) { Fixtures.videoId() }
        created += MediaKind.AUDIO to ids[2]
        TestHooks.playlistJson = { _, _ ->
            listing("Kept $tag", ids.mapIndexed { index, id -> JSONObject().put("id", id).put("title", "Kept ${index + 1}") })
        }
        val link = "https://www.youtube.com/playlist?list=PLkept$tag"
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
            instrumentation.runOnMainSync { first.setKind(MediaKind.AUDIO); first.receiveShared(link) }
            ui.waitFor("the playlist") { first.state.value.playlist }
            instrumentation.runOnMainSync {
                first.togglePlaylistEntry(0)
                first.setPlaylistTags(1, "Kept 2", "Artist", "")
                first.setPlaylistQuery("kept")
            }
            // One song is saved by the time the app is back.
            store.save(Fixtures.song(context, work, "Kept 3 [${ids[2]}]", seconds = 3), MediaKind.AUDIO)
            val again = stop(stores[0], handle)
            val second = open(stores[1], again)
            val page = ui.waitFor("the saved mark") { second.state.value.playlist?.takeIf { it.isSaved(2, MediaKind.AUDIO) } }
            assertEquals("kept", page.query)
            assertEquals("Artist", page.entries[1].customArtist)
            assertEquals(setOf(1), page.selected(MediaKind.AUDIO))
            assertEquals(link, second.state.value.url)
            assertEquals(LinkSource.SHARED, second.state.value.linkSource)

            // A page that the user closed doesn't come back.
            instrumentation.runOnMainSync { second.dismissPlaylist() }
            assertNull(open(stores[2], stop(stores[1], again)).state.value.playlist)
        } finally {
            instrumentation.runOnMainSync { stores.forEach { it.clear() } }
        }
    }

    // ---- songs

    /** Serves a song and returns its video ID. With [release], the file stops halfway until that opens. */
    private fun song(title: String, release: CountDownLatch? = null): String {
        val id = Fixtures.videoId()
        val file = Fixtures.song(context, work, "song-$id", seconds = 3)
        server.watchPage(id, "Page Artist - $title", file)
        if (release != null) server.serve("/media/$id.m4a", FixtureServer.Response.held(file, "audio/mp4", release))
        created += MediaKind.AUDIO to id
        return id
    }

    /** Saves a song as if this app had downloaded it, with [playlist] as its seventh song, and returns its video ID. */
    private fun savedSong(title: String, playlist: String? = null): String {
        val id = Fixtures.videoId()
        created += MediaKind.AUDIO to id
        val file = Fixtures.song(context, work, "$title [$id]", seconds = 3, title = title)
        if (playlist != null) assertTrue(TagWriter(context).tagDownload(file, TagEdits(grouping = "$playlist #7"), null, work))
        store.save(file, MediaKind.AUDIO)
        return id
    }

    private fun requests(id: String) = server.requests().count { it.method == "GET" && it.path == "/media/$id.m4a" }

    private fun history() = DownloadHistory.decode(File(context.filesDir, DownloadHistory.FILE_NAME).readText())

    private fun awaitFinished() = ui.waitFor("every entry to finish", timeoutMs = 90_000) {
        Unit.takeIf { history().all { it.finishedAt != null } }
    }

    private fun button(label: String): AccessibilityNodeInfo = ui.waitFor("the button $label") {
        ui.nodes().firstOrNull { it.text?.toString() == label }?.let { node ->
            generateSequence(node) { it.parent }.firstOrNull { it.isClickable || !it.isEnabled }
        }
    }

    // ---- the page on screen

    private fun listing(title: String, entries: List<JSONObject>) =
        JSONObject().put("_type", "playlist").put("id", "PLtest").put("title", title).put("entries", JSONArray(entries)).toString()

    /** The checkbox row of the song at [position], found by its number. */
    private fun row(position: Int): AccessibilityNodeInfo = ui.waitFor("row $position") {
        ui.nodes().filter { it.isCheckable }.firstOrNull { number(it) == position }
    }

    private fun number(row: AccessibilityNodeInfo): Int? =
        (sequenceOf(row) + ui.descendants(row)).firstNotNullOfOrNull { node ->
            node.text?.toString()?.substringBefore(',')?.trim()?.toIntOrNull()
        }

    private fun firstRow(): Int? = ui.nodes().filter { it.isCheckable && it.isVisibleToUser }.firstNotNullOfOrNull(::number)

    private fun click(row: AccessibilityNodeInfo) = assertTrue(row.performAction(AccessibilityNodeInfo.ACTION_CLICK))

    private fun scrollList() {
        ui.nodes().first { it.isScrollable && it.childCount > 3 }.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        SystemClock.sleep(700)
    }

    private fun bounds() = android.graphics.Rect().also { checkNotNull(ui.root()).getBoundsInScreen(it) }

    private fun hasFocus(): Boolean {
        var focused = false
        instrumentation.runOnMainSync {
            focused = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).any { it.hasWindowFocus() }
        }
        return focused
    }

    private fun back() {
        instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
    }
}
