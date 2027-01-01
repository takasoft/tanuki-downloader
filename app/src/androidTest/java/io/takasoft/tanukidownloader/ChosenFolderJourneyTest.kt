package io.takasoft.tanukidownloader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Size
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Folders that the user picked anywhere on the phone or on an SD card, with Android's real picker and storage. */
@RunWith(AndroidJUnit4::class)
class ChosenFolderJourneyTest : Journey() {
    private val files = SavedFiles(context)
    private val access = FolderAccess(instrumentation, ui)
    private val settings = context.getSharedPreferences("download_settings", Context.MODE_PRIVATE)
    private val tag = Fixtures.tag()
    /** Outside the folders that MediaStore writes to. */
    private val top = "TanukiTest-$tag"
    private val folder = "/sdcard/$top"
    private val granted = mutableSetOf<Uri>()
    private val made = mutableListOf(folder)

    /** A test that was cut off leaves its access behind, which outlives the process. */
    @Before
    fun forgetEarlierFolders() {
        context.contentResolver.persistedUriPermissions.map { it.uri }.filter { "TanukiTest-" in it.toString() }.forEach(access::revoke)
    }

    @After
    fun removeFolders() {
        TestHooks.onFolderSaveHalfway = null
        TestHooks.onRewriteStep = null
        finishActivities()
        granted.forEach { tree -> if (context.contentResolver.persistedUriPermissions.any { it.uri == tree }) access.revoke(tree) }
        made.forEach(access::delete)
    }

    /**
     * A video is saved, played, shared, and converted, its song gets a playlist's name, and both are still there after a
     * restart. Android lists the files for music and gallery apps.
     */
    @Test
    fun filesInAChosenFolderWorkLikeAllOthers() {
        access.assumePicker()
        val id = video("Chosen Artist - Chosen $tag", seconds = 6)
        forgetPlayers()
        try {
            launch()
            choose(MediaKind.VIDEO, "primary:$top/Clips", "$folder/Clips")
            choose(MediaKind.AUDIO, "primary:$top/Songs", "$folder/Songs")
            ui.scrollTo("Save to: $top/Clips")
            share("https://youtu.be/$id")
            val video = awaitFile(MediaKind.VIDEO, id)
            assertEquals("$top/Clips", video.location)
            // Only songs are split into artist and title.
        assertEquals("Chosen Artist - Chosen $tag", video.title)
            assertEquals("640 × 360", video.resolution)
            assertEquals(listOf(video.displayName), access.names("$folder/Clips"))
            awaitListed("video", video)

            ui.clickAfterScrolling("Play")
            pickPlayer("Test player B", "Just once")
            checkHandedOver(video, "android.intent.action.VIEW", SECOND_PLAYER)
            ui.clickAfterScrolling("Convert to audio")
            val song = awaitFile(MediaKind.AUDIO, id)
            assertEquals("$top/Songs", song.location)
            assertEquals("Chosen Artist" to "Chosen $tag", song.artist to song.title)
            awaitListed("audio", song)
            scrollToText(Regex("^youtube\\.com · From video · "))
            ui.clickAfterScrolling("Share")
            ui.click("Test player B")
            checkHandedOver(song, "android.intent.action.SEND", SECOND_PLAYER)
            for (file in listOf(video, song)) assertNotNull(SavedPictures.load(context, file.uri, Size(200, 200)))

            // A song that gets a playlist's name is put back at once when that is cut off, or at the next start when that fails too.
            val before = copyOf(song).readBytes()
            for (times in 1..2) {
                var left = times
                TestHooks.onRewriteStep = { if (it == RewriteStep.HALFWAY && left-- > 0) throw IOException("cut off") }
                assertEquals(TagWriter.Result.FAILED, TagWriter(context).addPlaylist(song, PlaylistMembership("Mix $tag", 3), work))
                TestHooks.onRewriteStep = null
                assertEquals("cut off $times times", times == 1, before.contentEquals(copyOf(song).readBytes()))
                SavedFileRewriter(context).recover()
                assertArrayEquals(before, copyOf(song).readBytes())
            }
            assertEquals(TagWriter.Result.UPDATED, TagWriter(context).addPlaylist(song, PlaylistMembership("Mix $tag", 3), work))
            assertEquals("Mix $tag #3", groupingOf(song))
        } finally {
            forgetPlayers()
        }

        finishActivities()
        launch()
        scrollToText(Regex("^youtube\\.com · From video · "))
        ui.scrollTo("Convert to audio")
        assertFalse(ui.exists("File missing"))
        share("https://youtu.be/$id")
        ui.scrollTo("Already downloaded")
        assertEquals(1, access.names("$folder/Clips").size)

        // Another app deletes both files. Nothing breaks, and the app says why it can't convert the video.
        val gone = MediaKind.entries.flatMap { files.findSaved(it, id) }
        assertEquals(2, gone.size)
        gone.forEach { file -> repeat(2) { context.contentResolver.deleteSaved(file.uri) } }
        assertEquals(List(2) { null }, gone.map { files.nameOf(it.uri) })
        for (file in gone) assertThrows(FileNotFoundException::class.java) { context.contentResolver.openInputStream(SharedMediaProvider.uriFor(context, file)) }
        ui.clickAfterScrolling("Convert to audio")
        ui.scrollTo("This video is no longer on the phone, so it can't be converted.")
        awaitCleanedUp()
    }

