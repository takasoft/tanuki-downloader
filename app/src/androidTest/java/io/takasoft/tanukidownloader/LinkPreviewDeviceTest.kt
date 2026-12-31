package io.takasoft.tanukidownloader

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The three "Link previews" settings: shared links, pasted links, and "Use this link" in the app's
 * search. With a setting on, its links open a preview and never download by themselves. Only the
 * preview's Download button queues the video, once. With it off, a link queues exactly one job at once. Everything is served offline by [FixtureServer]. The app's own
 * download history and download settings are kept and put back.
 */
@RunWith(AndroidJUnit4::class)
class LinkPreviewDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @get:Rule val artifacts = FailureArtifacts(instrumentation)
    private val historyFile = File(context.filesDir, DownloadHistory.FILE_NAME)
    private val store = ViewModelStore()
    private lateinit var server: FixtureServer
    private var originalHistory: ByteArray? = null
    private val settings = context.getSharedPreferences("download_settings", Context.MODE_PRIVATE)
    private var originalSettings: Map<String, *> = emptyMap<String, Any>()

    @Before fun setUp() {
        runBlocking { Downloads.forget() }
        originalHistory = historyFile.takeIf { it.isFile }?.readBytes()
        originalSettings = settings.all.toMap()
        server = FixtureServer()
        TestHooks.previewBase = server.url("")
        server.redirectVideos()
    }

    @After fun tearDown() {
        instrumentation.runOnMainSync { store.clear() }
        TestHooks.previewBase = null
        TestHooks.videoSource = null
        TestHooks.playlistJson = null
        server.close()
        runBlocking { Downloads.forget() }
        originalHistory?.let { historyFile.writeBytes(it) } ?: historyFile.delete()
        settings.edit().clear().apply {
            for ((key, value) in originalSettings) when (value) {
                is Boolean -> putBoolean(key, value)
                is Int -> putInt(key, value)
                is String -> putString(key, value)
                is Long -> putLong(key, value)
                is Float -> putFloat(key, value)
            }
        }.commit()
    }

    @Test
    fun pastedAndSharedLinksOpenAPreviewAndDownloadNothing() = runBlocking<Unit> {
        val id = Fixtures.videoId()
        val title = "Preview ${Fixtures.tag()}"
        server.previewPages(id, title, "Fixture channel")
        val media = File(context.cacheDir, "preview-$id.mp4").apply { writeBytes(ByteArray(16)) }
        server.watchPage(id, title, media)
        val vm = newViewModel()
        instrumentation.runOnMainSync { vm.setPreviewShared(true); vm.setPreviewPasted(true) }
        val before = vm.state.value.downloads.size

        // A paste arrives as one edit and opens the preview straight away.
        instrumentation.runOnMainSync { vm.editUrl("https://www.youtube.com/watch?v=$id") }
        assertEquals(id, vm.state.value.preview?.videoId)
        val loaded = waitFor { vm.state.value.preview?.takeIf { !it.loadingDetails } }
        assertEquals(title, loaded.title)
        assertEquals("Fixture channel", loaded.channel)
        assertEquals("2026-01-01", loaded.uploadDate)
        assertNull(loaded.error)
        assertTrue(server.requests().any { it.path == "/oembed" })

        // Cancel closes it and queues nothing.
        instrumentation.runOnMainSync { vm.dismissLinkPreview() }
        assertNull(vm.state.value.preview)
        assertEquals("", vm.state.value.url)

        // A share with extra words opens the same preview. Sharing it again keeps that one preview.
        instrumentation.runOnMainSync { vm.receiveShared("Watch this https://youtu.be/$id?si=share") }
        val shared = waitFor { vm.state.value.preview?.takeIf { !it.loadingDetails } }
        assertEquals(title, shared.title)
        val requests = server.requests().size
        instrumentation.runOnMainSync { vm.receiveShared("Watch this https://youtu.be/$id?si=share") }
        assertEquals(id, vm.state.value.preview?.videoId)
        assertEquals(title, vm.state.value.preview?.title)
        Thread.sleep(500)
        assertEquals("A repeated share must not load the video again", requests, server.requests().size)

        assertEquals(before, vm.state.value.downloads.size)
        instrumentation.runOnMainSync { vm.dismissLinkPreview() }
        media.delete()
    }

    @Test
    fun detailsThatFailStillLeaveDownloadAndItQueuesExactlyOne() = runBlocking<Unit> {
        // Nothing is served for this video, as for a private or removed one.
        val id = Fixtures.videoId()
        val vm = newViewModel()
        instrumentation.runOnMainSync { vm.setPreviewShared(true) }
        val before = vm.state.value.downloads.size

        instrumentation.runOnMainSync { vm.receiveShared("https://youtu.be/$id") }
        val failed = waitFor { vm.state.value.preview?.takeIf { !it.loadingDetails } }
        assertNotNull(failed.error)
        assertNull(failed.title)
        assertEquals(before, vm.state.value.downloads.size)

        instrumentation.runOnMainSync { vm.downloadPreview() }
        assertNull(vm.state.value.preview)
        val queued = vm.state.value.downloads.filter { LinkParser.videoId(it.url) == id }
        assertEquals(1, queued.size)
        assertEquals(before + 1, vm.state.value.downloads.size)

        // The download itself fails here too, and is removed so the history is unchanged.
        waitFor(60_000) { vm.state.value.downloads.firstOrNull { it.id == queued.single().id && it.finished } }
        instrumentation.runOnMainSync { vm.remove(queued.single().id) }
    }

    @Test
    fun sharedVideoWithThePreviewOffQueuesOneJobAndLeavesTheOpenPreviewAlone() = runBlocking<Unit> {
        // Nothing is served for the shared video, so its download fails and is removed afterwards.
        val id = Fixtures.videoId()
        val other = Fixtures.videoId()
        server.previewPages(other, "Open preview ${Fixtures.tag()}", "Fixture channel")
        val vm = newViewModel()
        instrumentation.runOnMainSync {
            vm.setPreviewShared(false)
            vm.setPreviewPasted(true)
            vm.setKind(MediaKind.VIDEO)
            vm.setVideoQuality(VideoQuality.P720)
            // Another link's preview is open, with a custom title and overwrite on.
            vm.editUrl("https://www.youtube.com/watch?v=$other")
            vm.setTitle("Custom title")
            vm.setOverwrite(true)
        }
        assertEquals(other, vm.state.value.preview?.videoId)
        val before = vm.state.value.downloads.size

        instrumentation.runOnMainSync { vm.receiveShared("Watch this https://youtu.be/$id?si=share") }
        val first = vm.state.value
        val job = first.downloads.single { LinkParser.videoId(it.url) == id }
        assertEquals(before + 1, first.downloads.size)
        assertEquals(QueueEvent(job.id, LinkSource.SHARED), first.queueEvent)
        // The saved format and quality, never the box's overwrite or title.
        assertEquals(MediaKind.VIDEO, job.kind)
        assertEquals(VideoQuality.P720, job.videoQuality)
        val request = checkNotNull(job.request)
        assertFalse(request.options.overwrite)
        assertNull(request.sources.single().title)
        assertEquals(first.folders.relativePath(MediaKind.VIDEO), request.options.relativePath)
        // The open preview and the box are untouched.
        assertEquals(other, first.preview?.videoId)
        assertEquals("https://www.youtube.com/watch?v=$other", first.url)
        assertEquals("Custom title", first.title)
        assertTrue(first.overwrite)

        // The same share delivered again adds nothing and says so.
        instrumentation.runOnMainSync { vm.receiveShared("Watch this https://youtu.be/$id?si=share") }
        assertEquals(before + 1, vm.state.value.downloads.size)
        assertEquals(QueueEvent(job.id, LinkSource.SHARED, alreadyQueued = true), vm.state.value.queueEvent)

        instrumentation.runOnMainSync { vm.dismissLinkPreview() }
        waitFor { vm.state.value.downloads.firstOrNull { it.id == job.id && it.finished } }
        instrumentation.runOnMainSync { vm.remove(job.id) }
    }

    @Test
    fun pastedVideoWithThePreviewOffStartsAtOnceButTypingDoesNot() = runBlocking<Unit> {
        val id = Fixtures.videoId()
        val vm = newViewModel()
        instrumentation.runOnMainSync {
            vm.setPreviewPasted(false)
            vm.setKind(MediaKind.AUDIO)
        }
        val before = vm.state.value.downloads.size
        val link = "https://youtu.be/$id"

        // Typing the link one character at a time never starts anything.
        instrumentation.runOnMainSync { link.indices.forEach { vm.editUrl(link.substring(0, it + 1)) } }
        assertEquals(before, vm.state.value.downloads.size)
        assertNull(vm.state.value.preview)
        instrumentation.runOnMainSync { vm.editUrl("") }

        // A paste starts the download with no preview, and the box clears for the next link.
        instrumentation.runOnMainSync { vm.editUrl(link) }
        val state = vm.state.value
        assertNull(state.preview)
        assertEquals("", state.url)
        val job = state.downloads.single { LinkParser.videoId(it.url) == id }
        assertEquals(before + 1, state.downloads.size)
        assertEquals(MediaKind.AUDIO, job.kind)
        assertEquals(QueueEvent(job.id, LinkSource.PASTED), state.queueEvent)

        // Pasting it again while it waits adds nothing.
        instrumentation.runOnMainSync { vm.editUrl(link) }
        assertEquals(before + 1, vm.state.value.downloads.size)
        assertEquals(QueueEvent(job.id, LinkSource.PASTED, alreadyQueued = true), vm.state.value.queueEvent)

        waitFor { vm.state.value.downloads.firstOrNull { it.id == job.id && it.finished } }
        instrumentation.runOnMainSync { vm.remove(job.id) }
    }

    @Test
    fun sharedPlaylistOpensItsReviewWithEitherSetting() = runBlocking<Unit> {
        val listId = "PLshare${Fixtures.tag()}"
        val ids = List(2) { Fixtures.videoId() }
        TestHooks.playlistJson = { _, _ ->
            JSONObject().put("_type", "playlist").put("id", listId).put("title", "Shared list").put("entries", JSONArray(
                ids.map { JSONObject().put("_type", "url").put("id", it).put("title", "Song $it").put("url", "https://www.youtube.com/watch?v=$it") },
            )).toString()
        }
        val vm = newViewModel()
        val before = vm.state.value.downloads.size
        for (preview in listOf(false, true)) {
            instrumentation.runOnMainSync { vm.setPreviewShared(preview) }
            instrumentation.runOnMainSync { vm.receiveShared("https://www.youtube.com/playlist?list=$listId&si=share") }
            val playlist = waitFor { vm.state.value.playlist }
            assertEquals(ids.size, playlist.entries.size)
            assertEquals(before, vm.state.value.downloads.size)
            assertNull(vm.state.value.queueEvent)
            instrumentation.runOnMainSync { vm.dismissPlaylist() }
        }
    }

    @Test
    fun searchLinkWithThePreviewOffQueuesOneJobAndWithItOnOpensThePreview() = runBlocking<Unit> {
        // Nothing is served for the picked video, so its download fails and is removed afterwards.
        val id = Fixtures.videoId()
        val vm = newViewModel()
        instrumentation.runOnMainSync {
            vm.setPreviewSearch(false)
            vm.setPreviewShared(true)
            vm.setPreviewPasted(true)
            vm.setKind(MediaKind.AUDIO)
            vm.setTitle("Leftover title")
            vm.setOverwrite(true)
        }
        val before = vm.state.value.downloads.size
        val link = "https://www.youtube.com/watch?v=$id"

        instrumentation.runOnMainSync { vm.useLink(link) }
        val first = vm.state.value
        val job = first.downloads.single { LinkParser.videoId(it.url) == id }
        assertEquals(before + 1, first.downloads.size)
        assertEquals(QueueEvent(job.id, LinkSource.SEARCH), first.queueEvent)
        assertNull(first.preview)
        assertEquals(MediaKind.AUDIO, job.kind)
        val request = checkNotNull(job.request)
        assertFalse(request.options.overwrite)
        assertNull(request.sources.single().title)
        assertEquals(first.folders.relativePath(MediaKind.AUDIO), request.options.relativePath)

        // The same intent delivered again adds nothing.
        instrumentation.runOnMainSync { vm.useLink(link) }
        assertEquals(before + 1, vm.state.value.downloads.size)
        assertEquals(QueueEvent(job.id, LinkSource.SEARCH, alreadyQueued = true), vm.state.value.queueEvent)
        waitFor { vm.state.value.downloads.firstOrNull { it.id == job.id && it.finished } }
        instrumentation.runOnMainSync { vm.remove(job.id); vm.state.value.queueEvent?.let(vm::queueEventShown) }

        // With the search setting on, the link opens its preview and queues nothing.
        val other = Fixtures.videoId()
        server.previewPages(other, "Search preview ${Fixtures.tag()}", "Fixture channel")
        instrumentation.runOnMainSync { vm.setPreviewSearch(true); vm.useLink("https://www.youtube.com/watch?v=$other") }
        assertEquals(other, vm.state.value.preview?.videoId)
        assertNull(vm.state.value.queueEvent)
        assertEquals(before, vm.state.value.downloads.size)
        instrumentation.runOnMainSync { vm.dismissLinkPreview() }
    }

    @Test
    fun searchPlaylistOpensItsReviewWithEitherSetting() = runBlocking<Unit> {
        val listId = "PLsearch${Fixtures.tag()}"
        val ids = List(2) { Fixtures.videoId() }
        TestHooks.playlistJson = { _, _ ->
            JSONObject().put("_type", "playlist").put("id", listId).put("title", "Search list").put("entries", JSONArray(
                ids.map { JSONObject().put("_type", "url").put("id", it).put("title", "Song $it").put("url", "https://www.youtube.com/watch?v=$it") },
            )).toString()
        }
        val vm = newViewModel()
        val before = vm.state.value.downloads.size
        for (preview in listOf(false, true)) {
            instrumentation.runOnMainSync { vm.setPreviewSearch(preview) }
            instrumentation.runOnMainSync { vm.useLink("https://www.youtube.com/playlist?list=$listId") }
            val playlist = waitFor { vm.state.value.playlist }
            assertEquals(ids.size, playlist.entries.size)
            assertEquals(before, vm.state.value.downloads.size)
            assertNull(vm.state.value.queueEvent)
            instrumentation.runOnMainSync { vm.dismissPlaylist() }
        }
    }

    /**
     * Each of the three settings changes only its own path. For every setting in both positions, with
     * the other two set the opposite way, a share, a paste, and "Use this link" each do what their own
     * setting says.
     */
    @Test
    fun eachPreviewSettingOnlyChangesItsOwnPath() = runBlocking<Unit> {
        val vm = newViewModel()
        instrumentation.runOnMainSync { vm.setKind(MediaKind.AUDIO) }
        val sources = LinkSource.entries - LinkSource.CONVERTED
        for (changed in sources) for (value in listOf(true, false)) {
            val wanted = sources.associateWith { if (it == changed) value else !value }
            instrumentation.runOnMainSync {
                vm.setPreviewShared(wanted.getValue(LinkSource.SHARED))
                vm.setPreviewPasted(wanted.getValue(LinkSource.PASTED))
                vm.setPreviewSearch(wanted.getValue(LinkSource.SEARCH))
            }
            assertEquals(wanted.getValue(LinkSource.SHARED), vm.state.value.previewShared)
            assertEquals(wanted.getValue(LinkSource.PASTED), vm.state.value.previewPasted)
            assertEquals(wanted.getValue(LinkSource.SEARCH), vm.state.value.previewSearch)
            for (source in sources) {
                // Nothing is served for these videos, so previews show an error and downloads fail.
                val id = Fixtures.videoId()
                val link = "https://youtu.be/$id"
                val before = vm.state.value.downloads.size
                instrumentation.runOnMainSync {
                    when (source) {
                        LinkSource.SHARED -> vm.receiveShared(link)
                        LinkSource.PASTED -> vm.editUrl(link)
                        LinkSource.SEARCH -> vm.useLink(link)
                        LinkSource.CONVERTED -> error("Not a link")
                    }
                }
                val state = vm.state.value
                val message = "$source with $changed set to $value"
                if (wanted.getValue(source)) {
                    assertEquals(message, id, state.preview?.videoId)
                    assertEquals(message, before, state.downloads.size)
                    instrumentation.runOnMainSync { vm.dismissLinkPreview() }
                } else {
                    assertNull(message, state.preview)
                    val job = state.downloads.single { LinkParser.videoId(it.url) == id }
                    assertEquals(message, QueueEvent(job.id, source), state.queueEvent)
                    assertEquals(message, source, job.source)
                    waitFor { vm.state.value.downloads.firstOrNull { it.id == job.id && it.finished } }
                    instrumentation.runOnMainSync { vm.remove(job.id); vm.state.value.queueEvent?.let(vm::queueEventShown) }
                }
            }
        }
    }

    /**
     * The entry keeps where its link came from through a preview, a playlist review, several links at
     * once, edits in the link box, and Retry. A preview's details are in the entry from the start.
     */
    @Test
    fun theQueueKeepsWhereEachLinkCameFrom() = runBlocking<Unit> {
        val vm = newViewModel()
        fun newest() = vm.state.value.downloads.last()
        // Nothing is served for these videos, so each download fails by itself and is removed at the end.
        val before = vm.state.value.downloads.map { it.id }
        instrumentation.runOnMainSync {
            vm.setKind(MediaKind.AUDIO)
            vm.setPreviewShared(true); vm.setPreviewPasted(true); vm.setPreviewSearch(true)
        }
        for (source in LinkSource.entries - LinkSource.CONVERTED) {
            val id = Fixtures.videoId()
            server.previewPages(id, "Known title $id", "Known channel")
            val link = "https://www.youtube.com/watch?v=$id"
            instrumentation.runOnMainSync {
                when (source) {
                    LinkSource.SHARED -> vm.receiveShared(link)
                    LinkSource.PASTED -> vm.editUrl(link)
                    LinkSource.SEARCH -> vm.useLink(link)
                    LinkSource.CONVERTED -> error("Not a link")
                }
                // An added space still points to the same video.
                vm.editUrl("$link ")
            }
            waitFor { vm.state.value.preview?.takeIf { it.title != null } }
            instrumentation.runOnMainSync { vm.downloadPreview() }
            assertEquals(source, newest().source)
            assertEquals("Known title $id", newest().pageTitle)
            assertEquals("Known channel", newest().channel)
            // The box is empty again, so the next link starts as a pasted one.
            assertEquals(LinkSource.PASTED, vm.state.value.linkSource)
        }
        val failed = waitFor(60_000) { newest().takeIf { it.canRetry } }
        instrumentation.runOnMainSync { vm.retry(failed.id) }
        assertEquals(LinkSource.SEARCH, newest().source)
        assertEquals(failed.pageTitle, newest().pageTitle)

        // Several shared links wait in the box. Taking one out doesn't make the others pasted.
        val links = List(3) { "https://youtu.be/${Fixtures.videoId()}" }
        instrumentation.runOnMainSync {
            vm.receiveShared(links.joinToString(" "))
            vm.editUrl(links.drop(1).joinToString("\n"))
            vm.start()
        }
        assertEquals(List(2) { LinkSource.SHARED }, vm.state.value.downloads.takeLast(2).map { it.source })

        TestHooks.playlistJson = { _, _ ->
            JSONObject().put("_type", "playlist").put("id", "PLsource").put("title", "Source list").put("entries", JSONArray(
                List(2) { JSONObject().put("_type", "url").put("id", Fixtures.videoId()).put("title", "Song $it") })).toString()
        }
        instrumentation.runOnMainSync { vm.receiveShared("https://www.youtube.com/playlist?list=PLsource") }
        waitFor { vm.state.value.playlist }
        instrumentation.runOnMainSync { vm.downloadPlaylistSelection() }
        assertEquals("Source list", newest().title)
        assertEquals(LinkSource.SHARED, newest().source)

        waitFor(120_000) { Unit.takeIf { vm.state.value.downloads.all { it.finished } } }
        instrumentation.runOnMainSync { vm.state.value.downloads.filter { it.id !in before }.forEach { vm.remove(it.id) } }
    }

    /**
     * "New links" says what links without a preview do. With "Add to queue" they all wait, and one whose video
     * already waits stays as it is. With "Download now" they start, also the ones that waited. A preview and the
     * buttons don't follow the setting.
     */
    @Test
    fun linksWithoutAPreviewWaitOrStartAsTheSettingSays() = runBlocking<Unit> {
        // Nothing is served for these videos, so a download that starts fails by itself.
        val vm = newViewModel()
        fun phases(ids: List<String>) = ids.map { id -> vm.state.value.downloads.single { LinkParser.videoId(it.url) == id }.phase }
        fun link(id: String) = "https://youtu.be/$id"
        fun open(source: LinkSource, id: String) = instrumentation.runOnMainSync {
            when (source) {
                LinkSource.SHARED -> vm.receiveShared(link(id))
                LinkSource.PASTED -> vm.editUrl(link(id))
                LinkSource.SEARCH -> vm.useLink(link(id))
                LinkSource.CONVERTED -> error("Not a link")
            }
        }
        val sources = LinkSource.entries - LinkSource.CONVERTED
        val ids = sources.associateWith { Fixtures.videoId() }
        val several = List(2) { Fixtures.videoId() }
        val before = vm.state.value.downloads.map { it.id }
        instrumentation.runOnMainSync {
            vm.setKind(MediaKind.AUDIO)
            vm.setPreviewShared(false); vm.setPreviewPasted(false); vm.setPreviewSearch(false)
            vm.setQueueLinks(true)
            // On Wi-Fi they would start by themselves.
            vm.setStartOnWifi(false)
        }
        try {
            for ((source, id) in ids) {
                open(source, id)
                val item = vm.state.value.downloads.last()
                assertEquals(id, LinkParser.videoId(item.url))
                assertEquals(Phase.Waiting, item.phase)
                assertEquals(QueueEvent(item.id, source, change = QueueChange.ADDED), vm.state.value.queueEvent)
                // The same link again leaves it waiting and says that it is there.
                open(source, id)
                assertEquals(QueueEvent(item.id, source, alreadyQueued = true), vm.state.value.queueEvent)
                assertEquals("", vm.state.value.url)
            }
            instrumentation.runOnMainSync { vm.editUrl(several.joinToString("\n", transform = ::link)) }
            assertEquals("Added 2 downloads to the queue.", vm.state.value.notice?.let(AppWords(context)::text))
            val all = ids.values + several
            assertEquals(all.map { Phase.Waiting }, phases(all))
            assertEquals(before.size + all.size, vm.state.value.downloads.size)

            // A tap on Download starts it, whatever the setting says. So does the button for several links.
            val typed = List(3) { Fixtures.videoId() }
            instrumentation.runOnMainSync { vm.setUrl(link(typed[0])); vm.start() }
            instrumentation.runOnMainSync { vm.setUrl(typed.drop(1).joinToString("\n", transform = ::link)); vm.start() }
            assertEquals(emptyList<Phase>(), phases(typed).filter { it == Phase.Waiting })
            // With the preview on, the setting changes nothing.
            val previewed = Fixtures.videoId()
            instrumentation.runOnMainSync { vm.setPreviewPasted(true); vm.editUrl(link(previewed)) }
            assertEquals(previewed, vm.state.value.preview?.videoId)
            instrumentation.runOnMainSync { vm.dismissLinkPreview(); vm.setPreviewPasted(false) }

            instrumentation.runOnMainSync { vm.setQueueLinks(false) }
            for ((source, id) in ids) {
                open(source, id)
                val event = checkNotNull(vm.state.value.queueEvent)
                assertEquals(QueueChange.STARTED, event.change)
                assertFalse(Phase.Waiting in phases(listOf(id)))
            }
            instrumentation.runOnMainSync { vm.editUrl(several.joinToString("\n", transform = ::link)) }
            assertEquals("Queued 2 downloads in order.", vm.state.value.notice?.let(AppWords(context)::text))
            assertFalse(Phase.Waiting in phases(several))
        } finally {
            waitFor(120_000) { Unit.takeIf { vm.state.value.downloads.all { it.finished || it.phase == Phase.Waiting } } }
            instrumentation.runOnMainSync { vm.state.value.downloads.filter { it.id !in before }.forEach { vm.remove(it.id) } }
        }
    }

    @Test
    fun allLinkSettingsAreSavedForTheNextStart() = runBlocking<Unit> {
        // A fresh install uses the defaults: shares and search links download at once, pastes open a preview.
        settings.edit().remove(DownloadViewModel.PREVIEW_SHARED).remove(DownloadViewModel.PREVIEW_PASTED)
            .remove(DownloadViewModel.PREVIEW_SEARCH).remove(DownloadViewModel.QUEUE_LINKS).commit()
        var vm = newViewModel()
        assertFalse(vm.state.value.previewShared)
        assertTrue(vm.state.value.previewPasted)
        assertFalse(vm.state.value.previewSearch)
        assertFalse(vm.state.value.queueLinks)

        instrumentation.runOnMainSync {
            vm.setPreviewShared(true); vm.setPreviewPasted(false); vm.setPreviewSearch(true); vm.setQueueLinks(true)
        }
        instrumentation.runOnMainSync { store.clear() }
        vm = newViewModel()
        assertTrue(vm.state.value.previewShared)
        assertFalse(vm.state.value.previewPasted)
        assertTrue(vm.state.value.previewSearch)
        assertTrue(vm.state.value.queueLinks)
    }

    private suspend fun newViewModel(): DownloadViewModel {
        var vm: DownloadViewModel? = null
        instrumentation.runOnMainSync {
            val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(context.applicationContext as Application)
            vm = ViewModelProvider(store, factory)[DownloadViewModel::class.java]
        }
        return checkNotNull(vm).also { withTimeout(10_000) { it.historyLoaded.await() } }
    }

    private fun <T : Any> waitFor(timeoutMs: Long = 60_000, read: () -> T?): T {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            read()?.let { return it }
            Thread.sleep(100)
        }
        return checkNotNull(read()) { "timed out" }
    }
}
