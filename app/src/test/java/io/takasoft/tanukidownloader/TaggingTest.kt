package io.takasoft.tanukidownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TaggingTest {
    @Test fun linesKeepTheNameAndAddTheOneBasedPosition() {
        assertEquals("Road Trip #12", PlaylistGrouping.line(PlaylistMembership("Road Trip", 12)))
        // A name that already ends in " #<digits>" keeps it. Readers strip only the last one.
        val line = PlaylistGrouping.line(PlaylistMembership("Mix #3", 5))!!
        assertEquals("Mix #3 #5", line)
        assertEquals("Mix #3", PlaylistGrouping.nameOf(line))
        assertEquals("「夏のうた」 ベスト #1", PlaylistGrouping.line(PlaylistMembership(" 「夏のうた」 ベスト ", 1)))
    }

    @Test fun lineBreaksAndControlCharactersBecomeSpaces() {
        assertEquals("Late night tunes #2",
            PlaylistGrouping.line(PlaylistMembership("Late\nnight\ttunes\r", 2)))
        assertEquals("A B C #1", PlaylistGrouping.line(PlaylistMembership("A\u2028B\u0085C", 1)))
        assertNull(PlaylistGrouping.line(PlaylistMembership(" \n\t ", 4)))
        assertNull(PlaylistGrouping.tagFor(null))
    }

    @Test fun aSecondPlaylistAddsALineWithoutRepeats() {
        val first = PlaylistGrouping.tagFor(PlaylistMembership("Road Trip", 12))
        val both = PlaylistGrouping.merged(first, PlaylistMembership("夜のドライブ", 3))
        assertEquals("Road Trip #12\n夜のドライブ #3", both)
        // The same playlist again changes nothing, so the file is not rewritten.
        assertSame(both, PlaylistGrouping.merged(both, PlaylistMembership("夜のドライブ", 3)))
        // A new position for the same playlist replaces its line in place.
        assertEquals("Road Trip #4\n夜のドライブ #3", PlaylistGrouping.merged(both, PlaylistMembership("Road Trip", 4)))
        // "Mix #3" and "Mix" are different playlists.
        assertEquals("Mix #3 #5\nMix #1",
            PlaylistGrouping.merged("Mix #3 #5", PlaylistMembership("Mix", 1)))
        assertEquals("A #1", PlaylistGrouping.merged(null, PlaylistMembership("A", 1)))
        assertEquals("A #1", PlaylistGrouping.merged("A #1", PlaylistMembership(" ", 2)))
    }

    @Test fun combinedKeepsOrderAndTheNewestLineForEachName() {
        assertEquals("B #2\nA #9", PlaylistGrouping.combined(listOf("A #1\r\nB #2", null, "", "A #9")))
        assertNull(PlaylistGrouping.combined(listOf(null, "")))
    }

    @Test fun ffmetadataEscapesAndMultiLineValuesAreRead() {
        val text = ";FFMETADATA1\r\n" +
            "title=a\\=b\\;c\\#d\\\\e\n" +
            "GROUPING=Road Trip #12\\\n夜のドライブ #3\n" +
            "artist=First\n" +
            "artist=Second\n" +
            "# comment\n" +
            "[STREAM]\n" +
            "title=stream title\n"
        val tags = FfMetadata.parse(text)
        assertEquals("a=b;c#d\\e", tags["title"])
        assertEquals("Road Trip #12\n夜のドライブ #3", tags["grouping"])
        assertEquals("First", tags["artist"])
        assertEquals(PlaylistGrouping.lines(tags["grouping"]), listOf("Road Trip #12", "夜のドライブ #3"))
    }

    @Test fun commandsPassEveryValueAsItsOwnArgument() {
        val input = File("in.m4a")
        val output = File("out.m4a")
        val edits = TagEdits(title = "-y; rm", artist = "A=B", album = null, grouping = "Mix #3 #5\nB #1")
        val plain = TagCommands.write(input, output, edits)
        assertEquals(listOf("-hide_banner", "-nostdin", "-y", "-i", input.absolutePath, "-map", "0", "-c", "copy",
            "-map_metadata", "0", "-metadata", "title=-y; rm", "-metadata", "artist=A=B",
            "-metadata", "grouping=Mix #3 #5\nB #1", output.absolutePath), plain)

        val cover = File("cover.jpg")
        val withCover = TagCommands.write(input, output, TagEdits(grouping = "A #1"), cover)
        assertEquals(listOf("-hide_banner", "-nostdin", "-y", "-i", input.absolutePath, "-i", cover.absolutePath,
            "-map", "0:a", "-map", "1:v", "-c", "copy", "-map_metadata", "0", "-metadata", "grouping=A #1",
            "-disposition:v:0", "attached_pic", output.absolutePath), withCover)

        assertTrue(TagEdits().isEmpty)
        assertFalse(TagEdits(album = "X").isEmpty)
        assertEquals("ffmetadata", TagCommands.read(input, output).let { it[it.indexOf("-f") + 1] })
    }
}
