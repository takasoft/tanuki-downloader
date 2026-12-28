package io.takasoft.tanukidownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinkPreviewTest {
    @Test fun oembedGivesTheQuickTitleChannelAndThumbnail() {
        val details = LinkPreviews.fromOembed(
            """{"title":"Song","author_name":"Channel","thumbnail_url":"https://i.ytimg.com/vi/abc/hqdefault.jpg","type":"video"}""",
        )
        assertEquals("Song", details.title)
        assertEquals("Channel", details.channel)
        assertEquals("https://i.ytimg.com/vi/abc/hqdefault.jpg", details.thumbnailUrl)
        assertNull(details.description)
    }

    @Test fun ytDlpGivesLengthDateAndDescription() {
        val details = LinkPreviews.fromYtDlp(
            """{"title":"Full title","channel":null,"uploader":"Uploader","duration":185.4,""" +
                """"upload_date":"20260131","description":"Line one\nLine two","thumbnail":"https://example/t.jpg"}""",
        )
        assertEquals("Full title", details.title)
        assertEquals("Uploader", details.channel)
        assertEquals(185L, details.durationSeconds)
        assertEquals("2026-01-31", details.uploadDate)
        assertEquals("Line one\nLine two", details.description)
    }

    @Test fun missingOrOddFieldsStayUnknown() {
        val details = LinkPreviews.fromYtDlp("""{"title":"  ","duration":0,"upload_date":"NA","description":""}""")
        assertNull(details.title)
        assertNull(details.durationSeconds)
        assertNull(details.uploadDate)
        assertNull(details.description)
    }

    @Test fun ytDlpDetailsReplaceOembedTextButKeepTheShownThumbnail() {
        val start = LinkPreview("https://www.youtube.com/watch?v=abc", "abc", thumbnailUrl = "https://i.ytimg.com/vi/abc/hqdefault.jpg")
        val quick = LinkPreviews.merge(start, PreviewDetails(title = "Quick", channel = "Chan", thumbnailUrl = "other"), preferNew = false)
        assertEquals("Quick", quick.title)
        assertEquals("https://i.ytimg.com/vi/abc/hqdefault.jpg", quick.thumbnailUrl)
        val full = LinkPreviews.merge(quick, PreviewDetails(title = "Full", durationSeconds = 60), preferNew = true)
        assertEquals("Full", full.title)
        assertEquals("Chan", full.channel)
        assertEquals(60L, full.durationSeconds)
        // A late oEmbed answer never overwrites what yt-dlp already found.
        val late = LinkPreviews.merge(full, PreviewDetails(title = "Quick"), preferNew = false)
        assertEquals("Full", late.title)
    }

    @Test fun previewAddressesUseTheTestBaseWhenSet() {
        assertEquals("https://www.youtube.com/oembed?format=json&url=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3Dabc",
            LinkPreviews.oembedUrl("https://www.youtube.com/watch?v=abc"))
        assertEquals("http://127.0.0.1:1/vi/abc/hqdefault.jpg", LinkPreviews.thumbnailUrl("abc", "http://127.0.0.1:1"))
    }

    @Test fun durationsReadLikeYouTube() {
        assertEquals("0:05", LinkPreviews.duration(5))
        assertEquals("3:05", LinkPreviews.duration(185))
        assertEquals("1:02:03", LinkPreviews.duration(3723))
    }
}
