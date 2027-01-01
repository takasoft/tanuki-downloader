package io.takasoft.tanukidownloader

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * "Convert to audio" on a finished video, through the app's real screen. [KilledConversionTest] has the
 * part that needs the app to be killed.
 *
 * Except for the first test, the videos are put in place with their history, as if they had been
 * downloaded earlier. Nothing here may download media again, which [assertNothingDownloaded] checks.
 */
@RunWith(AndroidJUnit4::class)
class ConversionJourneyTest : Journey() {
    private val history = File(context.filesDir, DownloadHistory.FILE_NAME)

    @After
    fun resetHooks() {
        TestHooks.ffmpegArguments = null
    }

    /**
     * A downloaded video becomes a song with its own queue entry, and another app plays it. The sound is
     * the video's own, bit for bit. Without a thumbnail from the internet, the cover is a picture from
     * the video.
     */
    @Test
    fun aDownloadedVideoBecomesASongThatAnotherAppPlays() {
        val tag = Fixtures.tag()
        val id = Fixtures.videoId()
        server.watchPage(id, "Tone Artist - Tone Song $tag (Official Video)", Fixtures.video(context, work, "tone", seconds = 6), height = 360)
        created += listOf(MediaKind.VIDEO to id, MediaKind.AUDIO to id)
        forgetPlayers()
        try {
            launch()
            share("https://youtu.be/$id")
            val video = awaitSaved(MediaKind.VIDEO, id)
            val before = copyOf(video).readBytes()
            val asked = server.requests().size
            ui.clickAfterScrolling("Convert to audio")
            val song = awaitSaved(MediaKind.AUDIO, id)
            awaitQueueEnd()

            assertEquals("Music/${SaveFolders.DEFAULT_SUBFOLDER}", song.location)
            assertEquals(video.displayName.removeSuffix("mp4") + "m4a", song.displayName)
            assertEquals("Tone Song $tag", song.title)
            assertEquals("Tone Artist", song.artist)
            assertNotNull("a picture from the video should be the cover art", coverOf(song.uri))
            assertEquals(6.0, durationOf(song) / 1000.0, 0.3)
            assertEquals(soundOf(video), soundOf(song))
            assertArrayEquals("the video must not change", before, copyOf(video).readBytes())
            assertNothingDownloaded(asked)
            assertNothingLeftBehind()

            ui.scrollTo("Tone Song $tag")
            ui.scrollTo("Tone Artist")
            scrollToText(Regex("^0:06 · [\\d.]+ .?B · Audio \\(M4A\\)$"))
            scrollToText(Regex("^youtube\\.com · From video · "))
            // The song is the newest entry, so its buttons come first.
            ui.clickAfterScrolling("Play")
            pickPlayer("Test player B", "Just once")
            checkHandedOver(song, "android.intent.action.VIEW", SECOND_PLAYER)
            ui.clickAfterScrolling("Share")
            ui.click("Test player B")
            checkHandedOver(song, "android.intent.action.SEND", SECOND_PLAYER)
        } finally {
            forgetPlayers()
        }

        // Both entries are still there after a restart, and only the video can be converted.
        finishActivities()
        launch()
        scrollToText(Regex("^youtube\\.com · From video · "))
        scrollToText(Regex("^youtube\\.com · (?!From video)"))
        ui.scrollTo("Convert to audio")
        assertEquals(listOf(LinkSource.SHARED, LinkSource.CONVERTED), DownloadHistoryStore(history).read().map { it.source })
    }

    /** Opus sound becomes AAC. The user's own tags, the playlists, and the thumbnail are in the song. */
    @Test
    fun otherSoundIsConvertedAndTheTagsAreKept() {
        val tag = Fixtures.tag()
        val grouping = "ドライブ Mix #3 $tag #5\nOther: 100% #2"
        val video = video("Page Artist - Page $tag", codec = "libopus", tags = mapOf("title" to "My - Title $tag",
            "artist" to "わたし", "album" to "My Album $tag", "grouping" to grouping, "date" to "20260102"))
        val id = idOf(video)
        server.previewPages(id, "Page $tag", "Page Channel")
        writeHistory(entry(video, DownloadSource(link(id), "My - Title $tag", "わたし", "My Album $tag")))
        assertEquals("audio/opus", soundTypeOf(video))

        launch()
        ui.clickAfterScrolling("Convert to audio")
        val song = awaitSaved(MediaKind.AUDIO, id)
        awaitQueueEnd()
        assertEquals("audio/mp4a-latm", soundTypeOf(song))
        assertEquals(4.0, durationOf(song) / 1000.0, 0.3)
        assertEquals("My - Title $tag [$id].m4a", song.displayName)
        val tags = checkNotNull(TagWriter(context).readTags(copyOf(song), work))
        assertEquals("My - Title $tag", tags["title"])
        assertEquals("わたし", tags["artist"])
        assertEquals("My Album $tag", tags["album"])
        assertEquals("20260102", tags["date"])
        assertEquals(grouping, tags["grouping"])
        val thumbnail = RemoteThumbnails.fetch(server.url("/vi/$id/hqdefault.jpg"))
        assertArrayEquals("the thumbnail should be the cover art", thumbnail, coverOf(song.uri))
        assertNothingLeftBehind()
    }

