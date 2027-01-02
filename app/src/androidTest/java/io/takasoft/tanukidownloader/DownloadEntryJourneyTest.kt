package io.takasoft.tanukidownloader

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch

/**
 * What a download queue entry shows: where its link came from, its picture, and the length, size, and
 * format of the saved file. Also that a shared link's entry comes on screen by itself, and that a long
 * history stays usable.
 */
@RunWith(AndroidJUnit4::class)
class DownloadEntryJourneyTest : Journey() {
    private val history = File(context.filesDir, DownloadHistory.FILE_NAME)

    /** A finished song, video, and playlist each show their file's own values, also after a restart. */
    @Test
    fun finishedEntriesShowTheirFilesDetailsAndKeepThem() {
        val tag = Fixtures.tag()
        val song = song("Detail Artist - Detail Song $tag", seconds = 7)
        server.previewPages(song, "Detail Song $tag", "Detail Channel")
        val video = Fixtures.videoId()
        server.watchPage(video, "Detail Video $tag", Fixtures.video(context, work, "detail", seconds = 5), height = 360)
        created += MediaKind.VIDEO to video
        val listed = listOf(3, 4).map { song("List Artist - Listed $it $tag", seconds = it) }
        TestHooks.playlistJson = { _, _ ->
            JSONObject().put("_type", "playlist").put("id", "PLdetail").put("title", "Detail List $tag").put("entries",
                JSONArray(listed.map { JSONObject().put("_type", "url").put("id", it).put("title", "Listed")
                    .put("url", "https://www.youtube.com/watch?v=$it") })).toString()
        }

        launch()
        share("https://youtu.be/$video")
        awaitSaved(MediaKind.VIDEO, video)
        ui.select("Audio (M4A)")
        share("https://youtu.be/$song")
        awaitSaved(MediaKind.AUDIO, song)
        ui.pasteLink("https://www.youtube.com/playlist?list=PLdetail")
        ui.findLabel("Search songs", timeoutMs = 30_000)
        ui.click("Download 2")
        listed.forEach { awaitSaved(MediaKind.AUDIO, it) }
        val finished = waitForHistory { items -> items.size == 3 && items.all { it.finishedAt != null } }
        val sizes = listed.map { checkNotNull(store.findSaved(MediaKind.AUDIO, it).single().sizeBytes) }
        assertEquals(sizes.sum(), finished.last().sizeBytes)

        fun check() {
            scrollToText(Regex("^2 items · 0:07 · [\\d.]+ .?B · Audio \\(M4A\\)$"))
            scrollToText(Regex("^youtube\\.com · "))
            // How it was added is in the details. The newest entry comes first, and an open one has another button.
            ui.clickAfterScrolling("Show details")
            ui.scrollTo("Pasted link")
            ui.scrollTo("Detail Song $tag")
            ui.scrollTo("Detail Artist")
            scrollToText(Regex("^0:07 · [\\d.]+ .?B · Audio \\(M4A\\)$"))
            ui.clickAfterScrolling("Show details")
            ui.scrollTo("Shared link")
            ui.scrollTo("Detail Video $tag")
            scrollToText(Regex("^0:05 · [\\d.]+ .?B · 360p$"))
        }
        check()
        finishActivities()
        launch()
        check()
        assertEquals(finished, DownloadHistoryStore(history).read())

        // The song's cover and the video's frame come from the files, without the server's help.
        assertNotNull(picture(MediaKind.AUDIO, song))
        assertNotNull(picture(MediaKind.VIDEO, video))
    }

    /**
     * An entry without any picture, and one whose file was deleted, still say what they are. The
     * deleted one has no Play button.
     */
    @Test
    fun entriesWithoutAPictureOrAFileStayReadable() {
        val tag = Fixtures.tag()
        // No thumbnail is served, so the song has no cover art either.
        val song = song("Plain Artist - Plain $tag", seconds = 4)
        launch()
        ui.select("Audio (M4A)")
        share("https://youtu.be/$song")
        val saved = awaitSaved(MediaKind.AUDIO, song)
        waitForHistory { items -> items.all { it.finishedAt != null } }
        assertNull(coverOf(saved.uri))
        assertNull(picture(MediaKind.AUDIO, song))
        ui.scrollTo("Plain $tag")
        ui.scrollTo("Play")

        finishActivities()
        context.contentResolver.delete(saved.uri, null, null)
        launch()
        ui.scrollTo("Plain $tag")
        ui.scrollTo("File missing")
        scrollToText(Regex("^0:04 · [\\d.]+ .?B · Audio \\(M4A\\)$"))
        assertFalse(ui.exists("Play"))
        ui.scrollTo("Remove")
    }

