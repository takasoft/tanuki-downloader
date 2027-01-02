package io.takasoft.tanukidownloader

import android.app.Instrumentation.ActivityMonitor
import android.app.Instrumentation.ActivityResult
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Links to other sites than YouTube, through yt-dlp's real generic extractor. Their pages are on the test's own server,
 * either under its address or as the made-up `videos.example`, see [redirectVideos].
 */
@RunWith(AndroidJUnit4::class)
class OtherSitesJourneyTest : Journey() {
    private val history = File(context.filesDir, DownloadHistory.FILE_NAME)
    private val tag = Fixtures.tag()

    @After
    fun resetHooks() {
        TestHooks.maxUnknownBytes = null
    }

    /** A link straight to a file shows a preview. What is private in the link is neither in the file nor in its name. */
    @Test
    fun aDirectFileIsSavedFromItsPreview() {
        server.serve("/files/holiday-$tag.mp4", FixtureServer.Response.file(Fixtures.video(context, work, "direct", seconds = 3), "video/mp4"))
        val link = "https://videos.example/files/holiday-$tag.mp4?key=S3CRET$tag"
        val id = expect(link, MediaKind.VIDEO)
        launch()
        ui.pasteLink(link)
        ui.findLabel("holiday-$tag", timeoutMs = 60_000)
        ui.findLabel("videos.example")
        assertTrue("nothing downloads before the tap", store.findSaved(MediaKind.VIDEO, id).isEmpty())
        ui.clickAfterScrolling("Download video")
        val saved = awaitSaved(MediaKind.VIDEO, id)
        awaitQueueEnd()
        assertEquals("holiday-$tag [$id].mp4", saved.displayName)
        assertEquals("640 × 360", saved.resolution)
        val file = copyOf(saved)
        val tags = checkNotNull(TagWriter(context).readTags(file, work))
        assertNull("$tags", tags["comment"] ?: tags["purl"])
        assertFalse("the file has the link's secret", "S3CRET$tag" in file.readBytes().toString(Charsets.ISO_8859_1))

        // The same link again, also with tracking in it, is known as saved.
        ui.pasteLink("$link&utm_source=app")
        ui.findText(Regex("^Already saved as video"), timeoutMs = 60_000)
        assertNothingLeftBehind()
    }

