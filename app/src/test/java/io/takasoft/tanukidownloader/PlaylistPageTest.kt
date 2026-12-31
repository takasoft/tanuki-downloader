package io.takasoft.tanukidownloader

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** What the playlist page lists, and which songs are checked as the user searches, picks, and changes the format. */
class PlaylistPageTest {
    private val audio = MediaKind.AUDIO
    private val video = MediaKind.VIDEO

    private fun id(index: Int) = "song" + index.toString().padStart(7, '0')
    private fun songs(count: Int) = List(count) { PlaylistEntry("Song ${it + 1}", LinkParser.videoUrl(id(it)), channel = "Channel ${it % 3}") }
    private fun saved(vararg indexes: Int) = indexes.map(::id).toSet()

    private fun parse(vararg entries: Any?, playlist: JSONObject = JSONObject()) =
        Playlist.parse(playlist.put("entries", JSONArray(entries.map { it ?: JSONObject.NULL })).toString())
    private fun entry(index: Int) = JSONObject().put("id", id(index)).put("title", "Song $index")

    // ---- parsing

    @Test fun readsTheDetailsThatAFlatListingHas() {
        val page = parse(
            entry(1).put("duration", 94.0).put("channel", "Sample Artist - Topic").put("uploader", "Other"),
            entry(2).put("duration", 61).put("channel", JSONObject.NULL).put("uploader", "Uploader"),
            playlist = JSONObject().put("title", " Road Trip ").put("id", "PLabc").put("channel", "Sample Channel"),
        )
        assertEquals(listOf("Road Trip", "PLabc", "Sample Channel"), listOf(page.title, page.id, page.channel))
        assertEquals(listOf("Sample Artist", "Uploader"), page.entries.map { it.channel })
        assertEquals(listOf(94L, 61L), page.entries.map { it.durationSeconds })
        assertEquals(155L, page.totalSeconds)
        assertFalse(page.totalIsPartial)
    }

    @Test fun missingAndOddValuesAreLeftOut() {
        val page = parse(
            entry(0),
            entry(1).put("duration", "3:45").put("channel", 7).put("uploader", " "),
            entry(2).put("duration", -5).put("channel", JSONObject()),
            entry(3).put("duration", 1e300).put("title", JSONObject.NULL),
            entry(4).put("duration", 0.4).put("title", "  "),
            null, "text", JSONObject().put("title", "No ID"), JSONObject().put("id", "https://example.com/x"),
            playlist = JSONObject().put("title", 5).put("channel", JSONArray()),
        )
        assertEquals(9, page.entries.size)
        assertTrue(page.entries.all { it.channel == null && it.durationSeconds == null })
        assertEquals(listOf("Item 4", "Item 5", "Item 6", "Item 7", "No ID", "Item 9"), page.entries.mapIndexed { index, it -> it.name(index, FileWords.english) }.drop(3))
        assertEquals(setOf(0, 1, 2, 3, 4), page.selected(audio))
        assertNull(page.title)
        assertNull(page.channel)
        assertNull(page.totalSeconds)
    }

    @Test fun addressesInTheListingAreNeverUsed() {
        val page = parse(entry(1).put("url", "https://evil.example/watch?v=x")
            .put("thumbnails", JSONArray().put(JSONObject().put("url", "https://evil.example/a.jpg"))))
        assertEquals(LinkParser.videoUrl(id(1)), page.entries.single().url)
        assertFalse("evil" in page.toString())
    }

    /** YouTube lists these with an ID, so only the title in brackets and the missing details give them away. */
    @Test fun privateAndDeletedVideosStayListedButCannotBeChosen() {
        val page = parse(entry(0), entry(1).put("title", "[Private video]"), entry(2).put("title", "[Deleted video]"),
            entry(3).put("title", "[Private video]").put("duration", 60).put("channel", "A real upload"))
        assertEquals(4, page.entries.size)
        assertEquals(setOf(0, 3), page.selected(audio))
        val names = FileWords.all.map { words -> page.entries.mapIndexed { index, it -> it.name(index, words) } }
        assertEquals(listOf("Song 0", "[Private video]", "[Deleted video]", "[Private video]"), names[0])
        assertEquals(listOf("Song 0", "[非公開動画]", "[削除された動画]", "[Private video]"), names[1])
        assertEquals(page, page.toggle(1, audio))
        assertEquals(setOf(0, 3), page.toggleShown(audio).toggleShown(audio).selected(audio))
        assertEquals(listOf(1, 4), page.selectedIndexed(audio).map { it.first + 1 })
    }