    /**
     * Entries saved by the first release have no source, length, or size. The app fills in the length
     * and size from the files at the next start and saves them. How they were added stays unknown and isn't shown.
     */
    @Test
    fun anOldHistoryIsFilledInFromTheSavedFiles() {
        val tag = Fixtures.tag()
        val ids = List(3) { Fixtures.videoId() }
        val files = ids.mapIndexed { index, id ->
            val file = Fixtures.song(context, work, "Old $index $tag [$id]", seconds = 3 + index, title = "Old $index $tag", artist = "Old Artist")
            created += MediaKind.AUDIO to id
            store.save(file, MediaKind.AUDIO)
        }
        val options = DownloadOptions(MediaKind.AUDIO, VideoQuality.AUTO, false, SaveFolders().relativePath(MediaKind.AUDIO))
        fun source(id: String) = DownloadSource("https://www.youtube.com/watch?v=$id", null)
        val single = DownloadItem("old-single", source(ids[0]).url, MediaKind.AUDIO, 1, phase = Phase.Done,
            saved = files[0].copy(durationMs = null, sizeBytes = null),
            request = DownloadRequest(listOf(source(ids[0])), options), createdAt = 1, finishedAt = 2)
        val playlist = DownloadItem("old-list", "https://www.youtube.com/playlist?list=PLold", MediaKind.AUDIO, 2, phase = Phase.Done,
            note = Note.COUNTED, title = "Old List $tag", savedCount = 2,
            request = DownloadRequest(ids.drop(1).map(::source), options), createdAt = 3, finishedAt = 4)
        DownloadHistoryStore(history).write(listOf(single, playlist).map { it.toRecord() })
        for (field in listOf("source", "durationMs", "sizeBytes")) assertFalse(field, "\"$field\":" in history.readText())

        launch()
        ui.scrollTo("Old List $tag")
        scrollToText(Regex("^2 items · 0:09 · [\\d.]+ .?B · Audio \\(M4A\\)$"))
        ui.scrollTo("Old 0 $tag")
        scrollToText(Regex("^0:03 · [\\d.]+ .?B · Audio \\(M4A\\)$"))
        assertFalse(ui.nodes().any { node -> node.text?.let { "link" in it.toString().lowercase() && "·" in it } == true })
        val filled = waitForHistory { items -> items.first().file?.sizeBytes != null && items.last().sizeBytes != null }
        assertEquals(files[0].sizeBytes, filled.first().file?.sizeBytes)
        assertEquals(files.drop(1).sumOf { it.sizeBytes!! }, filled.last().sizeBytes)
        assertTrue(filled.all { it.source == null })
    }

    /** The preview and every entry name the site, also a converted song, a playlist, and an entry from the first release. */
    @Test
    fun thePreviewAndEveryEntryNameTheSite() {
        val tag = Fixtures.tag()
        fun entry(name: String, url: String, source: LinkSource?, count: Int = 1) = DownloadItem(name, url, MediaKind.AUDIO, count, phase = Phase.Cancelled,
            title = "$name $tag", source = source, createdAt = 1, finishedAt = 2)
        val entries = listOf(
            entry("Oldest", "https://www.youtube.com/watch?v=${Fixtures.videoId()}", null) to "youtube.com · ",
            entry("List", "My list music.youtube.com/playlist?list=PL$tag", LinkSource.PASTED, count = 2) to "youtube.com · ",
            entry("Elsewhere", "https://www.videos.example/clips/$tag", LinkSource.SHARED) to "videos.example · ",
            entry("Converted", "https://www.youtube.com/watch?v=${Fixtures.videoId()}", LinkSource.CONVERTED) to "youtube.com · From video · ",
        )
        DownloadHistoryStore(history).write(entries.map { (item, _) -> item.toRecord() })
        launch()
        for ((item, start) in entries.reversed()) {
            ui.waitFor("${item.title} with $start") {
                val all = ui.nodes()
                // The texts of an entry are all in its card.
                val card = all.firstOrNull { it.isVisibleToUser && it.text?.toString() == item.title }?.parent
                card?.let(ui::descendants)?.firstOrNull { node -> node.text?.let { it.startsWith(start) && it.drop(start.length).any(Char::isDigit) } == true }
                    ?: run {
                        all.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                        null
                    }
            }
        }
        finishActivities()
        launch()
        ui.pasteLink("https://music.youtube.com/watch?v=${Fixtures.videoId()}")
        // The entries have their dates after it, so this is the preview.
        ui.findLabel("youtube.com")
    }