    /**
     * A file that another program put there counts as saved. Its tags stay as they are, and it is only replaced with
     * "Overwrite existing files". The new one then belongs to the app.
     */
    @Test
    fun filesOfOthersAreOnlyReplacedOnRequest() {
        access.assumePicker()
        val id = song("Foreign Artist - Foreign $tag", seconds = 5)
        val other = Fixtures.song(context, work, "Other $tag [$id]", seconds = 3, title = "Other $tag")
        launch()
        put(other, choose(MediaKind.AUDIO, "primary:$top", folder))
        ui.select("Audio (M4A)")
        share("https://youtu.be/$id")
        ui.scrollTo("Already downloaded")
        val found = files.findSaved(MediaKind.AUDIO, id).single()
        assertFalse(found.own)
        assertEquals(TagWriter.Result.SKIPPED, TagWriter(context).addPlaylist(found, PlaylistMembership("Mix", 1), work))
        assertArrayEquals(other.readBytes(), copyOf(found).readBytes())

        // Also after a restart, although the download list has an entry for it now.
        finishActivities()
        launch()
        ui.scrollTo("Play")
        assertFalse(files.findSaved(MediaKind.AUDIO, id).single().own)

        server.previewPages(id, "Foreign $tag", "Foreign Artist")
        finishActivities()
        launch()
        ui.pasteLink("https://youtu.be/$id")
        ui.clickAfterScrolling("Overwrite existing files")
        ui.clickAfterScrolling("Download audio")
        val mine = ui.waitFor("the new file", timeoutMs = 120_000) { files.findSaved(MediaKind.AUDIO, id).singleOrNull()?.takeIf { it.own } }
        assertEquals("Foreign $tag", mine.title)
        assertEquals(listOf(mine.displayName), access.names(folder))
    }

    /** Without access, without the folder, or when it goes away during the copy, the file is in the default folder and the app says so. */
    @Test
    fun aFolderThatIsGoneNeverLosesADownload() {
        access.assumePicker()
        launch()
        val tree = choose(MediaKind.VIDEO, "primary:$top", folder)
        fun fallsBack(why: String) {
            val id = video("Saved $why $tag")
            share("https://youtu.be/$id")
            assertEquals(why, "Movies/TanukiDownloader", awaitSaved(MediaKind.VIDEO, id).location)
            ui.scrollTo("Saved $why $tag")
            scrollToText(Regex("^youtube\\.com · "))
            scrollToText(Regex("^The chosen folder (wasn't available|couldn't be written to), so new files went to Movies/TanukiDownloader\\.$"))
            ui.scrollTo("Play")
            // The newest entry comes first. Its details have the folder that the file is in now, and how it was added.
            ui.clickAfterScrolling("Show details")
            ui.scrollTo("Folder: Movies/TanukiDownloader")
            ui.scrollTo("Shared link")
            finishActivities()
            launch()
        }
        val kept = video("Kept $tag").let {
            share("https://youtu.be/$it")
            awaitFile(MediaKind.VIDEO, it)
        }
        access.revoke(tree)
        granted.clear()
        assertEquals(emptyList<Uri>(), context.contentResolver.persistedUriPermissions.map { it.uri })
        fallsBack("without lasting access")
        // That closed the screen, so now nothing is left of the access. It must not look like the file was deleted.
        access.awaitNoAccess(tree)
        assertThrows(IOException::class.java) { files.nameOf(kept.uri) }
        assertThrows(RuntimeException::class.java) { context.contentResolver.deleteSaved(kept.uri) }
        assertEquals(listOf(kept.displayName), access.names(folder))
        fallsBack("without access")
        assertEquals(listOf(kept.displayName), access.names(folder))
        ui.scrollTo("Save to: Movies/TanukiDownloader")
        openSettings()
        ui.scrollTo(top)
        scrollToText(Regex("^This folder can't be used right now\\. New files go to Movies/TanukiDownloader "))
        closeSettings()

        choose(MediaKind.VIDEO, "primary:$top", folder)
        ui.scrollTo("Save to: $top")
        TestHooks.onFolderSaveHalfway = { access.delete(folder) }
        fallsBack("while it was deleted")
        TestHooks.onFolderSaveHalfway = null
        fallsBack("without the folder")

        // Back again, like an SD card that is put back.
        access.make(folder)
        finishActivities()
        launch()
        ui.scrollTo("Save to: $top")
        val id = video("Back $tag")
        share("https://youtu.be/$id")
        assertEquals(top, awaitFile(MediaKind.VIDEO, id).location)
        awaitCleanedUp()
    }

