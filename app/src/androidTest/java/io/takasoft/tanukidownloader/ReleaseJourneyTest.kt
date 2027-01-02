package io.takasoft.tanukidownloader

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Whole user journeys through the app's real UI, for the release gate (`scripts/release_gate.py`).
 * Each test starts from the launcher activity and uses the app as a person would: paste or share a
 * link, review a preview or a playlist, edit tags, download, and read a failure.
 *
 * Nothing here needs the internet. A [FixtureServer] inside the test process stands in for YouTube
 * (through yt-dlp's generic extractor), the link previews, thumbnails, and the playlist listing,
 * using the [TestHooks]. Downloads still run the bundled yt-dlp and FFmpeg, and files still go
 * through MediaStore.
 *
 * Tests clean up the files and settings they create, so the device stays usable.
 */
@RunWith(AndroidJUnit4::class)
class ReleaseJourneyTest : Journey() {
    /**
     * A pasted link opens a preview and nothing downloads until its Download button is tapped. A
     * shared link starts downloading at once. The song gets its tags, the edited album, and the
     * thumbnail as cover art, and both downloads stay in the history after the app reopens.
     */
    @Test
    @WithAnimations
    fun pastedAndSharedLinksDownloadAndStayInTheHistory() {
        val tag = Fixtures.tag()
        val songId = Fixtures.videoId()
        val videoId = Fixtures.videoId()
        // A long, multi-line description, so the preview must collapse it and keep Download reachable.
        val notes = (1..40).joinToString("\n") { "Line $it of the gate song notes $tag." }
        server.watchPage(songId, "Gate Artist - Gate Song $tag",
            Fixtures.song(context, work, "song-$tag", seconds = 4), height = null,
            description = notes, duration = "PT3M25S")
        server.watchPage(videoId, "Gate Video $tag", Fixtures.video(context, work, "video-$tag", seconds = 4), height = 360)
        TestHooks.previewBase = server.url("")
        created += MediaKind.AUDIO to songId
        created += MediaKind.VIDEO to videoId

        launch()
        ui.select("Audio (M4A)")
        // Share text from the YouTube Music app, with the link inside a sentence.
        server.previewPages(songId, "Gate Song $tag (quick title)", "Gate Artist")
        ui.pasteLink("Listen to this on YouTube Music: https://music.youtube.com/watch?v=$songId&si=gate$tag")
        // The preview shows yt-dlp's title once its details arrive. Until Download, nothing is queued.
        ui.findLabel("Gate Artist - Gate Song $tag", timeoutMs = 60_000)
        assertTrue(store.findSaved(MediaKind.AUDIO, songId).isEmpty())
        assertFalse(ui.nodes().any { it.text?.contains("[$songId]") == true })
        ui.scrollTo("Album (optional)")
        ui.enterText("Album (optional)", "Gate Album $tag")
        checkLongDescription("Line 1 of the gate song notes $tag.", length = "3:25")
        ui.clickAfterScrolling("Download audio")
        ui.waitUntilGone("Download audio")

        // The video is shared while the song downloads, so both run at once like parallel downloads do.
        // A share skips the preview by default and starts at once with the chosen format.
        ui.select("Video (MP4)")
        server.previewPages(videoId, "Gate Video $tag", "Gate Channel")
        share("Watch this https://youtu.be/$videoId?si=gate")
        ui.findText(Regex("^Video · Auto$| · Auto$| · 360p$"), timeoutMs = 30_000)
        assertFalse("a direct share must not open a preview", ui.exists("Download video"))
        awaitSaved(MediaKind.AUDIO, songId)
        val video = awaitSaved(MediaKind.VIDEO, videoId)

        val song = ui.waitFor("the song's tags") {
            store.findSaved(MediaKind.AUDIO, songId).singleOrNull()?.takeIf { it.title == "Gate Song $tag" }
        }
        assertEquals("Gate Artist", song.artist)
        assertEquals("Gate Album $tag", song.album)
        assertEquals("Music/${SaveFolders.DEFAULT_SUBFOLDER}", song.location)
        assertEquals("Download/${SaveFolders.DEFAULT_SUBFOLDER}", video.location)
        assertEquals("640 × 360", video.resolution)
        assertNotNull("the thumbnail should be the song's cover art", coverOf(song.uri))
        // A single link is not part of a playlist, so it gets no grouping tag.
        assertNull(groupingOf(song))

        // The download history is saved, so both finished downloads are still listed after the app's
        // screen and view model are gone and the app opens again.
        finishActivities()
        launch()
        // The newest comes first. Each still says which site it is from, and in its details how it was added.
        ui.scrollTo("Gate Video $tag")
        scrollToText(Regex("^youtube\\.com · "))
        ui.clickAfterScrolling("Show details")
        ui.scrollTo("Shared link")
        ui.scrollTo("Gate Song $tag")
        ui.clickAfterScrolling("Show details")
        ui.scrollTo("Pasted link")
        ui.scrollTo("Play")
        ui.scrollTo("Share")
    }

    /**
     * A shared link whose connection keeps dropping mid-file fails with a plain reason, its details
     * show yt-dlp's own "Got error" line instead of a bare "ERROR:", and Copy error details puts a
     * report with the link and step on the clipboard without private file paths.
     */
    @Test
    fun droppedDownloadExplainsWhatWentWrong() {
        val tag = Fixtures.tag()
        val id = Fixtures.videoId()
        val song = Fixtures.song(context, work, "dropped-$tag", seconds = 4)
        server.watchPage(id, "Gate Dropped $tag", song)
        // The server promises the whole file but closes after the first bytes, every time, so the
        // download fails the way it does on a phone whose connection drops.
        val head = song.readBytes().copyOf(1_000)
        server.serve("/media/$id.m4a", FixtureServer.Response(200, "audio/mp4", song.length()) { head.inputStream() })
        created += MediaKind.AUDIO to id
        context.getSharedPreferences("download_settings", Context.MODE_PRIVATE).edit()
            .putBoolean(DownloadViewModel.PREVIEW_SHARED, false).commit()

        launch()
        ui.select("Audio (M4A)")
        share("https://www.youtube.com/watch?v=$id")
        ui.findText(Regex("^youtube\\.com"), timeoutMs = 30_000)
        scrollToText(Regex(Regex.escape(DROPPED)), timeoutMs = 180_000)
        assertTrue(store.findSaved(MediaKind.AUDIO, id).isEmpty())

        ui.clickAfterScrolling("Show error details")
        // yt-dlp words this as "Did not get any data blocks" or "Got error: ... Giving up after N
        // retries", depending on when the connection closes. Either way the details name it.
        val detail = scrollToText(Regex("^ERROR: \\S")).text.toString()
        assertTrue(detail, "data blocks" in detail || "Got error" in detail)
        assertFalse(detail, "/data/" in detail)

        // Another device sharing the host clipboard can replace the report before it is read, so
        // every clip is recorded as it lands.
        val clips = java.util.concurrent.CopyOnWriteArrayList<String>()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            clips += clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        }
        instrumentation.runOnMainSync { clipboard.addPrimaryClipChangedListener(listener) }
        try {
            ui.clickAfterScrolling("Copy error details")
            ui.findLabel("Copied", timeoutMs = 60_000)
            instrumentation.waitForIdleSync()
        } finally {
            instrumentation.runOnMainSync { clipboard.removePrimaryClipChangedListener(listener) }
        }
        val copied = clips.firstOrNull { it.startsWith("Tanuki Downloader error report") }.orEmpty()
        assertTrue(clips.toString(), copied.isNotEmpty())
        assertTrue(copied, "https://www.youtube.com/watch?v=$id" in copied)
        assertTrue(copied, "Failed while: downloading" in copied && DROPPED in copied && detail.lines().first() in copied)
        assertFalse(copied, "/data/" in copied || "/storage/" in copied)
    }

    /**
     * A shared link starts downloading without a preview. "Use this link" from the app's search does
     * the same and says where the link came from. Turning on the shared-links switch under "Link
     * previews" makes the next share open a preview, while the other two switches stay as they were.
     */
    @Test
    fun sharedLinkDownloadsAtOnceAndThePreviewCanBeTurnedOn() {
        val tag = Fixtures.tag()
        val videoId = Fixtures.videoId()
        server.watchPage(videoId, "Share Video $tag", Fixtures.video(context, work, "share-$tag", seconds = 3), height = 360)
        val searchId = Fixtures.videoId()
        server.watchPage(searchId, "Search Video $tag", Fixtures.video(context, work, "search-$tag", seconds = 3), height = 360)
        val previewId = Fixtures.videoId()
        server.previewPages(previewId, "Previewed Video $tag", "Gate Channel")
        TestHooks.previewBase = server.url("")
        created += MediaKind.VIDEO to videoId
        created += MediaKind.VIDEO to searchId
        val prefs = context.getSharedPreferences("download_settings", Context.MODE_PRIVATE)

        launch()
        share("https://youtu.be/$videoId")
        // Scrolling here could move the link box away, which has to be on screen after the settings close.
        ui.click("Show details", timeoutMs = 30_000)
        ui.findLabel("Shared link")
        awaitSaved(MediaKind.VIDEO, videoId)

        // The browser tab's "Use this link" button sends this intent back to the app.
        context.startActivity(Intent(YouTubeSearch.ACTION_USE_LINK, Uri.parse("https://www.youtube.com/watch?v=$searchId"))
            .setClass(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ui.click("Show details", timeoutMs = 30_000)
        ui.findLabel("From search")
        awaitSaved(MediaKind.VIDEO, searchId)

        openSettings()
        val item = ui.findLabel("Shared from other apps")
        assertTrue(generateSequence(item) { it.parent }.first { it.isClickable }.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        ui.waitFor("the setting to be saved") { prefs.getBoolean(DownloadViewModel.PREVIEW_SHARED, false).takeIf { it } }
        closeSettings()
        assertTrue(prefs.getBoolean(DownloadViewModel.PREVIEW_PASTED, DownloadViewModel.DEFAULT_PREVIEW_PASTED))
        assertFalse(prefs.getBoolean(DownloadViewModel.PREVIEW_SEARCH, DownloadViewModel.DEFAULT_PREVIEW_SEARCH))

        share("https://youtu.be/$previewId")
        ui.findLabel("Previewed Video $tag", timeoutMs = 60_000)
        ui.scrollTo("Download video")
        assertTrue(store.findSaved(MediaKind.VIDEO, previewId).isEmpty())
        ui.clickAfterScrolling("Cancel")
        ui.waitUntilGone("Previewed Video $tag")
    }

    /**
     * A pasted playlist opens its review, where one item's artist and album are edited. Each file
     * gets a grouping line with the playlist name and its position, and the album stays the real
     * album. A second playlist with the same songs adds its own line to the saved files without
     * downloading them again.
     */
    @Test
    fun playlistDownloadTagsEachFileWithThePlaylist() {
        val tag = Fixtures.tag()
        // The colon and percent sign must survive as literal text in the tag.
        val first = "Gate Road Trip: 100% $tag"
        // Japanese text and a name that already ends in " #<digits>".
        val second = "ドライブ Mix #3 $tag"
        val ids = List(2) { Fixtures.videoId() }
        ids.forEachIndexed { index, id ->
            server.watchPage(id, "Gate Artist - Road ${index + 1} $tag",
                Fixtures.song(context, work, "road-$index-$tag", seconds = 3, frequency = 330 + index * 110))
            created += MediaKind.AUDIO to id
        }
        // Cover art must never fail a download: one thumbnail is missing and the other isn't an image.
        TestHooks.previewBase = server.url("")
        server.serve("/vi/${ids[1]}/hqdefault.jpg", FixtureServer.Response.bytes("not a jpeg".toByteArray(), "image/jpeg"))
        var listed = first to ids
        TestHooks.playlistJson = { _, _ ->
            val (title, entries) = listed
            JSONObject().put("_type", "playlist").put("id", "PLgate$tag").put("title", title).put("entries", JSONArray(
                entries.mapIndexed { index, id ->
                    JSONObject().put("_type", "url").put("id", id).put("title", "Gate Artist - Road ${ids.indexOf(id) + 1} $tag")
                        .put("url", "https://www.youtube.com/watch?v=$id")
                },
            )).toString()
        }

        launch()
        ui.select("Audio (M4A)")
        ui.pasteLink("https://music.youtube.com/playlist?list=PLgate$tag&si=gate")
        ui.findLabel("Search songs", timeoutMs = 30_000)
        ui.click("Edit tags for Gate Artist - Road 1 $tag")
        ui.findLabel("Edit tags")
        ui.enterText("Artist (optional)", "Edited Artist $tag")
        ui.enterText("Album (optional)", "Edited Album $tag")
        ui.click("Save")
        ui.waitUntilGone("Edit tags")
        ui.click("Download 2")
        val saved = ids.mapIndexed { index, id ->
            ui.waitFor("the tags of song ${index + 1}", timeoutMs = 180_000) {
                store.findSaved(MediaKind.AUDIO, id).singleOrNull()?.takeIf { it.title == "Road ${index + 1} $tag" }
            }
        }
        assertEquals("Edited Artist $tag", saved[0].artist)
        assertEquals("Edited Album $tag", saved[0].album)
        assertEquals("Gate Artist", saved[1].artist)
        // The playlist name never becomes the album. MediaStore shows the folder name for a file
        // without an album tag, so this reads the file itself.
        assertNull(albumTagOf(saved[1].uri))
        assertEquals("$first #1", groupingOf(saved[0]))
        assertEquals("$first #2", groupingOf(saved[1]))
        assertNull(coverOf(saved[0].uri))
        assertNull(coverOf(saved[1].uri))

        // The second playlist lists the songs in the other order. Both are already saved, so its button only
        // adds its name to them.
        listed = second to ids.reversed()
        ui.enterText("Paste a link or type words to search", "")
        ui.pasteLink("https://music.youtube.com/playlist?list=PLgate$tag&si=again")
        ui.findLabel("Search songs", timeoutMs = 30_000)
        ui.findLabel("2 already downloaded")
        ui.findLabel("0 selected")
        ui.click("Add playlist name")
        ui.waitFor("the second playlist's lines", timeoutMs = 180_000) {
            listOf(groupingOf(store.findSaved(saved[0].uri)!!), groupingOf(store.findSaved(saved[1].uri)!!))
                .takeIf { it == listOf("$first #1\n$second #2", "$first #2\n$second #1") }
        }
        val again = saved.map { checkNotNull(store.findSaved(it.uri)) }
        assertEquals(saved.map { it.uri }, ids.map { store.findSaved(MediaKind.AUDIO, it).single().uri })
        assertEquals("Edited Album $tag", again[0].album)
        assertEquals("Road 1 $tag", again[0].title)
    }

    /**
     * Checks the open preview's length and long description on screen: the description starts
     * collapsed, Show more expands it, and Download and Cancel can still be reached below it.
     * Compose reports the whole text to accessibility either way, so the drawn height tells them apart.
     */
    private fun checkLongDescription(firstLine: String, length: String) {
        ui.findText(Regex("^${Regex.escape(length)}( · |$)"))
        val start = Regex("^${Regex.escape(firstLine)}")
        fun height() = Rect().also { ui.findText(start).getBoundsInScreen(it) }.height()
        ui.scrollTo("Show more")
        val collapsed = height()
        assertTrue("A collapsed description should be a few lines, was $collapsed px", collapsed in 1..400)
        ui.click("Show more")
        val expanded = ui.waitFor("the description to expand") { height().takeIf { it > collapsed * 2 } }
        ui.scrollTo("Show less")
        assertTrue("Expanded $expanded px vs collapsed $collapsed px", expanded > collapsed * 2)
        assertTrue(ui.scrollTo("Cancel").isVisibleToUser)
        assertTrue(ui.scrollTo("Download audio").isVisibleToUser)
    }

    private companion object {
        const val DROPPED = "The connection dropped during the download and didn't recover. Check your connection, then tap Retry."
    }
}