    @Test fun anAlbumTakesTheChannelThatAllItsSongsShare() {
        fun by(index: Int, channel: String) = entry(index).put("channel", channel)
        val gone = entry(9).put("title", "[Deleted video]")
        assertEquals("Artist", parse(by(1, "Artist - Topic"), by(2, "Artist - Topic"), gone).channel)
        assertNull(parse(by(1, "Artist"), by(2, "Guest")).channel)
        assertNull(parse(by(1, "Artist"), entry(2)).channel)
    }

    // ---- choosing

    @Test fun savedSongsStartUncheckedInTheirOwnFormatOnly() {
        val page = PlaylistSelection(songs(4), savedIds = mapOf(audio to saved(1), video to saved(2, 3)))
        assertEquals(setOf(0, 2, 3), page.selected(audio))
        assertEquals(setOf(0, 1), page.selected(video))
        assertFalse(page.changed(audio))
    }

    /** Checking them would do nothing, so they can't be, and never count as a download. */
    @Test fun savedSongsCanOnlyBeCheckedWithOverwriteOn() {
        val page = PlaylistSelection(songs(3), savedIds = mapOf(audio to saved(0, 2)))
        assertEquals(page, page.toggle(0, audio))
        assertEquals(setOf(1), page.selected(audio))
        assertTrue("the only new song is checked", page.allShownSelected(audio))
        assertEquals(emptySet<Int>(), page.toggleShown(audio).selected(audio))
        val overwrite = page.copy(overwrite = true)
        assertEquals("they still start unchecked", setOf(1), overwrite.selected(audio))
        val checked = overwrite.toggle(0, audio)
        assertEquals(setOf(0, 1), checked.selected(audio))
        // A choice from before doesn't count once overwrite is off.
        assertEquals(setOf(1), checked.copy(overwrite = false).selected(audio))
        assertFalse(checked.copy(overwrite = false).changed(audio))
    }

    @Test fun everySavedSongThatDoesNotDownloadGetsThePlaylistsName() {
        val page = PlaylistSelection(songs(4), savedIds = mapOf(audio to saved(1, 3), video to saved(0)), title = " Road Trip ", overwrite = true)
        fun named(page: PlaylistSelection, kind: MediaKind) = page.namedIndexed(kind).map { it.first }
        assertEquals(listOf(1, 3), named(page, audio))
        assertEquals(listOf(0), named(page, video))
        assertEquals("a checked one gets it with its download", listOf(1), named(page.toggle(3, audio), audio))
        assertEquals("also with nothing to download", listOf(1, 3), named(page.toggle(0, audio).toggle(2, audio), audio))
        assertEquals("a search changes nothing", listOf(1, 3), named(page.copy(query = "Song 1"), audio))
        for (title in listOf(null, " \n")) assertEquals(emptyList<Int>(), named(page.copy(title = title), audio))
    }

    @Test fun changingTheFormatKeepsChoicesMadeByHand() {
        val page = PlaylistSelection(songs(5), savedIds = mapOf(audio to saved(1, 2), video to saved(3)), overwrite = true)
            .toggle(0, audio) // unchecks a new song
            .toggle(1, audio) // checks a saved one
        assertEquals(setOf(1, 3, 4), page.selected(audio))
        // Song 3 is new as a video and song 4 is saved. Songs 1 and 2 stay as the user left them.
        assertEquals(setOf(1, 2, 4), page.selected(video))
        assertEquals(setOf(1, 3, 4), page.selected(audio))
        // A song that finishes downloading while the page is open is unchecked too, unless it was checked by hand.
        assertEquals(setOf(1, 3), page.copy(savedIds = mapOf(audio to saved(1, 2, 4))).selected(audio))
    }

