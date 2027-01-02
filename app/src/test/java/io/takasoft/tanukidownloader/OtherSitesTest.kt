package io.takasoft.tanukidownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.net.SocketTimeoutException

/** Links to other sites than YouTube. */
class OtherSitesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val link = "https://videos.example/clips/holiday.mp4?token=S3CRET"

    private fun valid(text: String) = (LinkParser.parse(text) as LinkResult.Valid).url
    private fun problem(text: String) = (LinkParser.parse(text) as LinkResult.Invalid).reason
    private fun id(link: String) = checkNotNull(LinkParser.itemId(link))

    @Test fun httpAndHttpsLinksToAnySiteAreAccepted() {
        assertEquals(link, valid("Look: $link."))
        assertEquals("http://videos.example:8080/a", valid("HTTP://Videos.Example:8080/a"))
        // Java's own check refuses these.
        assertEquals("https://my_site.example/a[1]/b", valid("https://my_site.example/a[1]/b"))
        assertEquals("https://videos.example/Clip_(2019)", valid("(see https://videos.example/Clip_(2019))"))
        assertEquals("https://videos.example/#/clip/7", valid("https://videos.example/#/clip/7"))
    }

    @Test fun otherSchemesAndWordsAreNotLinks() {
        for (text in listOf("ftp://videos.example/a.mp4", "file:///sdcard/a.mp4", "content://media/1", "javascript:alert(1)", "videos.example/a", "ytsearch:cats")) {
            assertEquals(text, Problem.NO_LINK, problem(text))
            assertEquals(text, LinkInput.Action.SEARCH, LinkInput.action(text))
        }
    }

    @Test fun aLinkWithoutHttpsIsTakenWhenItIsAllThereIs() {
        for (bare in listOf("vimeo.com/76979871", "www.tiktok.com/@name/video/1", "soundcloud.com/artist/track", "Vimeo.com/1", "videos.example.com:8080/a",
            "videos.example.com/?v=1", "videos.example.com?v=1", "www.bbc.co.uk/a", "framatube.org/w/a", "my-site.tube/a", "notyoutube.com/a",
            "web.archive.org/web/2020/https://youtu.be/aaaaaaaaaaa")) {
            assertEquals(bare, id("https://$bare"), id(valid(bare)))
            assertTrue(bare, valid(" $bare\n").startsWith("https://"))
            assertEquals(bare, LinkInput.Action.DOWNLOAD, LinkInput.action(bare))
            assertTrue(bare, LinkInput.pastedLink("", bare))
            val typed = bare.indices.map { bare.substring(0, it + 1) }
            assertTrue(bare, typed.zipWithNext().none { (before, after) -> LinkInput.pastedLink(before, after) })
        }
        assertEquals("http://vimeo.com/1", valid("http://vimeo.com/1"))
        assertEquals("the same page", id(valid("vimeo.com/1")), id("http://www.vimeo.com/1"))
        assertEquals(Problem.LINK_WITH_LOGIN, problem("me:word@videos.example.com/a"))
        assertEquals(LinkParser.videoUrl("aaaaaaaaaaa"), valid("youtube.com/watch?v=aaaaaaaaaaa"))
    }

    @Test fun wordsWithDotsAndSlashesAreStillSearched() {
        for (words in listOf("vimeo.com", "vimeo.com/", "node.js", "node.js/express", "Mr.Children", "Mr.Children/HANABI", "Mr.Mr/Kyrie", "will.i.am", "AC/DC",
            "9.5/10", "and/or", "M.I.A/Paper", "vimeo.com/1 piano", "piano vimeo.com/1", "watch\nvimeo.com/1", "vimeo.com/1 vimeo.com/2", "vimeo.com/あ")) {
            assertEquals(words, Problem.NO_LINK, problem(words))
            assertEquals(words, LinkInput.Action.SEARCH, LinkInput.action(words))
            assertFalse(words, LinkInput.pastedLink("", words))
        }
        assertFalse("pasted after a word", LinkInput.pastedLink("piano ", "piano vimeo.com/1"))
        assertEquals("only the whole link counts there", listOf("https://youtu.be/aaaaaaaaaaa"),
            LinkParser.links("More on vimeo.com/me\nvimeo.com/1\nhttps://youtu.be/aaaaaaaaaaa"))
    }

    @Test fun oneLinkPerLineNeedsNoHttpsEither() {
        assertEquals(listOf("https://vimeo.com/1", "http://videos.example/a", "https://youtu.be/aaaaaaaaaaa"),
            LinkParser.links("vimeo.com/1\r\n\n http://videos.example/a\nyoutu.be/aaaaaaaaaaa\n"))
        assertTrue(LinkInput.pastedLink("vimeo.com/1\n", "vimeo.com/1\nvimeo.com/2"))
        assertTrue(LinkInput.pastedLink("vimeo.com/holiday", "vimeo.com/evening", LinkInput.Before(0, 17)))
    }

    @Test fun aReportHidesALinkWithoutHttps() {
        for (box in listOf("videos.example.com/S3CRET", "me:S3CRET@videos.example.com/a")) {
            val report = ErrorMessages.report("Failed", null, box, null, null, "1", null, null)
            assertTrue(report, "Link: https://videos.example.com/[link removed]" in report && "S3CRET" !in report)
        }
    }

    @Test fun linksThatSignInOrHaveNoSiteAreRefused() {
        assertEquals(Problem.LINK_WITH_LOGIN, problem("https://me:word@videos.example/a"))
        assertEquals(Problem.LINK_WITH_LOGIN, problem("https://youtube.com@videos.example/a"))
        assertEquals(Problem.NO_HOST, problem("https:///a"))
    }

    @Test fun youTubesOtherPagesAreNotAnotherSite() {
        for (page in listOf("https://consent.youtube.com/m?continue=x", "https://www.youtube-nocookie.com/embed/aaaaaaaaaaa", "https://www.youtube.com/@channel")) {
            assertEquals(page, Problem.NO_VIDEO, problem(page))
            assertNull(page, LinkParser.itemId(page))
        }
        assertNull(LinkParser.site("https://youtu.be/aaaaaaaaaaa"))
        assertEquals("notyoutube.com", LinkParser.site("https://notyoutube.com/watch?v=aaaaaaaaaaa"))
        assertNull("only the real site has YouTube IDs", LinkParser.videoId("https://notyoutube.com/watch?v=aaaaaaaaaaa"))
    }

    @Test fun twoSitesNeverShareAnId() {
        val ids = listOf("https://www.youtube.com/watch?v=aaaaaaaaaaa", "https://one.example/aaaaaaaaaaa", "https://two.example/aaaaaaaaaaa",
            "https://one.example:8080/aaaaaaaaaaa", "https://one.example/other/aaaaaaaaaaa", "https://one.example/aaaaaaaaaaa?v=2").map(::id)
        assertEquals(ids.size, ids.toSet().size)
        assertEquals("aaaaaaaaaaa", ids.first())
        assertTrue(ids[1], Regex("one\\.example [0-9a-f]{10}").matches(ids[1]))
    }

    @Test fun theShownSiteIsTheNameThatPeopleKnow() {
        for ((link, name) in mapOf(
            "https://www.youtube.com/watch?v=aaaaaaaaaaa" to "youtube.com",
            "https://youtu.be/aaaaaaaaaaa" to "youtube.com",
            "https://music.youtube.com/playlist?list=PL1" to "youtube.com",
            // A playlist's entry keeps the text of the link box.
            "My list: music.youtube.com/playlist?list=PL1, nice" to "youtube.com",
            "https://www.videos.example/a" to "videos.example",
            "http://m.videos.example:8080/a?b=https://youtu.be/c" to "videos.example",
            "https://Mobile.Videos.Example/a" to "videos.example",
            "https://vm.tiktok.com/a/" to "tiktok.com",
            "https://vt.tiktok.com/a/" to "tiktok.com",
            "https://www.tiktok.com/@a/video/1" to "tiktok.com",
            // Nothing else is cut off, so it is always clear whose site it is.
            "https://commons.videos.example/a" to "commons.videos.example",
            "https://vm.videos.example/a" to "vm.videos.example",
            "https://m.example/a" to "m.example",
            "https://notyoutube.com/a" to "notyoutube.com",
            "https://www.youtube.com.videos.example/a" to "youtube.com.videos.example",
            "http://127.0.0.1:8080/a" to "127.0.0.1",
            "https://${"long-name.".repeat(8)}example/a" to "…" + ("long-name.".repeat(8) + "example").takeLast(40),
        )) assertEquals(link, name, LinkParser.shownSite(link))
        assertNull(LinkParser.shownSite("no link"))
        // File names keep the site as it is in the link.
        assertEquals("m.videos.example", LinkParser.site("https://m.videos.example/a"))
    }

    @Test fun linksToTheSamePageShareTheirId() {
        val first = id("https://videos.example/clip?id=7")
        for (same in listOf("http://www.videos.example/clip/?id=7", "https://VIDEOS.example:443/clip?utm_source=app&id=7&fbclid=x", "https://videos.example/clip?id=7#t=30")) {
            assertEquals(same, first, id(same))
        }
        assertNotEquals(first, id("https://videos.example/clip?id=8"))
        assertNotEquals(id("https://videos.example/#/clip/7"), id("https://videos.example/#/clip/8"))
        // The link itself stays whole, because a site may need every part.
        assertEquals("https://videos.example/clip?utm_source=app", valid("https://videos.example/clip?utm_source=app"))
    }

    @Test fun savedFilesAreFoundByTheirId() {
        for (address in listOf(link, "http://127.0.0.1:8080/x", "http://[::1]/x", "https://${"long-name.".repeat(20)}example/x")) {
            val id = id(address)
            assertEquals(id, OutputFiles.videoIdFromName("Holiday [2019] [$id].mp4"))
            assertEquals(id, OutputFiles.videoIdFromName("Holiday [$id] (2).webm"))
            assertEquals("My trip [$id].mp4", DownloadNames.renamedFile("Holiday [$id].mp4", "My trip"))
            assertEquals("Holiday [$id].m4a", ConvertCommands.songName("Holiday [$id] (1).mp4"))
            assertTrue(id, id.length <= 51 && "S3CRET" !in id)
        }
        assertEquals("aaaaaaaaaaa", OutputFiles.videoIdFromName("Older file [aaaaaaaaaaa].mp4"))
    }

    @Test fun aBatchTakesAnySiteAndKeepsSitesApart() {
        val one = "https://one.example/aaaaaaaaaaa"
        val plan = DownloadBatch.plan("$one https://two.example/aaaaaaaaaaa https://youtu.be/aaaaaaaaaaa $one#t=5", alreadyQueued = setOf(id("https://two.example/aaaaaaaaaaa")))
        assertEquals(listOf(one, LinkParser.videoUrl("aaaaaaaaaaa")), plan.urls)
        assertEquals(listOf(Problem.ALREADY_QUEUED, Problem.REPEATED_LINK), plan.skipped.map { it.reason })
    }

    @Test fun optionsTakeOneFinishedVideoAndLeaveYouTubesAlone() {
        for (kind in MediaKind.entries) {
            val youTube = YtDlpOptions.build(kind, tmp.root).toMap()
            assertTrue(youTube.getValue("-o")!!.endsWith("%(title).120B [%(id)s].%(ext)s"))
            assertFalse("--playlist-end" in youTube)
            val other = YtDlpOptions.build(kind, tmp.root, itemId = id(link)).toMap()
            assertTrue(other.getValue("-o")!!.endsWith("%(title).120B [${id(link)}].%(ext)s"))
            assertEquals("2", other["--playlist-end"])
            assertTrue("--no-playlist" in other)
        }
        assertTrue("height<=?480" in YtDlpOptions.build(MediaKind.VIDEO, tmp.root, VideoQuality.P480, id(link)).toMap()["-f"]!!)
    }

    @Test fun skippedVideosSayWhy() {
        fun skipped(line: String) = OutputLog().apply { add(line) }.skipped
        assertEquals(Problem.SEVERAL_VIDEOS, skipped("[download] Two clips does not pass filter (n_entries<?2), skipping .."))
        assertEquals(Problem.LIVE, skipped("[download] News does not pass filter (!is_live), skipping .."))
        assertNull(skipped("[download]  10.0% of 5.00MiB at 1.00MiB/s ETA 00:04"))
    }

    @Test fun detailsComeFromOneVideoOrSayWhatIsWrong() {
        val one = LinkPreviews.fromSite("""{"title":"Clip","ext":"mp4","duration":61,"uploader":"Maker","thumbnail":"https://img.example/a.jpg"}""")
        assertEquals(PreviewDetails("Clip", "Maker", "https://img.example/a.jpg", 61, extension = "mp4"), one)
        assertEquals("Clip", LinkPreviews.fromSite("""{"_type":"playlist","entries":[{"title":"Clip"}]}""").title)
        fun problem(json: String) = LinkPreviews.fromSite(json).problem
        assertEquals(Problem.SEVERAL_VIDEOS, problem("""{"_type":"playlist","title":"Feed","entries":[{"title":"A"},{"title":"B"}]}"""))
        assertEquals(Problem.NO_VIDEO_ON_PAGE, problem("""{"_type":"playlist","entries":[]}"""))
        assertEquals(Problem.LIVE, problem("""{"title":"News","ext":"mp4","is_live":true}"""))
        assertEquals(Problem.NO_VIDEO_ON_PAGE, problem("""{"title":"Paper","ext":"unknown_video"}"""))
        assertEquals(300, LinkPreviews.fromSite("""{"title":"${"x".repeat(5_000)}"}""").title!!.length)
    }

    @Test fun picturesOnlyLoadOverHttps() {
        fun picture(address: String) = LinkPreviews.fromSite("""{"thumbnail":"$address"}""").thumbnailUrl
        assertEquals("https://img.example/a.jpg", picture("https://img.example/a.jpg"))
        for (bad in listOf("http://img.example/a.jpg", "file:///data/a.jpg", "content://media/1", "//img.example/a.jpg")) assertNull(bad, picture(bad))
    }

    @Test fun aPictureThatNeverEndsIsGivenUp() {
        val slow = object : java.io.InputStream() {
            override fun read() = 1
            override fun read(bytes: ByteArray, from: Int, count: Int): Int { Thread.sleep(5); return 1 }
        }
        assertTrue(runCatching { slow.readUpTo(1_000_000, maxMs = 50) }.exceptionOrNull() is SocketTimeoutException)
        assertEquals(3, ByteArrayInputStream(ByteArray(3)).readUpTo(10, maxMs = 50).size)
    }

    @Test fun onlyMediaCanBeSaved() {
        assertNull(OutputFiles.problemWith("WebM", MediaKind.VIDEO))
        assertNull(OutputFiles.problemWith("mp3", MediaKind.AUDIO))
        assertEquals(Problem.FORMAT, OutputFiles.problemWith("mp3", MediaKind.VIDEO))
        for (kind in MediaKind.entries) for (other in listOf("unknown_video", "png", "pdf", "")) assertEquals(Problem.NO_VIDEO_ON_PAGE, OutputFiles.problemWith(other, kind))
    }

    @Test fun anUnknownSizeShowsWhatHasArrived() {
        val line = "[download]   12.00MiB at    1.00MiB/s (00:00:12)"
        assertEquals(12L shl 20, EntryDetails.receivedSize(line))
        assertNull(EntryDetails.receivedSize("[download]  45.3% of    5.20MiB at  1.00MiB/s ETA 00:02"))
        val item = DownloadItem("a", link, MediaKind.AUDIO, 1, phase = Phase.Downloading, transfer = Transfer.of(line, -1))
        assertEquals(listOf("Downloading · 12582912 B so far", "ダウンロード中 · これまでに12582912 B", "Descargando · 12582912 B hasta ahora"),
            FileWords.all.map { EntryDetails.status(item, it) })
    }

    @Test fun titlesFromOtherSitesAreNotSplit() {
        val tags = mapOf("title" to "My clip - Videos Example")
        assertNull(SongNames.edits(tags, "My clip - Videos Example [${id(link)}].mp4", DownloadSource(link, null), null).artist)
        assertEquals("My clip", SongNames.edits(tags, "My clip - Videos Example [aaaaaaaaaaa].mp4", DownloadSource(LinkParser.videoUrl("aaaaaaaaaaa"), null), null).artist)
    }

    // ---- errors

    private fun describe(raw: String, link: String = this.link) = ErrorMessages.describe(raw, FailedStep.INFO, link = link)

    @Test fun errorsOfOtherSitesAreRecognized() {
        for ((raw, problem) in mapOf(
            "ERROR: Unsupported URL: $link" to Problem.NO_VIDEO_ON_PAGE,
            "ERROR: [generic] holiday: No video formats found!; please report this issue on  https://github.com/yt-dlp/yt-dlp/issues" to Problem.NO_VIDEO_ON_PAGE,
            "ERROR: [Site] 7: This video is only available for registered users. Use --cookies-from-browser or --cookies for the authentication" to Problem.NEEDS_ACCOUNT,
            "ERROR: [vid] 7: This video is protected by a password, use the --video-password option" to Problem.NEEDS_ACCOUNT,
            "ERROR: [generic] Unable to download webpage: HTTP Error 401: Unauthorized" to Problem.NEEDS_ACCOUNT,
            "ERROR: [generic] Unable to download webpage: HTTP Error 404: Not Found" to Problem.UNAVAILABLE,
            "ERROR: [generic] Unable to download webpage: HTTP Error 403: Forbidden" to Problem.SITE_BLOCKED,
            "ERROR: [generic] Got HTTP Error 403 caused by Cloudflare anti-bot challenge; try again with" to Problem.SITE_BLOCKED,
            "ERROR: unable to download video data: HTTP Error 403: Forbidden" to Problem.REFUSED,
            "ERROR: [generic] Unable to download webpage: HTTP Error 503: Service Unavailable" to Problem.SERVER_STOPPED,
            "ERROR: [Site] 7: This video is DRM protected" to Problem.DRM,
            "ERROR: [generic] Unable to download webpage: <urlopen error timed out>" to Problem.NETWORK,
        )) assertEquals(raw, problem, describe(raw).problem)
    }

    /** A link can contain any word, so it must not decide what went wrong. */
    @Test fun wordsInTheLinkOrInEarlierWarningsAreNotTheProblem() {
        val page = "https://drm-protected.example/private-video/not-a-bot"
        assertEquals(Problem.NO_VIDEO_ON_PAGE, describe("ERROR: Unsupported URL: $page", page).problem)
        assertEquals(Problem.UNAVAILABLE, describe("ERROR: [generic] private video: Unable to download webpage: HTTP Error 404: Not Found", "https://a.example/private%20video").problem)
        assertEquals(Problem.UNAVAILABLE, describe("WARNING: The extractor is attempting impersonation\nERROR: [Site] 7: HTTP Error 404: Not Found").problem)
    }

    @Test fun noMessageForAnotherSiteNamesYouTube() {
        // Only YouTube has these.
        val youTubeOnly = setOf(Problem.PLAYLIST_TYPE, Problem.NO_VIDEO, Problem.SEVERAL_VIDEOS)
        for (words in FileWords.all) for (problem in Problem.entries - youTubeOnly) assertFalse(problem.name, "YouTube" in words.text(problem))
    }

    @Test fun nothingPrivateOfALinkIsInDetailsOrReports() {
        val secrets = listOf("S3CRET", "holiday", "clips", "me:word", "my file")
        fun check(text: String) = secrets.forEach { assertFalse("$it in $text", it in text) }
        check(describe("ERROR: [generic] holiday: Unable to download webpage: HTTP Error 404 (caused by $link)").detail!!)
        check(describe("ERROR: Unsupported URL: https://videos.example/a_(b)/holiday?sig=S3CRET").detail!!)
        check(describe("ERROR: [generic] my file S3CRET: Unable to download webpage", "https://videos.example/my%20file%20S3CRET").detail!!)
        check(ErrorMessages.redact("see (https://me:word@videos.example/clips), then"))
        val report = ErrorMessages.report("Skipped 1:\n• $link: Duplicate.", null, link, "Audio", null, "1", "2", null)
        check(report)
        assertTrue(report, "• https://videos.example/[link removed]: Duplicate." in report)
        assertTrue(report, "Link: https://videos.example/[link removed]" in report.lines())
        // yt-dlp's own steps have no ID there, and a YouTube ID is fine.
        for (kept in listOf("[ExtractAudio] Destination: a.m4a", "ERROR: [youtube] SIsm0N18AIc: Video unavailable", "ERROR: [generic] Unable to download webpage: x")) {
            assertEquals(kept, ErrorMessages.redact(kept))
        }
    }
}
