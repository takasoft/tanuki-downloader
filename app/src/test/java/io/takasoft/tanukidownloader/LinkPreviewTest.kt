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

    @Test fun onlyKnownSitesAreAskedForAQuickLook() {
        fun address(link: String) = LinkPreviews.oembedUrl(link)?.substringBefore("?")
        for (link in listOf("https://vimeo.com/1", "http://www.vimeo.com/1", "https://player.vimeo.com/video/1", "https://VIMEO.com:443/1")) {
            assertEquals(link, "https://vimeo.com/api/oembed.json", address(link))
        }
        for (link in listOf("https://soundcloud.com/a/b", "https://m.soundcloud.com/a/b", "https://on.soundcloud.com/a")) {
            assertEquals(link, "https://soundcloud.com/oembed", address(link))
        }
        for (link in listOf("https://www.dailymotion.com/video/a", "https://dai.ly/a")) {
            assertEquals(link, "https://www.dailymotion.com/services/oembed", address(link))
        }
        assertEquals("https://api.streamable.com/oembed.json", address("https://streamable.com/a"))
        assertEquals("https://www.ted.com/services/v1/oembed.json", address("https://embed.ted.com/talks/a"))
        for (link in listOf("https://notvimeo.com/1", "https://vimeo.com.example/1", "https://videos.example/vimeo.com/1", "https://videos.example/?u=https://vimeo.com/1",
            "https://a${"-".repeat(31)}vimeo.com/1", "https://united.com/1", "https://vimeo.com@videos.example/1")) assertNull(link, address(link))
        // The whole link goes along as one value.
        assertEquals("https://vimeo.com/api/oembed.json?format=json&url=https%3A%2F%2Fvimeo.com%2F1%2Fab%3Fa%3D1%26b%3D2", LinkPreviews.oembedUrl("https://vimeo.com/1/ab?a=1&b=2"))
        assertEquals("http://127.0.0.1:1/oembed/vimeo.com?format=json&url=https%3A%2F%2Fvimeo.com%2F1", LinkPreviews.oembedUrl("https://vimeo.com/1", "http://127.0.0.1:1"))
    }

    @Test fun anotherSitesQuickLookIsCheckedLikeItsPages() {
        val whole = LinkPreviews.fromSiteOembed("""{"title":"Clip","author_name":"Maker","thumbnail_url":"https://img.example/a.jpg"}""")
        assertEquals(PreviewDetails("Clip", "Maker", "https://img.example/a.jpg"), whole)
        // Some answers have only a part, and yt-dlp adds the rest.
        val part = LinkPreviews.fromSiteOembed("""{"title":"","author_name":null,"thumbnail_url":"//img.example/a.jpg"}""")
        assertEquals(PreviewDetails(), part)
        assertNull(LinkPreviews.fromSiteOembed("""{"thumbnail_url":"http://img.example/a.jpg"}""").thumbnailUrl)
        assertEquals(300, LinkPreviews.fromSiteOembed("""{"title":"${"x".repeat(5_000)}"}""").title!!.length)
        val start = LinkPreview("https://vimeo.com/1", "vimeo.com 0123456789", site = "vimeo.com")
        val full = LinkPreviews.merge(LinkPreviews.merge(start, part, preferNew = false), PreviewDetails("Full", thumbnailUrl = "https://img.example/b.jpg"), preferNew = true)
        assertEquals("Full" to "https://img.example/b.jpg", full.title to full.thumbnailUrl)
    }

    @Test fun aPictureThatFailsIsReplacedByTheOtherOne() {
        val start = LinkPreview("https://vimeo.com/1", "vimeo.com 0123456789", thumbnailUrl = "quick", site = "vimeo.com")
        val other = PreviewDetails(thumbnailUrl = "full")
        val both = LinkPreviews.merge(start, other, preferNew = true)
        assertEquals("the one on screen stays", "quick", both.thumbnailUrl)
        // Whether the picture fails before or after yt-dlp has answered.
        assertEquals("full", LinkPreviews.thumbnailFailed(both, "quick").thumbnailUrl)
        assertEquals("full", LinkPreviews.merge(LinkPreviews.thumbnailFailed(start, "quick"), other, preferNew = true).thumbnailUrl)
        // Both failed, or the news is about an older picture.
        val last = LinkPreviews.thumbnailFailed(both, "quick")
        assertEquals("full", LinkPreviews.thumbnailFailed(last, "full").thumbnailUrl)
        assertEquals(both, LinkPreviews.thumbnailFailed(both, "older"))
        assertNull("the same address isn't tried twice", LinkPreviews.merge(start, PreviewDetails(thumbnailUrl = "quick"), preferNew = true).backupThumbnailUrl)
    }

    @Test fun durationsReadLikeYouTube() {
        assertEquals("0:05", LinkPreviews.duration(5))
        assertEquals("3:05", LinkPreviews.duration(185))
        assertEquals("1:02:03", LinkPreviews.duration(3723))
    }
}