    /** A song from another site whose own picture is missing gets the one from its preview as cover art, also in a chosen folder. */
    @Test
    fun aSongFromAnotherSiteGetsTheOtherPicture() {
        access.assumePicker()
        server.serve("/clip.mp4", FixtureServer.Response.file(Fixtures.video(context, work, "clip", seconds = 3), "video/mp4"))
        server.serve("/quick.png", FixtureServer.Response.bytes(
            Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.encoded(), "image/png"))
        server.serve("/oembed/vimeo.com", FixtureServer.Response.json(
            JSONObject().put("title", "Quick $tag").put("thumbnail_url", server.url("/quick.png")).toString()))
        server.clipPage("/501", "Full $tag", "/clip.mp4", picture = server.url("/missing.png"))
        val link = "https://vimeo.com/501"
        val id = checkNotNull(LinkParser.itemId(link))
        created += MediaKind.AUDIO to id
        launch()
        choose(MediaKind.AUDIO, "primary:$top", folder)
        ui.select("Audio (M4A)")
        ui.pasteLink(link)
        ui.findLabel("Full $tag", timeoutMs = 60_000)
        ui.findLabel("Video thumbnail")
        ui.clickAfterScrolling("Download audio")
        val song = awaitFile(MediaKind.AUDIO, id)
        assertEquals(top, song.location)
        val cover = checkNotNull(coverOf(song.uri)) { "no cover" }
        assertTrue(Color.green(BitmapFactory.decodeByteArray(cover, 0, cover.size).getPixel(10, 10)) > 200)
        assertTrue("/missing.png" in server.requests().map { it.path })
        // The entry's own picture comes from that cover.
        assertTrue(Color.green(SavedPictures.load(context, song.uri, Size(200, 200)).getPixel(10, 10)) > 200)
        ui.scrollTo("Full $tag")
        scrollToText(Regex("^vimeo\\.com · "))
        awaitCleanedUp()
    }

    /** Two downloads are written at the same time, and a file is replaced while another one has its name. */
    @Test
    fun downloadsAreSavedSideBySide() {
        access.assumePicker()
        val ids = List(2) { song("Side Artist - Same $tag", seconds = 4 + it) }
        launch()
        choose(MediaKind.AUDIO, "primary:$top", folder)
        ui.select("Audio (M4A)")
        val both = CountDownLatch(2)
        TestHooks.onFolderSaveHalfway = {
            both.countDown()
            both.await(90, TimeUnit.SECONDS)
        }
        ids.forEach { share("https://youtu.be/$it") }
        val saved = ids.map { awaitFile(MediaKind.AUDIO, it) }
        assertEquals("both should be written at once", 0, both.count)
        TestHooks.onFolderSaveHalfway = null
        assertEquals(saved.map { it.displayName }.toSet(), access.names(folder).toSet())

        val first = saved.first()
        val again = files.save(copyOf(first).copyTo(File(work, first.displayName), overwrite = true), MediaKind.AUDIO, listOf(first),
            SaveFolder(top, access.tree("primary:$top").toString()), null).file
        assertEquals(first.displayName.replace("].m4a", "] (1).m4a"), again.displayName)
        assertEquals(listOf(again.uri), files.findSaved(MediaKind.AUDIO, ids[0]).map { it.uri })
        awaitCleanedUp()
    }

