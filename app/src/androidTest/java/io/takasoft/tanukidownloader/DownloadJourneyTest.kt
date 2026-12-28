package io.takasoft.tanukidownloader

import android.accessibilityservice.AccessibilityService
import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * One journey per download feature, through the app's real screen like [ReleaseJourneyTest], each
 * checking the saved file as well as what the screen says. [KilledDownloadTest] has the journey that
 * needs the app to be killed.
 */
@RunWith(AndroidJUnit4::class)
class DownloadJourneyTest : Journey() {

    /** The title, artist, and album typed before the download end up in the file, with the cover art. */
    @Test
    fun editedTagsAndCoverAreInTheSavedSong() {
        val tag = Fixtures.tag()
        val id = song("Page Artist - Page Song $tag")
        TestHooks.previewBase = server.url("")
        server.previewPages(id, "Page Song $tag", "Page Channel")

        launch()
        ui.select("Audio (M4A)")
        ui.pasteLink("https://www.youtube.com/watch?v=$id")
        ui.findLabel("Page Artist - Page Song $tag", timeoutMs = 60_000)
        for ((field, value) in listOf(
            "Custom title (optional)" to "My Title $tag",
            "Artist (optional)" to "My Artist $tag",
            "Album (optional)" to "わたしのアルバム $tag",
        )) {
            ui.scrollTo(field)
            ui.enterText(field, value)
        }
        ui.clickAfterScrolling("Download audio")

        val saved = awaitSaved(MediaKind.AUDIO, id)
        assertEquals("My Title $tag [$id].m4a", saved.displayName)
        val tags = checkNotNull(TagWriter(context).readTags(copyOf(saved), work))
        assertEquals("My Title $tag", tags["title"])
        assertEquals("My Artist $tag", tags["artist"])
        assertEquals("わたしのアルバム $tag", tags["album"])
        assertNotNull("the thumbnail should be the cover art", coverOf(saved.uri))
        ui.scrollTo(saved.displayName)
        ui.scrollTo("Saved to Music/${SaveFolders.DEFAULT_SUBFOLDER}")
    }

    /**
     * The chosen quality picks the best version at or below it. Play then lets Android ask which app to
     * use and remember "Always", and Share offers the file too. The chosen app is a stand-in with its
     * own user ID, which reports what it could read.
     */
    @Test
    fun chosenQualityIsSavedAndPlayAndShareHandTheFileToAnotherApp() {
        val tag = Fixtures.tag()
        val videoId = Fixtures.videoId()
        server.qualityPage(context, work, videoId, "Quality $tag", mapOf(240 to 426, 360 to 640, 720 to 1280))
        created += MediaKind.VIDEO to videoId
        val songId = song("Player Artist - Player Song $tag")
        forgetPlayers()
        try {
            launch()
            ui.click("Video quality: Auto")
            ui.click("480p")
            ui.findLabel("Video quality: 480p")
            share("https://youtu.be/$videoId")
            val video = awaitSaved(MediaKind.VIDEO, videoId)
            assertEquals("640 × 360", video.resolution)
            val asked = server.requests().map { it.path }
            assertTrue("$asked", "/hls/$videoId/360.ts" in asked)
            assertFalse("$asked", "/hls/$videoId/720.ts" in asked)
            hideStarted()
            ui.scrollTo("Saved resolution: 640 × 360")

            ui.clickAfterScrolling("Play")
            pickPlayer("Test player B", "Just once")
            checkHandedOver(video, "android.intent.action.VIEW", SECOND_PLAYER)

            // "Just once" is not remembered, so Android asks again and the other player can be used.
            ui.clickAfterScrolling("Play")
            pickPlayer("Test player A", "Just once")
            checkHandedOver(video, "android.intent.action.VIEW", FIRST_PLAYER)

            ui.clickAfterScrolling("Share")
            ui.click("Test player B")
            checkHandedOver(video, "android.intent.action.SEND", SECOND_PLAYER)

            ui.clickAfterScrolling("Clear finished")
            ui.waitUntilGone("Saved resolution: 640 × 360")
            ui.select("Audio (M4A)")
            share("https://youtu.be/$songId")
            val song = awaitSaved(MediaKind.AUDIO, songId)
            hideStarted()
            ui.clickAfterScrolling("Play")
            pickPlayer("Test player B", "Always")
            checkHandedOver(song, "android.intent.action.VIEW", SECOND_PLAYER)
            // Remembered, so this goes straight to the player without another question.
            ui.clickAfterScrolling("Play")
            checkHandedOver(song, "android.intent.action.VIEW", SECOND_PLAYER)
        } finally {
            forgetPlayers()
        }
    }