    @Test fun aSearchOnlyFiltersAndHiddenSongsStayChecked() {
        val entries = listOf(
            PlaylistEntry("Morning Tone", LinkParser.videoUrl(id(0)), channel = "Sample Artist"),
            PlaylistEntry("Evening Tone (Live)", LinkParser.videoUrl(id(1)), channel = "Test Band"),
            PlaylistEntry("夜のドライブ", LinkParser.videoUrl(id(2)), customArtist = "ｻﾝﾌﾟﾙ"),
            PlaylistEntry("Live Tone", null),
        )
        val page = PlaylistSelection(entries)
        fun shown(query: String) = page.copy(query = query).shown()
        assertEquals(listOf(0, 1, 2, 3), shown("  "))
        assertEquals(listOf(1, 3), shown("LIVE"))
        assertEquals(listOf(0), shown("sample　ｔｏｎｅ"))
        assertEquals(listOf(2), shown("ドライブ サンプル"))
        assertEquals(emptyList<Int>(), shown("nothing"))

        val live = page.copy(query = "live")
        assertEquals(setOf(0, 1, 2), live.selected(audio))
        assertTrue(live.allShownSelected(audio))
        val cleared = live.toggleShown(audio)
        assertEquals("only the shown song is unchecked", setOf(0, 2), cleared.selected(audio))
        assertEquals(setOf(0, 2), cleared.copy(query = "").selected(audio))
        assertEquals(setOf(0, 1, 2), cleared.toggleShown(audio).selected(audio))
        assertFalse(page.copy(query = "nothing").allShownSelected(audio))
    }

    @Test fun selectAllIncludesSavedSongsAndNewOnlyDropsThemAgain() {
        val page = PlaylistSelection(songs(4), savedIds = mapOf(audio to saved(0, 1), video to saved(3)), overwrite = true)
        val all = page.toggleShown(audio)
        assertEquals(setOf(0, 1, 2, 3), all.selected(audio))
        assertTrue(all.changed(audio))
        assertEquals(emptySet<Int>(), all.toggleShown(audio).selected(audio))
        val new = all.toggle(2, audio).newOnly()
        assertEquals(setOf(2, 3), new.selected(audio))
        assertEquals("it follows the format", setOf(0, 1, 2), new.selected(video))
        assertFalse(new.changed(audio))
        // While searching, only the shown song goes back.
        assertEquals(setOf(1, 2, 3), all.copy(query = "Song 1 Channel 0").newOnly().selected(audio))
    }

    @Test fun leavingOnlyAsksWhenSomethingWouldBeLost() {
        val page = PlaylistSelection(songs(3), savedIds = mapOf(audio to saved(1)))
        assertFalse(page.copy(query = "song").changed(audio))
        assertTrue(page.toggle(0, audio).changed(audio))
        assertFalse(page.toggle(0, audio).toggle(0, audio).changed(audio))
        assertTrue(page.copy(entries = page.entries.map { it.copy(customAlbum = "Album") }).changed(audio))
    }

    @Test fun theSamePlaylistCanHaveOneSongTwice() {
        val song = songs(1).single()
        val page = PlaylistSelection(listOf(song, song)).toggle(0, audio)
        assertEquals(listOf(1 to song), page.selectedIndexed(audio))
    }

    // ---- kept while the app is in the background

    @Test fun thePageComesBackAsItWas() {
        val entries = songs(3) + PlaylistEntry("[Private video]", null) +
            PlaylistEntry("夜 \"quoted\"\n", LinkParser.videoUrl(id(9)), "Title", "Artist", "Album", null, 3_605)
        val playlist = PlaylistSelection(entries, mapOf(0 to false, 4 to true), capped = true, title = "Road: 100%", id = "RDabc",
            channel = "Channel", query = "ドラ", overwrite = true)
        val page = SavedPlaylistPage("https://www.youtube.com/playlist?list=RDabc", LinkSource.SHARED, true, playlist)
        assertEquals(page, SavedPlaylistPage.decode(checkNotNull(page.encode())))
        val plain = page.copy(overwrite = false, playlist = PlaylistSelection(songs(1)))
        assertEquals(plain, SavedPlaylistPage.decode(checkNotNull(plain.encode())))
        assertNull(SavedPlaylistPage.decode("not a page".toByteArray()))
        assertNull(SavedPlaylistPage.decode(ByteArray(0)))
    }

    @Test fun onlyAnEnormousPlaylistIsTooLargeToKeep() {
        val random = Random(1)
        fun page(count: Int) = SavedPlaylistPage("https://www.youtube.com/playlist?list=PL", LinkSource.PASTED, false,
            PlaylistSelection(List(count) {
                val words = List(8) { random.nextInt().toUInt().toString(36) }.joinToString(" ")
                PlaylistEntry(words, LinkParser.videoUrl("s" + it.toString().padStart(10, '0')), channel = words.take(12), durationSeconds = 200L + it % 90)
            }))
        assertTrue(checkNotNull(page(1_000).encode()).size < 100_000)
        assertNull(page(20_000).encode())
    }
}