    /** An SD card that is full, taken out, and put back. */
    @Test
    fun anSdCardCanBeFullOrComeAndGo() {
        access.assumePicker()
        val card = access.card()
        assumeTrue("The device has no SD card", card != null)
        val onCard = "${card!!.path}/$top"
        made += onCard
        val id = video("On card $tag")
        launch()
        choose(MediaKind.VIDEO, "${card.id}:$top", onCard)
        ui.scrollTo("Save to: SD card/$top")
        share("https://youtu.be/$id")
        val saved = awaitFile(MediaKind.VIDEO, id)
        assertEquals("SD_CARD:$top", saved.location)
        awaitListed("video", saved)

        fun free() = ui.shell("stat -f -c %a:%S $onCard").trim().split(':').let { it[0].toLong() * it[1].toLong() }
        ui.shell("dd if=/dev/zero of=$onCard/filler bs=1024 count=${(free() - 200_000) / 1024}")
        assertTrue("${free()} bytes are still free", free() < 500_000)
        val large = video("No room $tag", seconds = 12)
        share("https://youtu.be/$large")
        assertEquals("Movies/TanukiDownloader", awaitSaved(MediaKind.VIDEO, large).location)
        ui.scrollTo("The chosen folder had no space left, so new files went to Movies/TanukiDownloader.")
        assertEquals(setOf("filler", saved.displayName), access.names(onCard).toSet())
        access.delete("$onCard/filler")

        try {
            ui.shell("sm unmount ${card.volume}")
            val without = video("Without card $tag")
            share("https://youtu.be/$without")
            assertEquals("Movies/TanukiDownloader", awaitSaved(MediaKind.VIDEO, without).location)
            ui.scrollTo("The chosen folder wasn't available, so new files went to Movies/TanukiDownloader.")
            finishActivities()
            launch()
            ui.scrollTo("On card $tag")
            ui.scrollTo("File missing")
        } finally {
            ui.shell("sm mount ${card.volume}")
        }
        ui.waitFor("the card to be back") { access.card() }
        // The app looks again when it comes back on screen.
        closeScreens()
        launch()
        ui.scrollTo("Save to: SD card/$top")
        ui.scrollTo("On card $tag")
        ui.waitUntilGone("File missing")
    }

    /** "Choose folder" opens Android's picker, and a folder in Movies needs no lasting permission. Without a picker, the app says so. */
    @Test
    fun chooseFolderOpensAndroidsPicker() {
        val path = "/sdcard/Movies/$top"
        made += path
        access.make(path)
        launch()
        openSettings()
        ui.scrollTo("Movies/TanukiDownloader")
        pressChoose()
        if (!access.hasPicker) {
            awaitToast("This phone has no folder picker")
            return
        }
        if (Build.VERSION.SDK_INT == 30) {
            // The picker in Android 11's emulator image ignores simulated taps on folders, also without the app.
            fun inPicker() = ui.root()?.packageName?.contains("documentsui") == true
            ui.waitFor("the picker") { Unit.takeIf { inPicker() } }
            // Back goes up through the folders first.
            repeat(4) { if (inPicker()) ui.pressBack() }
            ui.findLabel("Save folders")
            pick(MediaKind.VIDEO, "primary:Movies/$top")
        } else {
            access.open(top)
            access.allow(top)
        }
        ui.waitFor("the folder to be chosen") { Unit.takeIf { settings.contains("save_folder_video") } }
        // In the settings, or as "Save to" on the main screen.
        scrollToText(Regex("Movies/$top$"))
        assertEquals("Movies/$top", settings.getString("save_folder_video", null))
        assertFalse(settings.contains("save_folder_video_tree"))
        assertEquals(0, context.contentResolver.persistedUriPermissions.size)
    }

