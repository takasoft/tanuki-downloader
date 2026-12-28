package io.takasoft.tanukidownloader

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The tag steps on the FFmpeg that ships in the app: playlist grouping lines with awkward names,
 * cover art, adding a playlist to a file that is already saved, and keeping the original when a
 * step fails.
 */
@RunWith(AndroidJUnit4::class)
class TagWriterDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @get:Rule val artifacts = FailureArtifacts(instrumentation)
    private val work = File(context.cacheDir, "tag-writer-test")
    private val writer = TagWriter(context)
    private val store = MediaStoreSaver(context)
    private val saved = mutableListOf<Uri>()

    @Before
    fun setUp() {
        work.mkdirs()
        Fixtures.initFfmpeg(context)
    }

    @After
    fun tearDown() {
        TestHooks.onRewriteStep = null
        TestHooks.ffmpegArguments = null
        TestHooks.videoSource = null
        TestHooks.previewBase = null
        SavedFileRewriter(context).recover()
        // A test may already have removed its file, so a failed delete here is expected.
        saved.forEach { runCatching { context.contentResolver.delete(it, null, null) } }
        work.deleteRecursively()
    }

    @Test
    fun groupingWithJapaneseLineBreaksAndHashesReadsBack() {
        val grouping = PlaylistGrouping.combined(listOf(
            PlaylistGrouping.tagFor(PlaylistMembership("ドライブ用 プレイリスト", 12)),
            PlaylistGrouping.tagFor(PlaylistMembership("Mix #3", 5)),
            PlaylistGrouping.tagFor(PlaylistMembership("Line one\nLine two\r\n", 1)),
        ))
        assertEquals("ドライブ用 プレイリスト #12\nMix #3 #5\nLine one Line two #1", grouping)
        for (file in listOf(song("grouping"), Fixtures.video(context, work, "grouping-video", seconds = 2))) {
            assertTrue(writer.tagDownload(file, TagEdits(grouping = grouping), cover = null, work = work))
            val tags = checkNotNull(writer.readTags(file, work))
            assertEquals(grouping, tags["grouping"])
            assertEquals(listOf("ドライブ用 プレイリスト", "Mix #3", "Line one Line two"),
                PlaylistGrouping.lines(tags["grouping"]).map(PlaylistGrouping::nameOf))
        }
    }

    @Test
    fun editsAndCoverReachTheFileAndABrokenCoverIsLeftOut() {
        val file = song("cover")
        val edits = TagEdits(title = "Tagged", artist = "Some Artist", album = "Some Album")
        assertTrue(writer.tagDownload(file, edits, cover(), work))
        val tags = checkNotNull(writer.readTags(file, work))
        assertEquals("Some Artist", tags["artist"])
        assertEquals("Some Album", tags["album"])
        assertNotNull(coverOf(file))

        val other = song("broken-cover")
        val broken = File(work, "broken.jpg").apply { writeText("not an image") }
        assertTrue(writer.tagDownload(other, edits, broken, work))
        assertEquals("Some Album", writer.readTags(other, work)?.get("album"))
        assertNull(coverOf(other))
    }

    @Test
    fun aSecondPlaylistAddsItsLineAndKeepsEverythingElse() {
        val file = song("second")
        val edits = TagEdits(title = "Song", artist = "Artist", album = "Album",
            grouping = PlaylistGrouping.tagFor(PlaylistMembership("Road Trip", 12)))
        assertTrue(writer.tagDownload(file, edits, cover(), work))
        val entry = save(file)

        assertEquals(TagWriter.Result.UPDATED, writer.addPlaylist(entry, PlaylistMembership("夜 Mix #3", 5), work("a")))
        assertEquals("Road Trip #12\n夜 Mix #3 #5", writer.savedGrouping(entry.uri, "m4a", work))
        // The same playlist again changes nothing and adds no second line.
        assertEquals(TagWriter.Result.UNCHANGED, writer.addPlaylist(entry, PlaylistMembership("夜 Mix #3", 5), work("b")))

        val copy = File(work, "check.m4a")
        context.contentResolver.openInputStream(entry.uri)!!.use { input -> copy.outputStream().use { input.copyTo(it) } }
        val tags = checkNotNull(writer.readTags(copy, work))
        assertEquals("Artist", tags["artist"])
        assertEquals("Album", tags["album"])
        assertEquals("Song", tags["title"])
        assertEquals("Road Trip #12\n夜 Mix #3 #5", tags["grouping"])
        assertNotNull(coverOf(copy))
    }

    @Test
    fun aFailedWriteBackKeepsTheOriginal() {
        val file = song("fail")
        assertTrue(writer.tagDownload(file, TagEdits(grouping = "Road Trip #1"), cover = null, work = work))
        val entry = save(file)
        val before = contentOf(entry)

        stopAt(RewriteStep.HALFWAY) { IOException("Test: writing failed halfway") }
        assertEquals(TagWriter.Result.FAILED, writer.addPlaylist(entry, PlaylistMembership("Other", 2), work("c")))
        assertArrayEquals(before, contentOf(entry))
        assertEquals("Road Trip #1", writer.savedGrouping(entry.uri, "m4a", work))
        assertNoUnfinishedWrites()
    }

    /**
     * The app can be killed at any point of the write, when none of its own error handling runs. A
     * [Killed] error stands in for that here, and [KilledWriteTest] really kills the process.
     */
    @Test
    fun aWriteThatIsCutOffIsUndoneOnTheNextStart() {
        for (step in RewriteStep.entries) {
            val file = song("killed")
            assertTrue(writer.tagDownload(file, TagEdits(title = "Kept", grouping = "Road Trip #1"), cover(), work))
            val entry = save(file)
            val before = contentOf(entry)
            stopAt(step) { Killed() }
            assertThrows(Killed::class.java) { writer.addPlaylist(entry, PlaylistMembership("Other", 2), work("$step")) }
            val cutOff = contentOf(entry)
            assertEquals("$step", step == RewriteStep.HALFWAY, cutOff.size < before.size)

            SavedFileRewriter(context).recover()
            if (step == RewriteStep.WRITTEN) {
                // The new content was complete, so it stays.
                assertArrayEquals(cutOff, contentOf(entry))
                assertEquals("Road Trip #1\nOther #2", writer.savedGrouping(entry.uri, "m4a", work))
            } else {
                assertArrayEquals("$step", before, contentOf(entry))
            }
            assertNoUnfinishedWrites()
        }
    }

    @Test
    fun puttingTheOriginalBackCanBeCutOffOrFailToo() {
        val entry = save(song("twice"))
        val before = contentOf(entry)
        stopAt(RewriteStep.HALFWAY) { Killed() }
        assertThrows(Killed::class.java) { writer.addPlaylist(entry, PlaylistMembership("Other", 2), work("e")) }
        stopAt(RewriteStep.HALFWAY) { Killed() }
        assertThrows(Killed::class.java) { SavedFileRewriter(context).recover() }
        stopAt(RewriteStep.HALFWAY) { IOException("Test: no space left") }
        SavedFileRewriter(context).recover()
        assertFalse(before.contentEquals(contentOf(entry)))

        SavedFileRewriter(context).recover()
        assertArrayEquals(before, contentOf(entry))
        assertNoUnfinishedWrites()
    }

    @Test
    fun anUnfinishedWriteOfADeletedFileIsForgotten() {
        val entry = save(song("deleted"))
        stopAt(RewriteStep.HALFWAY) { Killed() }
        assertThrows(Killed::class.java) { writer.addPlaylist(entry, PlaylistMembership("Other", 2), work("f")) }
        context.contentResolver.delete(entry.uri, null, null)
        SavedFileRewriter(context).recover()
        assertNoUnfinishedWrites()
    }

    @Test
    fun aFileChangedByAnotherAppInTheMeantimeIsLeftAlone() {
        val entry = save(song("changed"))
        val stale = File(work, "stale.m4a").apply { writeText("an older version") }
        val updated = File(work, "new.m4a").apply { writeText("made from the older version") }
        val before = contentOf(entry)
        assertThrows(IOException::class.java) { SavedFileRewriter(context).rewrite(entry, stale, updated) }
        assertArrayEquals(before, contentOf(entry))
        assertNoUnfinishedWrites()
    }

    /** FFmpeg is frozen, so it neither exits nor reacts to a normal stop signal. */
    @Test
    fun aStuckFfmpegIsKilledAtTheTimeLimit() {
        val file = song("stuck")
        val before = file.readBytes()
        TestHooks.ffmpegArguments = { ENDLESS }
        val freezer = thread {
            waitUntil("FFmpeg to run") { endlessFfmpeg().isNotEmpty() }
            endlessFfmpeg().forEach { Process.sendSignal(it, SIGSTOP) }
        }
        val started = SystemClock.elapsedRealtime()
        assertFalse(TagWriter(context, timeoutMs = 3_000).tagDownload(file, TagEdits(title = "Never"), null, work))
        val took = SystemClock.elapsedRealtime() - started
        freezer.join()
        assertTrue("took $took ms", took in 3_000..10_000)
        assertEquals(emptyList<Int>(), endlessFfmpeg())
        assertArrayEquals(before, file.readBytes())
    }

    /** Cancel during the tag step stops FFmpeg at once and lets a waiting yt-dlp update go ahead. */
    @Test
    fun cancelDuringTheTagStepKillsFfmpegAndFreesTheRuntime() {
        TestHooks.ffmpegArguments = { ENDLESS }
        cancelDownload(
            reached = { endlessFfmpeg().isNotEmpty() },
            afterCancel = {},
        )
    }

    /**
     * Cancel while the cover art is loading. The HTTP client reports that as a failed read, which must
     * not be taken for a missing thumbnail that lets the download carry on.
     */
    @Test
    fun cancelWhileTheCoverLoadsStopsTheDownload() {
        TestHooks.ffmpegArguments = { ENDLESS }
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        cancelDownload(
            prepare = { server, id ->
                TestHooks.previewBase = server.url("")
                server.route("/vi/$id/hqdefault.jpg") {
                    asked.countDown()
                    answer.await(30, TimeUnit.SECONDS)
                    FixtureServer.Response.bytes(cover().readBytes(), "image/jpeg")
                }
            },
            reached = { asked.count == 0L },
            afterCancel = { answer.countDown() },
        )
    }

    /** Starts a song, cancels it once [reached], and checks that it stops and frees the runtime. */
    private fun cancelDownload(prepare: (FixtureServer, String) -> Unit = { _, _ -> }, reached: () -> Boolean,
                               afterCancel: () -> Unit) = runBlocking<Unit> {
        val remembered = RememberedState(context)
        val models = ViewModelStore()
        val server = FixtureServer()
        try {
            remembered.clear()
            server.redirectVideos()
            val id = Fixtures.videoId()
            server.watchPage(id, "Cancel test", song("cancel"))
            prepare(server, id)
            lateinit var model: DownloadViewModel
            instrumentation.runOnMainSync {
                model = ViewModelProvider(models, ViewModelProvider.AndroidViewModelFactory(context.applicationContext as Application))[DownloadViewModel::class.java]
            }
            withTimeout(10_000) { model.historyLoaded.await() }
            instrumentation.runOnMainSync {
                model.setKind(MediaKind.AUDIO)
                model.setPreviewPasted(false)
                model.setUrl("https://www.youtube.com/watch?v=$id")
                model.setTitle("Edited")
                model.start()
            }
            waitUntil("the step to cancel", 120_000) { reached() }
            val update = async(Dispatchers.IO) { YtDlpRuntime.exclusively { SystemClock.elapsedRealtime() } }
            delay(1_000)
            assertFalse("the update should wait for the download", update.isCompleted)

            val cancelled = SystemClock.elapsedRealtime()
            instrumentation.runOnMainSync { model.cancel(model.state.value.downloads.last().id) }
            afterCancel()
            val freed = withTimeout(10_000) { update.await() } - cancelled
            assertTrue("the runtime was freed after $freed ms", freed < 5_000)
            waitUntil("the row to be cancelled") { model.state.value.downloads.last().phase == Phase.Cancelled }
            assertTrue(endlessFfmpeg().isEmpty())
            assertTrue(store.findSaved(MediaKind.AUDIO, id).isEmpty())
        } finally {
            instrumentation.runOnMainSync { models.clear() }
            server.close()
            delay(500)
            remembered.restore()
        }
    }

    @Test
    fun aMissingFileIsSkipped() {
        val entry = save(song("missing"))
        context.contentResolver.delete(entry.uri, null, null)
        assertEquals(TagWriter.Result.SKIPPED, writer.addPlaylist(entry, PlaylistMembership("Other", 2), work("d")))
        assertFalse(File(work, "d").listFiles().orEmpty().any { it.extension == "m4a" && it.length() == 0L })
    }

    /** Stops the next write once, at [step]. */
    private fun stopAt(step: RewriteStep, error: () -> Throwable) {
        TestHooks.onRewriteStep = { if (it == step) { TestHooks.onRewriteStep = null; throw error() } }
    }

    private class Killed : Error("Test: the app was killed here")

    private fun assertNoUnfinishedWrites() =
        assertEquals(emptyList<File>(), File(context.noBackupFilesDir, SavedFileRewriter.FOLDER).listFiles().orEmpty().toList())

    private fun contentOf(entry: MediaStoreSaver.Saved): ByteArray =
        context.contentResolver.openInputStream(entry.uri)!!.use { it.readBytes() }

    /** The IDs of running [ENDLESS] FFmpeg processes. yt-dlp's own FFmpeg steps are not counted. */
    private fun endlessFfmpeg(): List<Int> = File("/proc").listFiles().orEmpty().mapNotNull { it.name.toIntOrNull() }.filter { pid ->
        "anullsrc" in runCatching { File("/proc/$pid/cmdline").readText() }.getOrDefault("")
    }

    private fun waitUntil(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            assertTrue("Timed out waiting for $what", SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(50)
        }
    }

    private fun song(name: String) = Fixtures.song(context, work, "$name-${Fixtures.tag()}", seconds = 2)

    private fun work(name: String) = File(work, name).apply { mkdirs() }

    private fun save(file: File): MediaStoreSaver.Saved {
        val id = Fixtures.videoId()
        val named = File(work, "Tag test [$id].m4a")
        check(file.renameTo(named))
        return store.save(named, MediaKind.AUDIO).also { saved += it.uri }
    }

    private fun cover(): File {
        val image = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(40, 120, 200)) }
        return File(work, "cover.jpg").apply { outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, 80, it) } }
    }

    private fun coverOf(file: File): ByteArray? = MediaMetadataRetriever().run {
        try {
            setDataSource(file.absolutePath)
            embeddedPicture
        } finally {
            release()
        }
    }

    private companion object {
        const val SIGSTOP = 19
        /** Silence at playback speed without end, so FFmpeg keeps running and prints nothing useful. */
        val ENDLESS = listOf("-nostdin", "-re", "-f", "lavfi", "-i", "anullsrc", "-f", "null", "-")
    }
}