    /** Each thing that can be wrong with a video is said in plain words, and no song appears. */
    @Test
    fun problemsAreExplained() {
        val tag = Fixtures.tag()
        val videos = listOf("Silent", "Deleted", "Broken", "Foreign").associateWith { name -> video("$name $tag", codec = if (name == "Silent") null else "aac") }
        fun convert(name: String, message: String) {
            val video = videos.getValue(name)
            writeHistory(entry(video))
            launch()
            ui.scrollTo("Convert to audio")
            when (name) {
                "Deleted" -> assertEquals(1, context.contentResolver.delete(video.uri, null, null))
                "Broken" -> TestHooks.ffmpegArguments = { it.dropLast(1) + "/no/such/folder/song.m4a" }
                // As after a reinstall, when Android has forgotten who saved the file.
                "Foreign" -> shell("content update --uri ${video.uri} --bind owner_package_name:s:com.android.shell")
            }
            ui.clickAfterScrolling("Convert to audio")
            scrollToText(Regex("^${Regex.escape(message)}"))
            awaitQueueEnd()
            assertTrue(name, store.findSaved(MediaKind.AUDIO, idOf(video)).isEmpty())
            assertNothingLeftBehind()
            if (name == "Broken") {
                ui.clickAfterScrolling("Show error details")
                val detail = scrollToText(Regex("No such file")).text.toString()
                assertFalse(detail, "/storage/" in detail || "/data/" in detail)
                // The reason is gone, so another try works.
                TestHooks.ffmpegArguments = null
                ui.clickAfterScrolling("Retry")
                awaitSaved(MediaKind.AUDIO, idOf(video))
                awaitQueueEnd()
            }
            finishActivities()
        }
        convert("Silent", context.getString(Problem.NO_SOUND.text))
        convert("Deleted", context.getString(Problem.VIDEO_GONE.text))
        convert("Broken", "This video could not be converted.")
        try {
            convert("Foreign", context.getString(Problem.VIDEO_NOT_ALLOWED.text))
        } finally {
            shell("content delete --uri ${videos.getValue("Foreign").uri}")
        }
    }