    /** Folders under "Downloads" in the picker's menu have numbers instead of paths. The app finds the path, and leaves nothing behind there. */
    @Test
    fun aFolderFromTheDownloadsMenuIsUsedByItsPath() {
        access.assumePicker()
        val path = "/sdcard/Download/$top"
        made += path
        access.make(path)
        launch()
        openSettings()
        ui.scrollTo("Movies/TanukiDownloader")
        pressChoose()
        access.allowFromDownloadsMenu(top)
        ui.scrollTo("Download/$top")
        assertEquals("Download/$top", settings.getString("save_folder_video", null))
        assertFalse(settings.contains("save_folder_video_tree"))
        assertEquals(emptyList<String>(), access.names(path))
        closeSettings()
        val id = video("From menu $tag")
        share("https://youtu.be/$id")
        assertEquals("Download/$top", awaitSaved(MediaKind.VIDEO, id).location)
    }

    /** A .nomedia file hides a folder from MediaStore, so it is used through the picker's access, and the settings say what that means. */
    @Test
    fun aHiddenFolderInMoviesWorksAndIsExplained() {
        access.assumePicker()
        val path = "/sdcard/Movies/$top"
        made += path
        access.make(path)
        ui.shell("touch $path/.nomedia")
        val id = video("Hidden $tag")
        launch()
        choose(MediaKind.VIDEO, "primary:Movies/$top", path)
        openSettings()
        ui.scrollTo("Movies/$top")
        scrollToText(Regex("^Music and gallery apps don't show the files in this folder"))
        closeSettings()
        share("https://youtu.be/$id")
        val saved = awaitFile(MediaKind.VIDEO, id)
        assertEquals("Movies/$top", saved.location)
        ui.scrollTo("Hidden $tag")
        ui.scrollTo("Play")
        assertEquals(setOf(".nomedia", saved.displayName), access.names(path).toSet())
    }

    // ---- folders and files

    /** The last "Choose folder" is the one for videos. */
    private fun pressChoose() {
        val button = ui.waitFor("the button for videos") {
            ui.nodes().filter { it.text?.toString() == "Choose folder" }.mapNotNull { node -> generateSequence(node) { it.parent }.firstOrNull { it.isClickable } }.lastOrNull()
        }
        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    /** Picks a folder in Android's picker and hands the answer to the app, as its button does. */
    private fun pick(kind: MediaKind, id: String) = access.pick(id) { screen, picked ->
        assertEquals(access.tree(id), picked)
        ViewModelProvider(screen)[DownloadViewModel::class.java].chooseFolder(kind, picked)
    }

    /** Makes a folder that only the picker's access can use, and picks it. */
    private fun choose(kind: MediaKind, id: String, path: String): Uri {
        access.make(path)
        val tree = access.tree(id)
        granted += tree
        pick(kind, id)
        ui.waitFor("the folder to be chosen") { Unit.takeIf { settings.getString("save_folder_${kind.name.lowercase()}_tree", null) == tree.toString() } }
        return tree
    }

    private fun video(title: String, seconds: Int = 3) = Fixtures.videoId().also {
        created += MediaKind.VIDEO to it
        server.watchPage(it, title, Fixtures.video(context, work, "video-$it", seconds), height = 360)
    }

    private fun song(title: String, seconds: Int) = Fixtures.videoId().also {
        created += MediaKind.AUDIO to it
        server.watchPage(it, title, Fixtures.song(context, work, "song-$it", seconds))
    }

    private fun awaitFile(kind: MediaKind, id: String): MediaStoreSaver.Saved =
        ui.waitFor("the file of $id", timeoutMs = 180_000) { files.findSaved(kind, id).singleOrNull() }

    /** The file is there a moment before the app has removed its working folder. */
    private fun awaitCleanedUp() {
        ui.waitFor("the working folders to be removed") { Unit.takeIf { workFolders().isEmpty() } }
        assertNothingLeftBehind()
    }

    /** Waits until Android's list for other apps has the file. The app itself can't see it there. */
    private fun awaitListed(kind: String, file: MediaStoreSaver.Saved) {
        ui.waitFor("${file.displayName} in Android's list", timeoutMs = 60_000) {
            Unit.takeIf { file.displayName in ui.shell("content query --uri content://media/external/$kind/media --projection _display_name") }
        }
    }

    /** Puts [file] there without the app knowing that it came from here. */
    private fun put(file: File, tree: Uri) {
        val resolver = context.contentResolver
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val target = checkNotNull(DocumentsContract.createDocument(resolver, parent, "application/octet-stream", file.name))
        resolver.openOutputStream(target)!!.use { output -> file.inputStream().use { it.copyTo(output) } }
        ChosenFolders.listChanged()
    }
}
