package io.takasoft.tanukidownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** What a song made from a saved video is called, and when that is offered. */
class AudioConversionTest {
    private val source = DownloadSource("https://www.youtube.com/watch?v=aaaaaaaaaaa", null)

    private fun edits(title: String, artist: String? = "Some Channel", file: String = title, album: String? = null,
                      source: DownloadSource = this.source) = SongNames.edits(
        listOfNotNull("title" to title, artist?.let { "artist" to it }, album?.let { "album" to it }).toMap(),
        "$file [aaaaaaaaaaa].mp4", source, grouping = null)

    @Test fun aPageTitleIsSplitLikeAnAudioDownload() {
        assertEquals(TagEdits("Song", "Artist"), edits("Artist - Song (Official Music Video)"))
        assertEquals(TagEdits("曲名", "歌手"), edits("歌手 – 曲名"))
        assertEquals(TagEdits(), edits("Just a title"))
        assertEquals(TagEdits(), edits("Well-known words"))
        assertEquals(TagEdits(artist = "Artist"), edits("Song", artist = "Artist - Topic"))
        // File names have other characters in place of some, and are cut when the title is long.
        assertEquals(TagEdits("What? Why: A/B", "AC/DC"), edits("AC/DC - What? Why: A/B", file = "AC⧸DC - What？ Why： A⧸B"))
        assertEquals(TagEdits("A long name", "Artist"), edits("Artist - A long name", file = "Artist - A lo"))
    }

    @Test fun aSongTitleThatYouTubeKnowsIsNotSplit() {
        // Taken for a page title, this would become the song "Remastered 2009" by "Song".
        assertEquals(TagEdits(), edits("Song - Remastered 2009", artist = "Artist", album = "Album"))
        assertEquals(TagEdits(), edits("Song - Live", artist = "Artist", file = "Artist at the big hall"))
    }

    @Test fun theUsersOwnTagsAlwaysWin() {
        assertEquals(TagEdits("Mine - Really", null, null), edits("Mine - Really", source = source.copy(title = "Mine - Really")))
        assertEquals(TagEdits("Song", "Me", "My Album"),
            edits("Artist - Song", album = "My Album", source = source.copy(artist = "Me", album = "My Album")))
    }

    @Test fun playlistsAreReadBackFromTheTag() {
        assertEquals(listOf(PlaylistMembership("Mix #3", 5), PlaylistMembership("ドライブ", 12)),
            PlaylistGrouping.memberships("Mix #3 #5\nnot a playlist\nドライブ #12\nToo big #99999999999\nZero #0"))
        assertEquals(emptyList<PlaylistMembership>(), PlaylistGrouping.memberships(null))
    }

    @Test fun ffprobesAnswerIsUnderstood() {
        val facts = ConvertCommands.facts("""{"programs":[],"streams":[{"codec_name":"h264","codec_type":"video"},
            {"codec_name":"opus","codec_type":"audio"},{"codec_name":"aac","codec_type":"audio"}],
            "format":{"duration":"12.500000","tags":{"title":"A \"quoted\" title","Grouping":"One #1\nTwo #2"}}}""")
        assertEquals(AudioConverter.Facts("opus", 12_500, mapOf("title" to "A \"quoted\" title", "grouping" to "One #1\nTwo #2")), facts)
        assertEquals(AudioConverter.Facts(null, null, emptyMap()),
            ConvertCommands.facts("""{"streams":[{"codec_name":"h264","codec_type":"video"}],"format":{}}"""))
    }

    @Test fun theSongKeepsTheVideosNameAndId() {
        assertEquals("A.B [aaaaaaaaaaa].m4a", ConvertCommands.songName("A.B [aaaaaaaaaaa].mp4"))
        assertEquals("Live (2) [aaaaaaaaaaa].m4a", ConvertCommands.songName("Live (2) [aaaaaaaaaaa] (1).mp4"))
        val command = ConvertCommands.extract(File("in.mp4"), File("out.m4a"), copy = true)
        assertEquals("copy", command[command.indexOf("-c:a") + 1])
    }

    @Test fun aFullPhoneIsToldApartFromOtherFailures() {
        for (raw in listOf("av_interleaved_write_frame(): No space left on device", "write failed: ENOSPC (No space left on device)")) {
            val failure = ConversionFailure.of(raw, FailedStep.SAVE)
            assertTrue(failure.outOfSpace)
            assertEquals(Problem.NO_SPACE, failure.problem)
        }
        assertTrue(ConversionFailure.of("FFprobe's answer could not be read", FailedStep.CONVERT, free = 0).outOfSpace)
        // FFmpeg's output has the video's title in it, which must not be taken for a reason.
        val other = ConversionFailure.of("Error opening input: Private video about DRM [aaaaaaaaaaa].mp4", FailedStep.CONVERT)
        assertFalse(other.outOfSpace)
        assertTrue(FileWords.english.text(other.problem).startsWith("This video could not be converted."))
    }

    @Test fun onlySavedVideosAreOffered() {
        val options = DownloadOptions(MediaKind.VIDEO, VideoQuality.AUTO, false, SaveFolder("Download/TanukiDownloader"))
        val video = DownloadItem("a", source.url, MediaKind.VIDEO, 1, phase = Phase.Done,
            request = DownloadRequest(listOf(source), options))
        assertFalse("nothing was saved", video.canConvert)
        val playlist = video.copy(itemCount = 3, savedCount = 1)
        assertTrue(playlist.canConvert)
        assertFalse(playlist.copy(savedCount = 0, failedCount = 3).canConvert)
        assertFalse(playlist.copy(phase = Phase.Downloading).canConvert)
        assertFalse(playlist.copy(kind = MediaKind.AUDIO).canConvert)
    }
}