    /**
     * A song that is already saved is kept and shown, and only learns the video's playlist. With
     * "Overwrite existing files" on, the converted song takes its place and keeps its playlists.
     */
    @Test
    fun aSavedSongIsKeptUnlessOverwriteIsOn() {
        val tag = Fixtures.tag()
        val video = video("Again $tag", tags = mapOf("title" to "Again $tag", "grouping" to "Videos $tag #3"))
        val id = idOf(video)
        val file = Fixtures.song(context, work, "Again $tag [$id]", seconds = 9, title = "Again $tag")
        TagWriter(context).tagDownload(file, TagEdits(grouping = "Songs $tag #1"), null, work)
        val first = store.save(file, MediaKind.AUDIO)
        val sound = soundOf(first)
        writeHistory(entry(video))

        launch()
        ui.clickAfterScrolling("Convert to audio")
        scrollToText(Regex("^Already saved as audio$"))
        awaitQueueEnd()
        assertEquals(first.uri, store.findSaved(MediaKind.AUDIO, id).single().uri)
        assertEquals("the saved song must stay", sound, soundOf(first))
        assertEquals("Songs $tag #1\nVideos $tag #3", groupingOf(first))
        ui.scrollTo("Play")

        // The lookups only scroll down, so this one starts from the top again.
        ui.waitFor("the top of the list") {
            val list = ui.nodes().firstOrNull { it.isScrollable }
            Unit.takeIf { list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) != true }
        }
        ui.clickAfterScrolling("Overwrite existing files")
        ui.clickAfterScrolling("Convert to audio")
        val second = ui.waitFor("the converted song to replace the old one", timeoutMs = 60_000) {
            store.findSaved(MediaKind.AUDIO, id).singleOrNull()?.takeIf { it.uri != first.uri }
        }
        awaitQueueEnd()
        assertEquals(soundOf(video), soundOf(second))
        assertEquals("Songs $tag #1\nVideos $tag #3", groupingOf(second))
        assertNothingLeftBehind()
    }

    /**
     * A running conversion shows its progress. It holds up neither a yt-dlp update nor a download, even
     * with one download at a time. Tapping again adds nothing. Cancel leaves no part of a song, and
     * Retry then makes it.
     */
    @Test
    fun aRunningConversionBlocksNothingAndCanBeCancelled() {
        val tag = Fixtures.tag()
        val video = video("Slow $tag", seconds = 40)
        val before = copyOf(video).readBytes()
        val other = Fixtures.videoId()
        server.watchPage(other, "Other Artist - Other $tag", Fixtures.song(context, work, "other", seconds = 3))
        created += MediaKind.AUDIO to other
        context.getSharedPreferences("download_settings", 0).edit().putInt("parallel_downloads", 1)
            .putString("preferred_media_kind", MediaKind.AUDIO.name).commit()
        writeHistory(entry(video))
        // The first step reads the video at playback speed, so it takes 40 seconds.
        TestHooks.ffmpegArguments = { if (it.any { argument -> argument.endsWith(".mp4") }) listOf("-re") + it else it }

        launch()
        ui.clickAfterScrolling("Convert to audio")
        scrollToText(Regex("^Converting… [1-9]\\d?%$"))
        val started = SystemClock.elapsedRealtime()
        runBlocking { withTimeout(10_000) { YtDlpRuntime.exclusively { } } }
        share("https://youtu.be/$other")
        awaitSaved(MediaKind.AUDIO, other)
        assertTrue("the conversion should still be running", SystemClock.elapsedRealtime() - started < 30_000)
        scrollToText(Regex("^Converting… [1-9]\\d?%$"))
        ui.clickAfterScrolling("Convert to audio")
        awaitToast("That video is already in the queue")

        ui.clickAfterScrolling("Cancel")
        ui.scrollTo("Cancelled")
        awaitQueueEnd()
        assertEquals("the second tap must not add an entry", 3, DownloadHistoryStore(history).read().size)
        assertTrue(store.findSaved(MediaKind.AUDIO, idOf(video)).isEmpty())
        assertArrayEquals("the video must not change", before, copyOf(video).readBytes())
        assertNothingLeftBehind()

        TestHooks.ffmpegArguments = null
        ui.clickAfterScrolling("Retry")
        awaitSaved(MediaKind.AUDIO, idOf(video))
        awaitQueueEnd()
        assertNothingLeftBehind()
    }

    /** A finished playlist converts all its videos, keeps their positions, and counts the one that can't be. */
    @Test
    fun aPlaylistConvertsItsVideos() {
        val tag = Fixtures.tag()
        val videos = List(4) { video("List Artist - Listed ${it + 1} $tag", codec = if (it == 1) null else "aac", seconds = 3 + it) }
        val saved = store.save(Fixtures.song(context, work, "Listed 4 [${idOf(videos[3])}]", seconds = 6), MediaKind.AUDIO)
        val sources = videos.mapIndexed { index, video -> DownloadSource(link(idOf(video)), null, position = index + 1) }
        val options = DownloadOptions(MediaKind.VIDEO, VideoQuality.AUTO, false, SaveFolder(videos[0].location), "Clips $tag")
        writeHistory(DownloadItem("list", "https://www.youtube.com/playlist?list=PLclips", MediaKind.VIDEO, 4, phase = Phase.Done,
            note = Note.COUNTED, title = "Clips $tag", savedCount = 4, request = DownloadRequest(sources, options),
            createdAt = 1, finishedAt = 2, source = LinkSource.PASTED))

        launch()
        ui.clickAfterScrolling("Convert all to audio")
        scrollToText(Regex("^Saved 2 of 4\\. Skipped 1 already saved or downloading\\. 1 failed\\.$"), timeoutMs = 60_000)
        scrollToText(Regex("^${Regex.escape(context.getString(Problem.NO_SOUND.text))}$"))
        awaitQueueEnd()
        for (index in listOf(0, 2)) {
            val song = store.findSaved(MediaKind.AUDIO, idOf(videos[index])).single()
            assertEquals("Listed ${index + 1} $tag", song.title)
            assertEquals("List Artist", song.artist)
            assertEquals("Clips $tag #${index + 1}", groupingOf(song))
        }
        assertEquals(saved.uri, store.findSaved(MediaKind.AUDIO, idOf(videos[3])).single().uri)
        assertEquals("Clips $tag #4", groupingOf(saved))
        assertTrue(store.findSaved(MediaKind.AUDIO, idOf(videos[1])).isEmpty())
        assertNothingLeftBehind()
        scrollToText(Regex("^4 items · 0:14 · "))
    }

    /** Android 10 doesn't let FFmpeg open a saved video by its path, so the app copies the video first. */
    @Test
    fun withoutAccessByPathTheVideoIsCopied() {
        val video = video("Copied ${Fixtures.tag()}")
        for (byPath in listOf(true, false)) {
            val converter = AudioConverter(context, byPath)
            val song = File(work, "copied-$byPath.m4a")
            converter.open(video, work) { file ->
                assertEquals(byPath, file.parentFile != work)
                converter.extract(file, converter.facts(file, work), song, work) {}
            }
            assertEquals(soundOf(video), soundOf(song))
        }
        assertEquals(emptyList<String>(), work.list().orEmpty().filter { it.startsWith("video.") })
    }

    // ---- fixtures

    /** Saves a video as if this app had downloaded it. [codec] is null for one without sound. */
    private fun video(title: String, codec: String? = "aac", seconds: Int = 4, tags: Map<String, String> = mapOf("title" to title,
        "artist" to "Some Channel")): MediaStoreSaver.Saved {
        val id = Fixtures.videoId()
        created += listOf(MediaKind.VIDEO to id, MediaKind.AUDIO to id)
        val name = tags["title"] ?: title
        val file = File(work, "$name [$id].mp4")
        Fixtures.ffmpeg(context, work, *buildList {
            addAll(listOf("-f", "lavfi", "-i", "testsrc2=size=320x180:rate=12:duration=$seconds"))
            if (codec != null) addAll(listOf("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=$seconds", "-c:a", codec))
            addAll(listOf("-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p"))
            tags.forEach { (key, value) -> addAll(listOf("-metadata", "$key=$value")) }
            add(file.absolutePath)
        }.toTypedArray())
        return store.save(file, MediaKind.VIDEO)
    }

    private fun idOf(saved: MediaStoreSaver.Saved) = checkNotNull(OutputFiles.videoIdFromName(saved.displayName))

    private fun link(id: String) = "https://www.youtube.com/watch?v=$id"

    private fun entry(video: MediaStoreSaver.Saved, source: DownloadSource = DownloadSource(link(idOf(video)), null)) =
        DownloadItem("video-${idOf(video)}", source.url, MediaKind.VIDEO, 1, phase = Phase.Done,
            saved = video, source = LinkSource.PASTED, createdAt = 1, finishedAt = 2,
            request = DownloadRequest(listOf(source), DownloadOptions(MediaKind.VIDEO, VideoQuality.AUTO, false, SaveFolder(video.location))))

    private fun writeHistory(vararg items: DownloadItem) = DownloadHistoryStore(history).write(items.map { it.toRecord() })

    private fun awaitQueueEnd() {
        ui.waitFor("every conversion to finish", timeoutMs = 60_000) {
            Unit.takeIf { DownloadHistory.decode(history.readText()).all { it.finishedAt != null } }
        }
    }

    /** Only thumbnails may be asked for after the first [before] requests. */
    private fun assertNothingDownloaded(before: Int) =
        assertEquals(emptyList<String>(), server.requests().drop(before).map { it.path }.filterNot { it.startsWith("/vi/") })

    // ---- files

    /** A checksum of the encoded sound, which only stays the same when it is copied. */
    private fun soundOf(saved: MediaStoreSaver.Saved): String = soundOf(copyOf(saved))

    private fun soundOf(file: File): String {
        val hash = File(work, "sound.md5")
        Fixtures.ffmpeg(context, work, "-i", file.absolutePath, "-map", "0:a:0", "-c", "copy", "-f", "hash", "-hash", "md5", hash.absolutePath)
        return hash.readText()
    }

    private fun soundTypeOf(saved: MediaStoreSaver.Saved): String? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, saved.uri, null)
            return (0 until extractor.trackCount).map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!! }
                .singleOrNull { it.startsWith("audio/") }
        } finally {
            extractor.release()
        }
    }

    private fun durationOf(saved: MediaStoreSaver.Saved): Long = MediaMetadataRetriever().run {
        try {
            setDataSource(context, saved.uri)
            extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
        } finally {
            release()
        }
    }
}
