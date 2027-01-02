package io.takasoft.tanukidownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveFoldersTest {
    private val tree = "content://com.android.externalstorage.documents/tree/1A2B-3C4D%3AClips"

    private fun read(vararg saved: Pair<String, String>) = SaveFolders.read(mapOf(*saved)::get)

    private fun old(audio: String, video: String, root: String) =
        read("audio_folder" to audio, "video_folder" to video, "video_root" to root).let { it.audio.location to it.video.location }

    /** Versions without a folder picker saved all three values together. Only the old default for videos moves. */
    @Test fun foldersOfOlderVersionsStayExceptTheOldDefaultForVideos() {
        assertEquals(SaveFolders(SaveFolder("Music/TanukiDownloader"), SaveFolder("Movies/TanukiDownloader")), read())
        assertEquals("Music/TanukiDownloader" to "Movies/TanukiDownloader", old("TanukiDownloader", "TanukiDownloader", "DOWNLOAD"))
        assertEquals("Music/Songs" to "Movies/TanukiDownloader", old("Songs", "TanukiDownloader", "DOWNLOAD"))
        assertEquals("Music" to "Download/Clips/New", old("", "Clips/New", "DOWNLOAD"))
        assertEquals("Music/TanukiDownloader" to "Download", old("TanukiDownloader", "", "DOWNLOAD"))
        assertEquals("Music/TanukiDownloader" to "Movies/TanukiDownloader", old("TanukiDownloader", "TanukiDownloader", "MOVIES"))
        assertEquals("Music/TanukiDownloader" to "Movies", old("TanukiDownloader", "", "MOVIES"))
    }

    /** A new choice replaces the old settings of its kind, also when it is the folder that an update would have moved. */
    @Test fun aNewChoiceIsReadBackAndRemovesTheOldOne() {
        val saved = mutableMapOf("audio_folder" to "Songs", "video_folder" to "TanukiDownloader", "video_root" to "DOWNLOAD")
        fun choose(kind: MediaKind, folder: SaveFolder) = SaveFolders.values(kind, folder).forEach { (name, value) ->
            if (value == null) saved.remove(name) else saved[name] = value
        }
        choose(MediaKind.VIDEO, SaveFolder("Download/TanukiDownloader"))
        assertEquals(SaveFolders(SaveFolder("Music/Songs"), SaveFolder("Download/TanukiDownloader")), SaveFolders.read(saved::get))
        choose(MediaKind.VIDEO, SaveFolder("SD_CARD:Clips", tree))
        choose(MediaKind.AUDIO, SaveFolder("Podcasts", tree))
        assertEquals(SaveFolders(SaveFolder("Podcasts", tree), SaveFolder("SD_CARD:Clips", tree)), SaveFolders.read(saved::get))
        for (kind in MediaKind.entries) choose(kind, SaveFolders.default(kind))
        assertEquals(SaveFolders(), SaveFolders.read(saved::get))
        assertEquals(setOf("save_folder_audio", "save_folder_video"), saved.keys)
    }

    @Test fun onlyFoldersThatMediaStoreWritesToNeedNoPermission() {
        for (path in listOf("Music", "Music/Live/2027", "Download/Songs")) assertTrue(path, SaveFolders.isShared(path, MediaKind.AUDIO))
        for (path in listOf("Movies", "Movies/Clips", "Download")) assertTrue(path, SaveFolders.isShared(path, MediaKind.VIDEO))
        for (path in listOf("", "Movies/Songs", "Podcasts", "Musical", "Music/.hidden", "Music/a:b")) assertFalse(path, SaveFolders.isShared(path, MediaKind.AUDIO))
        for (path in listOf("Music/Clips", "DCIM/Clips", "Documents")) assertFalse(path, SaveFolders.isShared(path, MediaKind.VIDEO))
    }

    @Test fun foldersAreNamedInEveryLanguage() {
        fun names(location: String) = FileWords.all.map { it.folder(location) }
        assertEquals(List(3) { "Movies/Clips" }, names(Storage.PHONE.location("Movies/Clips")))
        assertEquals(listOf("SD card/Clips", "SDカード/Clips", "Tarjeta SD/Clips"), names(Storage.SD_CARD.location("Clips")))
        assertEquals(listOf("USB drive", "USBドライブ", "Unidad USB"), names(Storage.USB.location("")))
        assertEquals("Phone storage", FileWords.english.folder(Storage.PHONE.location("")))
        for (storage in Storage.entries) assertEquals(storage, Storage.of(storage.location("Clips")))
    }

    @Test fun storageAndPathAreReadFromAndroidsIds() {
        assertEquals("primary" to "Movies/Clips", ChosenFolders.split("primary:Movies/Clips"))
        assertEquals("1A2B-3C4D" to "", ChosenFolders.split("1A2B-3C4D:"))
    }

    /** Only the app's own unfinished files are deleted at the next start. */
    @Test fun unfinishedFilesAreRecognized() {
        val name = ".tanuki-0f8fad5b-d9cb-469f-a165-70867728950e.part"
        assertTrue(ChosenFolders.UNFINISHED.matches(name))
        for (other in listOf("Clip [aaaaaaaaaaa].mp4", ".tanuki-notes.part", "tanuki-0f8fad5b-d9cb-469f-a165-70867728950e.part", "$name.mp4")) {
            assertFalse(other, ChosenFolders.UNFINISHED.matches(other))
        }
    }

    /** In a chosen folder, the name tells videos and songs apart. Android calls some of them something else. */
    @Test fun videosAndSongsAreToldApartByName() {
        assertEquals(MediaKind.VIDEO, OutputFiles.kindOf("a.mkv", "application/octet-stream"))
        assertEquals(MediaKind.AUDIO, OutputFiles.kindOf("a.m4a", "video/mp4"))
        assertEquals(MediaKind.AUDIO, OutputFiles.kindOf("a.amr", "audio/amr"))
        assertNull(OutputFiles.kindOf("cover.jpg", "image/jpeg"))
    }
}