    /**
     * On a phone where no app can play the file, Play says so and nothing else changes. The request
     * names no app, so this points it at one that isn't installed and lets Android give its own answer.
     */
    @Test
    fun playWithoutAnyPlayerSaysSo() {
        val id = song("Alone Artist - Alone ${Fixtures.tag()}")
        val requests = CopyOnWriteArrayList<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action == Intent.ACTION_VIEW) {
                    requests += Intent(intent)
                    intent.setPackage("no.such.player")
                }
                return null
            }
        }
        launch()
        ui.select("Audio (M4A)")
        share("https://youtu.be/$id")
        val saved = awaitSaved(MediaKind.AUDIO, id)
        hideStarted()
        instrumentation.addMonitor(monitor)
        try {
            ui.clickAfterScrolling("Play")
            // Android draws toasts outside the app, and test images don't draw them at all, so this asks
            // Android which message the app is showing.
            ui.waitFor("the message that no app can open it") {
                Unit.takeIf { "No app on this phone can open this file" in shell("dumpsys notification") }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        val request = requests.single()
        assertNull("Play must not name an app", request.`package` ?: request.component)
        ui.scrollTo("Saved to Music/${SaveFolders.DEFAULT_SUBFOLDER}")
        ui.scrollTo("Play")
        assertEquals(saved.uri, store.findSaved(MediaKind.AUDIO, id).single().uri)
    }

    /**
     * Several links pasted at once all download, never more than the chosen number together. Links that
     * can't be queued are named with the reason.
     */
    @Test
    fun severalPastedLinksDownloadWithinTheParallelLimit() {
        val tag = Fixtures.tag()
        val release = CountDownLatch(1)
        val ids = List(4) { song("Batch Artist - Batch $it $tag", release) }
        try {
            launch()
            ui.select("Audio (M4A)")
            ui.click(context.getString(R.string.app_menu))
            ui.click("Parallel downloads: 3")
            ui.select("2")
            ui.click("Done")
            ui.waitUntilGone("Done")

            val links = ids.map { "https://youtu.be/$it" } + "https://youtu.be/${ids[0]}" +
                "https://www.youtube.com/playlist?list=PLgate$tag" + "https://vimeo.com/12345"
            // Like one pasted link, several are handled right away. There is no button to press.
            ui.pasteLink(links.joinToString("\n"))
            val notice = ui.findText(Regex("^Queued 4 downloads in order")).text.toString()
            assertTrue(notice, "Skipped 3:" in notice)
            assertTrue(notice, "watch?v=${ids[0]}: Duplicate of an earlier link." in notice)
            assertTrue(notice, "PLgate$tag: Playlists are not queued in a batch." in notice)
            assertTrue(notice, "https://vimeo.com/12345: Only YouTube links are supported." in notice)

            // The first two stay open until they are released, so a third would have to start beside them.
            ui.waitFor("two downloads to run", timeoutMs = 90_000) { Unit.takeIf { mediaAsked(ids).size == 2 } }
            SystemClock.sleep(6_000)
            assertEquals(ids.take(2).toSet(), pagesAsked(ids))
        } finally {
            release.countDown()
        }
        val saved = ids.map { awaitSaved(MediaKind.AUDIO, it) }
        assertEquals(List(4) { "Batch $it $tag" }, saved.map { it.title })
        awaitQueueEnd()
        assertNothingLeftBehind()
    }

    /** Cancelling one of three running downloads stops only that one and removes what it had fetched. */
    @Test
    fun cancellingOneDownloadLeavesTheOthersAndNoPartialFile() {
        val tag = Fixtures.tag()
        val release = CountDownLatch(1)
        val ids = List(3) { song("Cancel Artist - Cancel $it $tag", release) }
        val cancelled = ids[1]
        try {
            launch()
            ui.select("Audio (M4A)")
            for (id in ids) {
                share("https://youtu.be/$id")
                ui.waitFor("the $id download to run", timeoutMs = 90_000) { Unit.takeIf { id in mediaAsked(ids) } }
            }
            hideStarted()
            assertEquals(3, workFolders().size)
            val button = generateSequence(inRow(cancelled) { it == "Cancel" }) { it.parent }.first { it.isClickable }
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            inRow(cancelled) { it == "Cancelled" }
            ui.waitFor("the cancelled download's folder to be removed") { Unit.takeIf { workFolders().size == 2 } }
        } finally {
            release.countDown()
        }
        (ids - cancelled).forEach { awaitSaved(MediaKind.AUDIO, it) }
        awaitQueueEnd()
        assertTrue(store.findSaved(MediaKind.AUDIO, cancelled).isEmpty())
        assertNothingLeftBehind()
    }

    /**
     * A song that is already saved is not downloaded again. With "Overwrite existing files" on, the new
     * download takes its place, so there is still exactly one file.
     */
    @Test
    fun aSavedSongIsKeptUnlessOverwriteIsOn() {
        val tag = Fixtures.tag()
        val id = song("Again Artist - Again $tag")
        launch()
        ui.select("Audio (M4A)")
        share("https://youtu.be/$id")
        val first = awaitSaved(MediaKind.AUDIO, id)
        val before = copyOf(first).readBytes()
        awaitQueueEnd()

        // The same link now gives a longer recording, so a new download can't be mistaken for the old one.
        server.watchPage(id, "Again Artist - Again $tag",
            Fixtures.song(context, work, "again-new-$tag", seconds = 7, frequency = 880))
        val asked = mediaRequests(id)
        share("https://youtu.be/$id")
        ui.findLabel("Already downloaded", timeoutMs = 60_000)
        assertEquals("nothing should be downloaded", asked, mediaRequests(id))
        assertEquals(first.uri, store.findSaved(MediaKind.AUDIO, id).single().uri)
        assertArrayEquals(before, copyOf(first).readBytes())

        hideStarted()
        ui.pasteLink("https://www.youtube.com/watch?v=$id")
        ui.findText(Regex("^Already saved as audio"), timeoutMs = 60_000)
        ui.clickAfterScrolling("Overwrite existing files")
        ui.clickAfterScrolling("Download audio")
        val second = ui.waitFor("the new recording to replace the old one", timeoutMs = 180_000) {
            store.findSaved(MediaKind.AUDIO, id).singleOrNull()?.takeIf { it.uri != first.uri }
        }
        assertEquals(7.0, durationOf(second) / 1000.0, 0.3)
        awaitQueueEnd()
        assertEquals(listOf(second.uri), store.findSaved(MediaKind.AUDIO, id).map { it.uri })
        assertNothingLeftBehind()
    }

    /** A changed save folder is used by the next download and is still set when the app is opened again. */
    @Test
    fun aChangedSaveFolderIsUsedAndRemembered() {
        val tag = Fixtures.tag()
        val folder = "GateSongs/$tag"
        val id = song("Folder Artist - Folder $tag")
        launch()
        ui.select("Audio (M4A)")
        ui.click(context.getString(R.string.app_menu))
        ui.click("Save folders")
        ui.enterText("Music subfolder", folder)
        ui.click("Save")
        ui.waitUntilGone("Music subfolder")
        ui.scrollTo("Save to: Music/$folder")
        share("https://youtu.be/$id")
        assertEquals("Music/$folder", awaitSaved(MediaKind.AUDIO, id).location)
        awaitQueueEnd()

        finishActivities()
        launch()
        ui.scrollTo("Save to: Music/$folder")
        ui.click(context.getString(R.string.app_menu))
        ui.click("Save folders")
        ui.findLabel(folder, editable = true)
        ui.click("Cancel")
    }

    /** One broken playlist item doesn't stop the others, and the row says how many failed and why. */
    @Test
    fun aPlaylistSavesTheRestWhenOneItemFails() {
        val tag = Fixtures.tag()
        val ids = List(3) { song("List Artist - List ${it + 1} $tag") }
        // The second video's page is gone, as for a removed video.
        server.serve("/watch/${ids[1]}", FixtureServer.Response.notFound)
        TestHooks.playlistJson = { _, _ ->
            val entries = ids.mapIndexed { index, id ->
                JSONObject().put("_type", "url").put("id", id).put("title", "List ${index + 1} $tag")
                    .put("url", "https://www.youtube.com/watch?v=$id")
            }
            JSONObject().put("_type", "playlist").put("id", "PLpart$tag").put("title", "Partly $tag")
                .put("entries", JSONArray(entries)).toString()
        }
        launch()
        ui.select("Audio (M4A)")
        ui.pasteLink("https://www.youtube.com/playlist?list=PLpart$tag")
        ui.findLabel("Choose playlist items", timeoutMs = 30_000)
        ui.click("Download 3")
        val saved = listOf(ids[0], ids[2]).map { awaitSaved(MediaKind.AUDIO, it) }
        ui.findLabel("Saved 2 of 3. 1 failed.", timeoutMs = 60_000)
        // The positions are the ones in the playlist, so the failed item leaves a gap.
        assertEquals(listOf("Partly $tag #1", "Partly $tag #3"), saved.map(::groupingOf))
        assertTrue(store.findSaved(MediaKind.AUDIO, ids[1]).isEmpty())
        ui.clickAfterScrolling("Show error details")
        val detail = scrollToText(Regex("^ERROR: \\S")).text.toString()
        assertTrue(detail, "404" in detail)
        assertNothingLeftBehind()
    }

    /**
     * The menu shows the installed build's version, which is its UTC build time, and the version code is
     * the same moment. Copy error details and the preview requests carry the same version.
     */
    @Test
    fun theVersionIsTheBuildTimeEverywhere() {
        val installed = context.packageManager.getPackageInfo(context.packageName, 0)
        val name = checkNotNull(installed.versionName)
        val built = Instant.parse("2020-01-01T00:00:00Z").plusSeconds(installed.longVersionCode)
        fun utc(pattern: String) = DateTimeFormatter.ofPattern(pattern).withZone(ZoneOffset.UTC).format(built)
        assertTrue("$name is not the time of version code ${installed.longVersionCode}",
            name == utc("uuuuMMdd'T'HHmmss'Z'") || name == utc("uuuu.MM.dd-HHmm"))

        val id = Fixtures.videoId() // Nothing is served for it, so its details fail to load.
        TestHooks.previewBase = server.url("")
        launch()
        ui.click(context.getString(R.string.app_menu))
        ui.findLabel(context.getString(R.string.app_version, name))
        instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        ui.waitUntilGone("Link previews")

        ui.pasteLink("https://www.youtube.com/watch?v=$id")
        ui.findLabel("Copy error details", timeoutMs = 60_000)
        // Another emulator can replace the clipboard at any moment, so every clip is kept as it lands.
        val clips = CopyOnWriteArrayList<String>()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            clips += clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        }
        instrumentation.runOnMainSync { clipboard.addPrimaryClipChangedListener(listener) }
        try {
            ui.clickAfterScrolling("Copy error details")
            ui.waitFor("the copied report") { clips.firstOrNull { it.startsWith(REPORT) } }
        } finally {
            instrumentation.runOnMainSync { clipboard.removePrimaryClipChangedListener(listener) }
        }
        val report = clips.first { it.startsWith(REPORT) }
        assertTrue(report, "App version: $name" in report.lines())
        val agents = server.requests().filter { it.path == "/oembed" }.map { it.headers["user-agent"].orEmpty() }
        assertTrue("$agents", agents.isNotEmpty() && agents.all { it.startsWith("TanukiDownloader/$name ") })
    }

    // ---- fixtures

    /** Serves a song page and returns its video ID. With [release], the file stops halfway until that opens. */
    private fun song(title: String, release: CountDownLatch? = null): String {
        val id = Fixtures.videoId()
        val file = Fixtures.song(context, work, "song-$id", seconds = 3)
        server.watchPage(id, title, file)
        if (release != null) server.serve("/media/$id.m4a", FixtureServer.Response.held(file, "audio/mp4", release))
        created += MediaKind.AUDIO to id
        return id
    }

    private fun pagesAsked(ids: List<String>) =
        ids.filter { id -> server.requests().any { it.path == "/watch/$id" } }.toSet()

    private fun mediaAsked(ids: List<String>) = ids.filter { mediaRequests(it) > 0 }.toSet()

    private fun mediaRequests(id: String) = server.requests().count { it.path == "/media/$id.m4a" }

    // ---- the queue on screen

    /** Hides the card of a link that started without a preview, so only the queue shows the download. */
    private fun hideStarted() {
        ui.clickAfterScrolling("Hide")
        ui.waitUntilGone("Hide")
    }

    /** Waits until nothing is downloading. The history file is used, because rows can be off screen. */
    private fun awaitQueueEnd() {
        val history = File(context.filesDir, DownloadHistory.FILE_NAME)
        ui.waitFor("every download to finish", timeoutMs = 60_000) {
            Unit.takeIf { DownloadHistory.decode(history.readText()).all { it.finishedAt != null } }
        }
    }

    /** Finds a visible text of [id]'s queue row that matches. A row starts at the text that names its video. */
    private fun inRow(id: String, matches: (String) -> Boolean): AccessibilityNodeInfo =
        ui.waitFor("the row of $id", timeoutMs = 30_000) {
            val all = ui.nodes()
            val shown = all.filter { it.isVisibleToUser && it.text != null }
            val starts = shown.filter { !it.isEditable && ROW_START.containsMatchIn(it.text) }
            val from = starts.firstOrNull { id in it.text }?.let(::top)
            val until = starts.map(::top).filter { from != null && it > from }.minOrNull() ?: Int.MAX_VALUE
            from?.let { shown.firstOrNull { node -> top(node) in from until until && matches(node.text.toString()) } }
                ?: run {
                    all.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    null
                }
        }

    private fun top(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen).top

    // ---- players

    /**
     * Answers Android's own question about which app to use. The first time it lists every player. Later
     * the one used last is already chosen in the title, and only the others are listed.
     */
    private fun pickPlayer(label: String, button: String) {
        fun listed(name: String) = ui.nodes().firstOrNull { it.text?.toString() == name }
        ui.waitFor("Android to ask which player to use") {
            Unit.takeIf { ui.exists("Just once") && ui.exists("Always") && PLAYERS.any { listed(it) != null } }
        }
        listed(label)?.let { node ->
            val entry = generateSequence(node) { it.parent }.first { it.isClickable }
            assertTrue("Could not choose $label", entry.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        ui.click(button)
    }

    /** Checks what the stand-in player reported about [saved], then goes back to the app. */
    private fun checkHandedOver(saved: MediaStoreSaver.Saved, action: String, player: String) {
        val text = ui.waitFor("the player's report") {
            ui.nodes().firstNotNullOfOrNull { node ->
                node.text?.toString()?.takeIf { it.startsWith("stand-in=") && it.endsWith("\nend") }
            }
        }
        val facts = text.lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        assertNull(text, facts["failed"])
        assertEquals(text, player, facts["stand-in"])
        assertNotEquals("the player must be another app", Process.myUid().toString(), facts["uid"])
        assertEquals(text, action, facts["action"])
        assertEquals(text, if (saved.kind == MediaKind.AUDIO) "audio/mp4" else "video/mp4", facts["type"])
        assertEquals(text, facts["type"], facts["resolved"])
        assertEquals(text, saved.displayName, facts["name"])
        val bytes = copyOf(saved).readBytes()
        val half = bytes.size / 2
        assertEquals(text, bytes.size.toString(), facts["size"])
        assertEquals(text, sha256(bytes.copyOfRange(half, bytes.size)), facts["second half"])
        assertEquals(text, sha256(bytes.copyOfRange(0, half)), facts["first half"])
        assertTrue(text, (facts["duration"]?.toLongOrNull() ?: 0) > 1_000)
        assertEquals(text, "no", facts["writable"])
        instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        ui.findLabel(context.getString(R.string.app_menu))
    }

    /** Makes Android forget an "Always" answer for the stand-in players. No other app's choice is changed. */
    private fun forgetPlayers() {
        shell("pm clear-package-preferred-activities ${instrumentation.context.packageName}")
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes().decodeToString() }

    // ---- files

    private fun copyOf(saved: MediaStoreSaver.Saved): File =
        File(work, "copy.${saved.displayName.substringAfterLast('.')}").apply {
            context.contentResolver.openInputStream(saved.uri)!!.use { input -> outputStream().use { input.copyTo(it) } }
        }

    private fun durationOf(saved: MediaStoreSaver.Saved): Long = MediaMetadataRetriever().run {
        try {
            setDataSource(context, saved.uri)
            extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
        } finally {
            release()
        }
    }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val REPORT = "Tanuki Downloader error report"
        val PLAYERS = listOf("Test player A", "Test player B")
        const val FIRST_PLAYER = "io.takasoft.tanukidownloader.StandInPlayer"
        const val SECOND_PLAYER = "io.takasoft.tanukidownloader.StandInPlayer\$Second"
        /** A row is named by its link until the file is saved, then by the file name. */
        val ROW_START = Regex("""^https://www\.youtube\.com/watch\?v=|\[g[0-9a-f]{10}]\.(m4a|mp4)$""")
    }
}