    /**
     * A shared link starts while the list is scrolled far down. Its entry comes on screen by itself with
     * its title, site, and Cancel. Sharing it again adds nothing and says so.
     */
    @Test
    fun aSharedLinksEntryComesOnScreenAndASecondShareSaysSo() {
        val tag = Fixtures.tag()
        writeHistory(30, tag)
        val release = CountDownLatch(1)
        val id = song("Shown Artist - Shown $tag", release = release)
        try {
            launch()
            ui.select("Audio (M4A)")
            ui.scrollTo("Old entry 0 $tag", timeoutMs = 60_000)
            share("https://youtu.be/$id")
            // Nothing here scrolls, so the app has to.
            ui.waitFor("the new entry on screen", timeoutMs = 90_000) {
                val shown = ui.nodes().filter { it.isVisibleToUser }.mapNotNull { it.text?.toString() }
                Unit.takeIf { "Shown Artist - Shown $tag" in shown && "youtube.com" in shown && "Cancel" in shown }
            }
            ui.scrollTo("Old entry 0 $tag", timeoutMs = 60_000)
            share("https://youtu.be/$id")
            awaitToast("That video is already in the queue")
            ui.waitFor("the earlier entry on screen") {
                Unit.takeIf { ui.nodes().any { it.isVisibleToUser && it.text?.toString() == "Shown Artist - Shown $tag" } }
            }
            assertEquals(31, DownloadHistoryStore(history).read().size)
        } finally {
            release.countDown()
        }
        awaitSaved(MediaKind.AUDIO, id)
        waitForHistory { items -> items.all { it.finishedAt != null } }
        assertNothingLeftBehind()
    }

    /**
     * 200 entries open and scroll without loading all their pictures, and the screen keeps responding.
     * This measures the app's main thread, because an emulator can't tell how smooth a phone looks.
     */
    @Test
    @WithAnimations
    fun aLongHistoryLoadsOnlyWhatIsOnScreen() {
        val tag = Fixtures.tag()
        val ids = writeHistory(200, tag)
        val image = Bitmap.createBitmap(480, 360, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(60, 120, 160)) }
        val bytes = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        ids.forEach { server.serve("/vi/$it/hqdefault.jpg", FixtureServer.Response.bytes(bytes, "image/jpeg")) }
        fun asked() = server.requests().filter { it.path.startsWith("/vi/") }.map { it.path }

        launch()
        ui.scrollTo("Old entry 199 $tag")
        ui.waitFor("the first pictures") { Unit.takeIf { asked().isNotEmpty() } }
        SystemClock.sleep(2_000)
        val first = asked()
        assertTrue("${first.size} pictures were loaded for one screen", first.size <= 12)
        assertNotNull(EntryThumbnails.cached(null, ids.last()))

        // Ticks on the main thread. A gap is time in which the app could neither draw nor react.
        val main = Handler(Looper.getMainLooper())
        val gaps = mutableListOf<Long>()
        var last = SystemClock.elapsedRealtime()
        val tick = object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                gaps += now - last
                last = now
                main.postDelayed(this, 10)
            }
        }
        main.post(tick)
        val started = SystemClock.elapsedRealtime()
        try {
            ui.waitFor("the oldest entry", timeoutMs = 120_000) {
                val all = ui.nodes()
                all.firstOrNull { it.text?.toString() == "Old entry 0 $tag" } ?: run {
                    all.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    null
                }
            }
        } finally {
            main.removeCallbacks(tick)
        }
        val times = synchronized(gaps) { gaps.sorted() }
        Log.i("TanukiDownloader", "200 entries scrolled in ${SystemClock.elapsedRealtime() - started} ms. Main thread gaps: " +
            "median ${times[times.size / 2]} ms, 95% ${times[times.size * 95 / 100]} ms, longest ${times.last()} ms. ${asked().size} pictures")
        assertTrue("the main thread was busy for ${times.last()} ms", times.last() < 1_000)
        assertEquals("each picture is asked for once", asked().distinct().size, asked().size)
    }

    // ---- fixtures

    private fun song(title: String, seconds: Int = 3, release: CountDownLatch? = null): String {
        val id = Fixtures.videoId()
        val file = Fixtures.song(context, work, "song-$id", seconds = seconds)
        server.watchPage(id, title, file)
        if (release != null) server.serve("/media/$id.m4a", FixtureServer.Response.held(file, "audio/mp4", release))
        created += MediaKind.AUDIO to id
        return id
    }

    /** Saves [count] cancelled downloads as the app's history, oldest first, and returns their video IDs. */
    private fun writeHistory(count: Int, tag: String): List<String> {
        val ids = List(count) { Fixtures.videoId() }
        DownloadHistoryStore(history).write(ids.mapIndexed { index, id ->
            DownloadItem("old-$index", "https://www.youtube.com/watch?v=$id", MediaKind.AUDIO, 1, phase = Phase.Cancelled,
                pageTitle = "Old entry $index $tag", channel = "Old channel", durationMs = 60_000L + index * 1_000,
                source = LinkSource.PASTED, createdAt = index + 1L, finishedAt = index + 2L).toRecord()
        })
        return ids
    }

    private fun waitForHistory(ready: (List<DownloadRecord>) -> Boolean): List<DownloadRecord> =
        ui.waitFor("the saved history", timeoutMs = 90_000) {
            if (history.isFile) DownloadHistory.decode(history.readText()).takeIf(ready) else null
        }

    /** The picture an entry shows for a saved file when no web image can be used. */
    private fun picture(kind: MediaKind, id: String): Bitmap? = runBlocking {
        EntryThumbnails.load(context, store.findSaved(kind, id).single().uri, null, 200, 112)
    }
}
