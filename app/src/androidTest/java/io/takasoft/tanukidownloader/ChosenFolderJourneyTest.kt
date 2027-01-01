package io.takasoft.tanukidownloader

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Size
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Folders that the user picked anywhere on the phone or on an SD card, with Android's real storage provider. */
@RunWith(AndroidJUnit4::class)
class ChosenFolderJourneyTest : Journey() {
    private val files = SavedFiles(context)
    private val access = FolderAccess(ui, context.packageName, instrumentation.context.packageName)
    private val settings = context.getSharedPreferences("download_settings", Context.MODE_PRIVATE)
    private val tag = Fixtures.tag()
    /** Outside the folders that MediaStore writes to. */
    private val top = "TanukiTest-$tag"
    private val folder = "/sdcard/$top"
    private val granted = mutableSetOf<Uri>()
    private val made = mutableListOf(folder)

    @After
    fun removeFolders() {
        TestHooks.onFolderSaveHalfway = null
        TestHooks.onRewriteStep = null
        finishActivities()
        granted.forEach(access::revoke)
        made.forEach(access::delete)
    }

    /**
     * A video is saved, played, shared, and converted, its song gets a playlist's name, and both are still there after a
     * restart. Android lists the files for music and gallery apps.
     */
    @Test
    fun filesInAChosenFolderWorkLikeAllOthers() {
        access.assumeRoot()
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
            assertEquals("Chosen $tag", video.title)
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
            scrollToText(Regex("^From video · "))
            ui.clickAfterScrolling("Share")
            ui.click("Test player B")
            checkHandedOver(song, "android.intent.action.SEND", SECOND_PLAYER)
            for (file in listOf(video, song)) assertNotNull(SavedPictures.load(context, file.uri, Size(200, 200)))

            // A song gets a playlist's name, and is as it was when that is cut off.
            val before = copyOf(song).readBytes()
            TestHooks.onRewriteStep = { if (it == RewriteStep.HALFWAY) throw IOException("cut off") }
            assertEquals(TagWriter.Result.FAILED, TagWriter(context).addPlaylist(song, PlaylistMembership("Mix $tag", 3), work))
            TestHooks.onRewriteStep = null
            assertArrayEquals(before, copyOf(song).readBytes())
            assertEquals(TagWriter.Result.UPDATED, TagWriter(context).addPlaylist(song, PlaylistMembership("Mix $tag", 3), work))
            assertEquals("Mix $tag #3", groupingOf(song))
        } finally {
            forgetPlayers()
        }

        finishActivities()
        launch()
        scrollToText(Regex("^From video · "))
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
        assertNothingLeftBehind()
    }

    /**
     * A file that another program put there counts as saved. Its tags stay as they are, and it is only replaced with
     * "Overwrite existing files". The new one then belongs to the app.
     */
    @Test
    fun filesOfOthersAreOnlyReplacedOnRequest() {
        access.assumeRoot()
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
        access.assumeRoot()
        launch()
        val tree = choose(MediaKind.VIDEO, "primary:$top", folder)
        fun fallsBack(why: String) {
            val id = video("Saved $why $tag")
            share("https://youtu.be/$id")
            assertEquals(why, "Movies/TanukiDownloader", awaitSaved(MediaKind.VIDEO, id).location)
            ui.scrollTo("Saved $why $tag")
            scrollToText(Regex("^The chosen folder (wasn't available|couldn't be written to), so new files went to Movies/TanukiDownloader\\.$"))
            ui.scrollTo("Play")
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
        val lost = kept.uri
        assertThrows(IOException::class.java) { files.nameOf(lost) }
        assertThrows(RuntimeException::class.java) { context.contentResolver.deleteSaved(lost) }
        assertEquals("the file must still be there", 1, access.names(folder).size)
        fallsBack("without access")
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
        assertNothingLeftBehind()
    }

    /** Two downloads are written at the same time, and a file is replaced while another one has its name. */
    @Test
    fun downloadsAreSavedSideBySide() {
        access.assumeRoot()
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
        assertNothingLeftBehind()
    }

    /** An SD card that is full, taken out, and put back. */
    @Test
    fun anSdCardCanBeFullOrComeAndGo() {
        access.assumeRoot()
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

        val free = ui.shell("su 0 stat -f -c %a:%S $onCard").trim().split(':').let { it[0].toLong() * it[1].toLong() }
        ui.shell("su 0 fallocate -l ${free - 200_000} $onCard/filler")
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
        ui.scrollTo("On card $tag")
        ui.waitUntilGone("File missing")
        ui.scrollTo("Save to: SD card/$top")
    }

    /** "Choose folder" opens Android's picker, and a folder in Movies needs no lasting permission. Without a picker, the app says so. */
    @Test
    fun chooseFolderOpensAndroidsPicker() {
        access.assumeRoot()
        val path = "/sdcard/Movies/$top"
        made += path
        access.make(path)
        launch()
        openSettings()
        ui.scrollTo("Movies/TanukiDownloader")
        val button = ui.waitFor("the button for videos") {
            ui.nodes().filter { it.text?.toString() == "Choose folder" }.mapNotNull { node -> generateSequence(node) { it.parent }.firstOrNull { it.isClickable } }.lastOrNull()
        }
        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        if ("No activity found" in ui.shell("cmd package resolve-activity --brief -a android.intent.action.OPEN_DOCUMENT_TREE")) {
            awaitToast("This phone has no folder picker")
            return
        }
        ui.clickAfterScrolling(top, timeoutMs = 30_000)
        ui.findText(Regex("(?i)^use this folder$")).let { node -> generateSequence(node) { it.parent }.first { it.isClickable }.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        ui.findText(Regex("(?i)^allow$")).let { node -> generateSequence(node) { it.parent }.first { it.isClickable }.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        ui.scrollTo("Movies/$top")
        assertEquals("Movies/$top", settings.getString("save_folder_video", null))
        assertFalse(settings.contains("save_folder_video_tree"))
        assertEquals(0, context.contentResolver.persistedUriPermissions.size)
    }

    // ---- folders and files

    /** Does what the picker's answer does. */
    private fun choose(kind: MediaKind, id: String, path: String): Uri {
        access.make(path)
        val tree = access.tree(id)
        access.grant(tree)
        granted += tree
        instrumentation.runOnMainSync {
            val screen = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single() as ComponentActivity
            ViewModelProvider(screen)[DownloadViewModel::class.java].chooseFolder(kind, tree)
        }
        ui.waitFor("the folder to be chosen") { Unit.takeIf { settings.getString("save_folder_${kind.name.lowercase()}_tree", null) == tree.toString() } }
        return tree
    }

    private fun video(title: String, seconds: Int = 3) = Fixtures.videoId().also {
        created += MediaKind.VIDEO to it
        server.watchPage(it, title, Fixtures.video(context, work, "video-$it", seconds))
    }

    private fun song(title: String, seconds: Int) = Fixtures.videoId().also {
        created += MediaKind.AUDIO to it
        server.watchPage(it, title, Fixtures.song(context, work, "song-$it", seconds))
    }

    private fun awaitFile(kind: MediaKind, id: String): MediaStoreSaver.Saved =
        ui.waitFor("the file of $id", timeoutMs = 180_000) { files.findSaved(kind, id).singleOrNull() }

    /** Waits until Android's list for other apps has the file. The app itself can't see it there. */
    private fun awaitListed(kind: String, file: MediaStoreSaver.Saved) {
        ui.waitFor("${file.displayName} in Android's list", timeoutMs = 60_000) {
            Unit.takeIf { file.displayName in ui.shell("su 0 content query --uri content://media/external/$kind/media --projection _display_name") }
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