    /**
     * A link without `https://` works pasted and shared, and is the same video as with it. Words that only look a little
     * like one are still searched on YouTube.
     */
    @Test
    fun aLinkWithoutHttpsWorksAndWordsAreStillSearched() {
        val clip = Fixtures.video(context, work, "bare", seconds = 3)
        for (name in listOf("pasted", "shared")) server.serve("/files/$name-$tag.mp4", FixtureServer.Response.file(clip, "video/mp4"))
        val pasted = expect("https://videos.example.com/files/pasted-$tag.mp4", MediaKind.VIDEO)
        val shared = expect("https://videos.example.com/files/shared-$tag.mp4", MediaKind.VIDEO)
        launch()
        ui.pasteLink("videos.example.com/files/pasted-$tag.mp4")
        ui.findLabel("pasted-$tag", timeoutMs = 60_000)
        ui.findLabel("videos.example.com")
        ui.clickAfterScrolling("Download video")
        awaitSaved(MediaKind.VIDEO, pasted)
        share("videos.example.com/files/shared-$tag.mp4")
        awaitSaved(MediaKind.VIDEO, shared)
        awaitQueueEnd()

        // Nothing else opens, so the test never reaches YouTube.
        val opened = mutableListOf<String>()
        val monitor = object : ActivityMonitor() {
            override fun onStartActivity(intent: Intent): ActivityResult? = intent.data?.let {
                opened += it.toString()
                ActivityResult(0, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            ui.pasteLink("Mr.Children/HANABI")
            ui.click("Search YouTube")
            ui.waitFor("the search") { Unit.takeIf { opened.isNotEmpty() } }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        assertEquals(listOf("https://www.youtube.com/results?search_query=Mr.Children%2FHANABI"), opened)
        assertNothingLeftBehind()
    }

    /**
     * A page with an embedded video, shared from another app, downloads without a preview. As audio it has the page's
     * picture as its cover, and its title stays whole.
     */
    @Test
    fun aSharedPageWithAVideoBecomesASongWithThePagesPicture() {
        val blue = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        server.serve("/blue.png", FixtureServer.Response.bytes(blue.encoded(), "image/png"))
        server.serve("/tone.mp4", FixtureServer.Response.file(Fixtures.video(context, work, "tone", seconds = 4), "video/mp4"))
        server.clipPage("/watch-me-$tag", "My clip $tag - Videos Example", "/tone.mp4", picture = server.url("/blue.png"))
        val link = "https://videos.example/watch-me-$tag"
        val id = expect(link, MediaKind.AUDIO)
        launch()
        ui.select("Audio (M4A)")
        share("Have a look: $link")
        val song = awaitSaved(MediaKind.AUDIO, id)
        awaitQueueEnd()
        assertEquals("My clip $tag - Videos Example [$id].m4a", song.displayName)
        assertEquals("My clip $tag - Videos Example", song.title)
        val cover = checkNotNull(coverOf(song.uri))
        assertEquals("a new JPEG, not the site's own file", listOf(0xFF, 0xD8), cover.take(2).map { it.toInt() and 0xFF })
        assertTrue(Color.blue(BitmapFactory.decodeByteArray(cover, 0, cover.size).getPixel(10, 10)) > 200)
        assertNothingLeftBehind()
    }

    /** Retry uses the same link again, and a saved video becomes a song without another download. */
    @Test
    fun retryAndConvertWorkForAnotherSite() {
        server.serve("/clip.mp4", FixtureServer.Response.notFound)
        server.clipPage("/clips/$tag", "Later $tag", "/clip.mp4")
        val link = "https://videos.example/clips/$tag"
        val id = expect(link, MediaKind.VIDEO, MediaKind.AUDIO)
        launch()
        share(link)
        ui.scrollTo("Retry", timeoutMs = 90_000)
        assertTrue(store.findSaved(MediaKind.VIDEO, id).isEmpty())
        server.serve("/clip.mp4", FixtureServer.Response.file(Fixtures.video(context, work, "clip", seconds = 4), "video/mp4"))
        ui.clickAfterScrolling("Retry")
        val video = awaitSaved(MediaKind.VIDEO, id)
        awaitQueueEnd()
        val asked = server.requests().size
        ui.clickAfterScrolling("Convert to audio")
        val song = awaitSaved(MediaKind.AUDIO, id)
        awaitQueueEnd()
        assertEquals("nothing is downloaded again", asked, server.requests().size)
        assertEquals(video.displayName.removeSuffix("mp4") + "m4a", song.displayName)
        assertEquals("Later $tag", song.title)
        assertNotNull("a picture from the video should be the cover art", coverOf(song.uri))
        assertNothingLeftBehind()
    }

    /** Android gives a WebM file no title but its name. The entry still has the page's title, and so has the song made from it. */
    @Test
    fun aWebmVideoKeepsThePagesTitle() {
        val file = File(work, "clip.webm")
        Fixtures.ffmpeg(context, work, "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=12:duration=3", "-f", "lavfi", "-i", "sine=frequency=440:duration=3",
            "-c:v", "libvpx", "-deadline", "realtime", "-c:a", "libopus", file.absolutePath)
        server.serve("/clip.webm", FixtureServer.Response.file(file, "video/webm"))
        server.clipPage("/webm-$tag", "Open clip $tag", "/clip.webm")
        val link = "https://videos.example/webm-$tag"
        val id = expect(link, MediaKind.VIDEO, MediaKind.AUDIO)
        launch()
        share(link)
        val video = awaitSaved(MediaKind.VIDEO, id)
        awaitQueueEnd()
        assertEquals("Open clip $tag [$id].webm", video.displayName)
        ui.scrollTo("Open clip $tag")
        ui.clickAfterScrolling("Convert to audio")
        val song = awaitSaved(MediaKind.AUDIO, id)
        awaitQueueEnd()
        assertEquals("Open clip $tag", song.title)
        assertNothingLeftBehind()
    }

    /** What can't be downloaded says why, in a preview and as a shared link, and leaves nothing behind. */
    @Test
    fun linksWithoutOneFinishedVideoSayWhy() {
        val clip = Fixtures.video(context, work, "clip", seconds = 3)
        server.serve("/clip.mp4", FixtureServer.Response.file(clip, "video/mp4"))
        server.clipPage("/words", "Only words $tag")
        server.clipPage("/two", "Two clips $tag", "/clip.mp4", "/clip.mp4?second")
        server.serve("/news.m3u8", FixtureServer.Response.text("#EXTM3U\n#EXT-X-TARGETDURATION:3\n#EXTINF:3.0,\n/clip.mp4\n", "application/x-mpegURL"))
        server.serve("/paper.pdf", FixtureServer.Response.bytes("%PDF-1.4 ".toByteArray() + ByteArray(200_000) { it.toByte() }, "application/pdf"))
        server.serve("/members", FixtureServer.Response.text("No", status = 401))
        server.serve("/browsers", FixtureServer.Response.text("No", status = 403))
        val problems = mapOf("words" to Problem.NO_VIDEO_ON_PAGE, "two" to Problem.SEVERAL_VIDEOS, "news.m3u8" to Problem.LIVE, "paper.pdf" to Problem.NO_VIDEO_ON_PAGE,
            "members" to Problem.NEEDS_ACCOUNT, "browsers" to Problem.SITE_BLOCKED, "gone" to Problem.UNAVAILABLE)
        launch()
        for ((path, problem) in problems) {
            expect("https://videos.example/$path", MediaKind.VIDEO)
            val message = context.getString(problem.text)
            ui.pasteLink("https://videos.example/$path")
            ui.findLabel(message, timeoutMs = 60_000)
            ui.clickAfterScrolling("Cancel")
            ui.waitUntilGone(message)
            share("https://videos.example/$path")
            ui.scrollTo(message, timeoutMs = 60_000)
            awaitQueueEnd()
            assertEquals(path, problem, DownloadHistoryStore(history).read().last().problem)
            ui.clickAfterScrolling("Clear finished")
            ui.waitUntilGone("Download queue")
        }
        assertTrue("no clip of the two", server.requests().none { it.path == "/clip.mp4" && it.method == "GET" })
        for ((kind, id) in created) assertTrue(store.findSaved(kind, id).isEmpty())
        assertNothingLeftBehind()
    }

    /** A radio station doesn't say that it is live. The entry shows how much has arrived, and the download stops by itself. */
    @Test
    fun aStreamWithoutEndStopsByItself() {
        TestHooks.maxUnknownBytes = 6_000_000
        val song = Fixtures.mp3(context, work, "radio").readBytes()
        server.serve("/radio-$tag", FixtureServer.Response(200, "audio/mpeg", -1) {
            object : java.io.InputStream() {
                private var at = 0
                override fun read() = song[at++ % song.size].toInt() and 0xFF
                override fun read(bytes: ByteArray, from: Int, count: Int): Int {
                    Thread.sleep(50)
                    return minOf(count, 32_768).also { for (index in 0 until it) bytes[from + index] = read().toByte() }
                }
            }
        })
        val id = expect("https://videos.example/radio-$tag", MediaKind.AUDIO)
        launch()
        ui.select("Audio (M4A)")
        share("https://videos.example/radio-$tag")
        scrollToText(Regex("^Downloading · .+ so far$"), timeoutMs = 60_000)
        ui.scrollTo(context.getString(Problem.LIVE.text), timeoutMs = 90_000)
        awaitQueueEnd()
        assertTrue(store.findSaved(MediaKind.AUDIO, id).isEmpty())
        assertNothingLeftBehind()
    }

    /** A site with oEmbed has its title and picture on screen while yt-dlp is still busy. Then yt-dlp's title wins, and the picture stays. */
    @Test
    fun aQuickAnswerShowsBeforeYtDlpIsDone() {
        val release = CountDownLatch(1)
        picture("/quick.png")
        quickAnswer(FixtureServer.Response.json(JSONObject().put("title", "Quick $tag").put("author_name", "Quick maker")
            .put("thumbnail_url", server.url("/quick.png")).toString()))
        server.clipPage("/full", "Full $tag", "/clip.mp4", picture = server.url("/slow.png"))
        server.route("/101") {
            release.await(60, TimeUnit.SECONDS)
            FixtureServer.Response.redirect(server.url("/full"))
        }
        launch()
        try {
            ui.pasteLink("https://vimeo.com/101")
            ui.findLabel("Quick $tag")
            ui.findLabel("Quick maker")
            ui.findLabel("vimeo.com")
            ui.findLabel("Video thumbnail")
            assertTrue("yt-dlp is still busy", ui.exists("Loading details…"))
        } finally {
            release.countDown()
        }
        ui.findLabel("Full $tag", timeoutMs = 60_000)
        ui.waitUntilGone("Loading details…")
        assertTrue(ui.exists("Video thumbnail"))
        val asked = server.requests()
        assertEquals("https://vimeo.com/101", asked.single { it.path == "/oembed/vimeo.com" }.query["url"])
        assertTrue("the picture on screen stays", asked.none { it.path == "/slow.png" })
    }

    /** Without a usable quick answer, yt-dlp fills in the title and the picture, and nobody hears about it. */
    @Test
    fun aFailedQuickAnswerIsFilledInByYtDlp() {
        picture("/page.png")
        server.serve("/elsewhere", FixtureServer.Response.json("""{"title":"Elsewhere $tag"}"""))
        val answers = listOf(FixtureServer.Response.text("No", status = 500), FixtureServer.Response.text("<html>"),
            FixtureServer.Response.redirect(server.url("/elsewhere")), FixtureServer.Response.json("""{"title":"","thumbnail_url":"//videos.example/a.png"}"""))
        launch()
        for ((index, answer) in answers.withIndex()) {
            quickAnswer(answer)
            server.clipPage("/20$index", "Full $index $tag", "/clip.mp4", picture = server.url("/page.png"))
            ui.pasteLink("https://vimeo.com/20$index")
            ui.findLabel("Full $index $tag", timeoutMs = 60_000)
            ui.findLabel("Video thumbnail")
            ui.waitUntilGone("Loading details…")
            assertFalse("$index", ui.exists("Copy error details"))
            ui.clickAfterScrolling("Cancel")
            ui.waitUntilGone("Full $index $tag")
        }
        val asked = server.requests().map { it.path }
        assertEquals(answers.size, asked.count { it == "/oembed/vimeo.com" })
        assertTrue("a link is never sent on", "/elsewhere" !in asked)
    }

    /** When one of the two pictures is missing, the preview and the song's cover have the other one. */
    @Test
    fun aMissingPictureIsReplacedByTheOtherOne() {
        server.serve("/clip.mp4", FixtureServer.Response.file(Fixtures.video(context, work, "clip", seconds = 3), "video/mp4"))
        launch()
        ui.select("Audio (M4A)")
        for ((number, works) in listOf("401" to "page", "402" to "quick")) {
            val link = "https://vimeo.com/$number"
            val id = expect(link, MediaKind.AUDIO)
            picture("/$works-$number.png")
            quickAnswer(FixtureServer.Response.json(JSONObject().put("title", "Quick $number $tag").put("thumbnail_url", server.url("/quick-$number.png")).toString()))
            server.clipPage("/$number", "Full $number $tag", "/clip.mp4", picture = server.url("/page-$number.png"))
            ui.pasteLink(link)
            ui.findLabel("Full $number $tag", timeoutMs = 60_000)
            ui.findLabel("Video thumbnail")
            ui.clickAfterScrolling("Download audio")
            val cover = checkNotNull(coverOf(awaitSaved(MediaKind.AUDIO, id).uri)) { "$number has no cover" }
            assertTrue(number, Color.green(BitmapFactory.decodeByteArray(cover, 0, cover.size).getPixel(10, 10)) > 200)
            awaitQueueEnd()
            val asked = server.requests().map { it.path }.toSet()
            assertTrue("$asked", "/quick-$number.png" in asked && "/page-$number.png" in asked)
        }
    }

    /** A video that needs an account still has its quick title, with yt-dlp's reason under it. */
    @Test
    fun aQuickTitleDoesntHideWhatIsWrong() {
        quickAnswer(FixtureServer.Response.json("""{"title":"Members $tag"}"""))
        server.serve("/301", FixtureServer.Response.text("No", status = 401))
        launch()
        ui.pasteLink("https://vimeo.com/301")
        ui.findLabel(context.getString(Problem.NEEDS_ACCOUNT.text), timeoutMs = 60_000)
        ui.findLabel("Members $tag")
    }

    /** What Vimeo answers to the app. */
    private fun quickAnswer(answer: FixtureServer.Response) = server.serve("/oembed/vimeo.com", answer)

    private fun picture(path: String) = server.serve(path, FixtureServer.Response.bytes(
        Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.encoded(), "image/png"))

    /** Two sites and YouTube can have a video with the same ID. Each is its own video everywhere. */
    @Test
    fun theSameIdOnTwoSitesIsTwoVideos() {
        val youTube = Fixtures.videoId()
        val other = FixtureServer()
        try {
            server.watchPage(youTube, "Same $tag", Fixtures.video(context, work, "same-6", seconds = 6), height = 360)
            for ((site, seconds) in listOf(server to 2, other to 4)) {
                site.serve("/clip.mp4", FixtureServer.Response.file(Fixtures.video(context, work, "same-$seconds", seconds), "video/mp4"))
                site.clipPage("/page/$youTube", "Same $tag", "/clip.mp4")
            }
            val links = listOf("https://youtu.be/$youTube" to 6, server.url("/page/$youTube") to 2, other.url("/page/$youTube") to 4)
            created += MediaKind.VIDEO to youTube
            val ids = listOf(youTube) + links.drop(1).map { expect(it.first, MediaKind.VIDEO) }
            launch()
            // Together, so they are also apart while they run.
            ui.pasteLink(links.joinToString("\n") { it.first })
            ui.findText(Regex("^Queued 3 downloads in order"))
            val saved = ids.map { awaitSaved(MediaKind.VIDEO, it) }
            awaitQueueEnd()
            assertEquals(3, saved.map { it.uri }.toSet().size)
            for ((index, file) in saved.withIndex()) assertEquals(links[index].second.toDouble(), lengthOf(file), 0.5)
            val asked = other.requests().size
            share(links[2].first)
            ui.findLabel("Already downloaded", timeoutMs = 60_000)
            assertEquals("nothing is asked for again", asked, other.requests().size)
            assertNothingLeftBehind()
        } finally {
            other.close()
        }
    }

    /** Streams in parts, as many sites have them: HLS with AES-128 encryption, and DASH with sound and picture apart. */
    @Test
    fun encryptedHlsAndDashStreamsAreSaved() {
        val folder = File(work, "streams").apply { mkdirs() }
        val source = Fixtures.video(context, work, "stream", seconds = 6)
        File(folder, "key").writeBytes(ByteArray(16) { (it * 7).toByte() })
        File(folder, "key.txt").writeText("key\n${File(folder, "key").absolutePath}\n")
        Fixtures.ffmpeg(context, folder, "-i", source.absolutePath, "-c", "copy", "-hls_time", "2", "-hls_playlist_type", "vod", "-hls_key_info_file",
            File(folder, "key.txt").absolutePath, "-hls_segment_filename", "${folder.path}/part%d.ts", "${folder.path}/main.m3u8")
        Fixtures.ffmpeg(context, folder, "-i", source.absolutePath, "-c", "copy", "-f", "dash", "-seg_duration", "2", "${folder.path}/main.mpd")
        assertTrue("METHOD=AES-128" in File(folder, "main.m3u8").readText())
        for (file in folder.listFiles().orEmpty()) server.serve("/streams/${file.name}", FixtureServer.Response.file(file, when (file.extension) {
            "m3u8" -> "application/x-mpegURL"
            "mpd" -> "application/dash+xml"
            else -> "application/octet-stream"
        }))
        launch()
        for (name in listOf("main.m3u8", "main.mpd")) {
            val link = "https://videos.example/streams/$name?$tag"
            val id = expect(link, MediaKind.VIDEO)
            share(link)
            val saved = awaitSaved(MediaKind.VIDEO, id)
            awaitQueueEnd()
            assertEquals(name, 6.0, lengthOf(saved), 0.5)
            assertEquals("640 × 360", saved.resolution)
            assertEquals("aac", AudioConverter(context).facts(copyOf(saved), work).audioCodec)
        }
        assertNothingLeftBehind()
    }

    /** Other sites have files that YouTube downloads never give. Android has to keep their names, or they aren't found again. */
    @Test
    fun everyKindOfVideoFileIsSavedAndFoundAgain() {
        val bytes = Fixtures.video(context, work, "any", seconds = 1).readBytes()
        for (extension in listOf("mp4", "webm", "mkv", "mov", "m4v", "avi", "flv", "3gp", "3g2", "ogv", "mpg", "mpeg", "ts", "wmv")) {
            assertNull(OutputFiles.problemWith(extension, MediaKind.VIDEO))
            val id = expect("https://videos.example/$tag.$extension", MediaKind.VIDEO)
            val saved = store.save(File(work, "Any $tag [$id].$extension").apply { writeBytes(bytes) }, MediaKind.VIDEO)
            assertEquals("Any $tag [$id].$extension", saved.displayName)
            assertEquals(extension, listOf(saved.uri), store.findSaved(MediaKind.VIDEO, id).map { it.uri })
        }
    }

    /** The app's search is for YouTube. Another page there is not taken, however it got there. */
    @Test
    fun useThisLinkOnlyTakesYouTube() {
        launch()
        context.startActivity(android.content.Intent(context, MainActivity::class.java).setAction(YouTubeSearch.ACTION_USE_LINK)
            .setData(android.net.Uri.parse("https://videos.example/a")).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        awaitToast("Open a YouTube video or playlist before using its link")
        assertFalse("nothing may be queued", ui.exists("Download queue"))
    }

    /** The ID of [link]'s files, which are deleted after the test. */
    private fun expect(link: String, vararg kinds: MediaKind): String =
        LinkParser.itemId(link)!!.also { id -> kinds.forEach { created += it to id } }

    private fun awaitQueueEnd() {
        ui.waitFor("every download to finish", timeoutMs = 60_000) {
            Unit.takeIf { DownloadHistory.decode(history.readText()).all { it.finishedAt != null } }
        }
    }

    private fun lengthOf(saved: MediaStoreSaver.Saved): Double = MediaMetadataRetriever().run {
        try {
            setDataSource(context, saved.uri)
            extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong() / 1000.0
        } finally {
            release()
        }
    }
}
