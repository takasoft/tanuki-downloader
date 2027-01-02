package io.takasoft.tanukidownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EntryDetailsTest {
    private val waiting = DownloadItem("a", "https://www.youtube.com/watch?v=aaaaaaaaaaa", MediaKind.VIDEO, 1)

    private fun facts(item: DownloadItem) = EntryDetails.facts(item, FileWords.english)

    @Test fun aWaitingItemShowsWhatThePageReported() {
        assertEquals(listOf("Video · Auto"), facts(waiting))
        assertEquals(waiting.url, EntryDetails.title(waiting))
        assertNull(EntryDetails.artist(waiting))
        val known = waiting.copy(kind = MediaKind.AUDIO, pageTitle = "Artist - Song", channel = "Channel", durationMs = 3_725_000)
        assertEquals(listOf("1:02:05", "Audio (M4A)"), facts(known))
        assertEquals("Artist - Song", EntryDetails.title(known))
        assertEquals("Channel", EntryDetails.artist(known))
        assertEquals("Mine", EntryDetails.title(known.copy(title = "Mine")))
    }

    @Test fun aPlaylistShowsItsCountAndTotals() {
        val playlist = waiting.copy(kind = MediaKind.AUDIO, itemCount = 3, title = "Mix #3", channel = "Channel")
        assertEquals(listOf("3 items", "Audio (M4A)"), facts(playlist))
        assertEquals(listOf("3 items", "0:09", "150 B", "Audio (M4A)"), facts(playlist.copy(durationMs = 9_100, sizeBytes = 150)))
        assertNull(EntryDetails.artist(playlist))
    }

    /** Entries from the first release don't know how they were added. */
    @Test fun everyEntrySaysWhichSiteItIsFrom() {
        fun origin(item: DownloadItem) = EntryDetails.origin(item, FileWords.english)
        for (source in listOf(null, LinkSource.SHARED, LinkSource.PASTED, LinkSource.SEARCH)) assertEquals(listOf("youtube.com"), origin(waiting.copy(source = source)))
        assertEquals(listOf("youtube.com", "From video"), origin(waiting.copy(source = LinkSource.CONVERTED)))
        assertEquals(listOf("youtube.com"), origin(waiting.copy(url = "https://music.youtube.com/playlist?list=PL1", itemCount = 3)))
        assertEquals(listOf("videos.example"), origin(waiting.copy(url = "https://www.videos.example/a")))
    }

    @Test fun resolutionsUseTheNameYouTubeGivesThem() {
        val names = mapOf("640 × 360" to "360p", "854 × 480" to "480p", "426 × 240" to "240p", "1920 × 1080" to "1080p",
            "1920 × 800" to "1080p", "1440 × 1080" to "1080p", "1080 × 1920" to "1080p", "unknown" to "unknown")
        for ((size, name) in names) assertEquals(size, name, EntryDetails.resolutionLabel(size))
    }

    @Test fun totalSizesAreReadFromProgressLines() {
        assertEquals(5_452_595L to false, EntryDetails.totalSize("[download]  45.3% of    5.20MiB at  1.00MiB/s ETA 00:02"))
        assertEquals(1_536L to true, EntryDetails.totalSize("[download]   0.1% of ~   1.50KiB at Unknown B/s ETA Unknown (frag 0/3)"))
        assertNull(EntryDetails.totalSize("[download]   1.00MiB at  500.00KiB/s (00:00:02)"))
        assertNull(EntryDetails.totalSize("[ExtractAudio] Destination: 50% of 3 songs.m4a"))
    }
}
