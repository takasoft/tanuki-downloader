package io.takasoft.tanukidownloader

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Runs the real download pipeline on a device: the bundled yt-dlp with the
 * app's options, progress callbacks, FFmpeg audio extraction, and the
 * MediaStore copy.
 *
 * The sample files are made on the device and served by a [FixtureServer] on 127.0.0.1, read by
 * yt-dlp's generic extractor or a local format manifest, instead of YouTube. YouTube asks datacenter
 * and CI addresses for a sign-in check, so a YouTube URL would make this test depend on the network
 * it runs from. It needs no internet access.
 */
@RunWith(AndroidJUnit4::class)
class DownloadPipelineTest {

    companion object {
        private lateinit var server: FixtureServer
        private lateinit var fixtures: File

        /** A silent 30 second 640 × 360 H.264 clip. */
        private val VIDEO_CLIP get() = server.url("/clips/video-360.mp4")

        /** MP3 example song, so FFmpeg has to convert it to M4A. */
        private val AUDIO_CLIP get() = server.url("/clips/song.mp3")

        @BeforeClass
        @JvmStatic
        fun startServer() {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            fixtures = File(context.cacheDir, "pipeline-fixtures").apply { mkdirs() }
            Fixtures.initFfmpeg(context)
            val video = Fixtures.video(context, fixtures, "video-360", seconds = 30, silent = true)
            val song = Fixtures.mp3(context, fixtures, "song", seconds = 30)
            server = FixtureServer()
            server.serve("/clips/video-360.mp4", FixtureServer.Response.file(video, "video/mp4"))
            server.serve("/clips/song.mp3", FixtureServer.Response.file(song, "audio/mpeg"))
        }

        @AfterClass
        @JvmStatic
        fun stopServer() {
            server.close()
            fixtures.deleteRecursively()
        }
    }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val ui = UiDriver(instrumentation)

    @get:Rule val artifacts = FailureArtifacts(instrumentation)

    /**
     * Parallel downloads finish at the same time. Each runs yt-dlp and FFmpeg in its own folder,
     * and saving the same file name together must keep every copy as its own MediaStore row.
     */
    @Test
    fun parallelDownloadsConvertAndSaveTheSameNameSafely() = runBlocking {
        val store = MediaStoreSaver(context)
        val id = UUID.randomUUID().toString().replace("-", "").take(11)
        val dirs = List(3) { File(context.cacheDir, "downloads/parallel-${UUID.randomUUID()}").apply { mkdirs() } }
        val saved = mutableListOf<MediaStoreSaver.Saved>()
        try {
            val outputs = dirs.map { dir ->
                async(Dispatchers.IO) {
                    YtDlpRuntime.use(context) { runtime ->
                        YtDlpRuntime.initFfmpeg(context)
                        val request = YoutubeDLRequest(AUDIO_CLIP)
                        YtDlpOptions.build(MediaKind.AUDIO, dir).forEach { (name, value) ->
                            if (value == null) request.addOption(name) else request.addOption(name, value)
                        }
                        runtime.execute(request, dir.name)
                        val output = checkNotNull(OutputFiles.pickResult(dir)) { "no output in ${dir.name}" }
                        assertEquals("m4a", output.extension)
                        File(dir, "Parallel test [$id].m4a").also { assertTrue(output.renameTo(it)) }
                    }
                }
            }.awaitAll()
            val results = outputs.map { file -> async(Dispatchers.IO) { store.save(file, MediaKind.AUDIO) } }.awaitAll()
            saved += results
            assertEquals(3, results.map { it.uri }.toSet().size)
            assertEquals(3, results.map { it.displayName }.toSet().size)
            assertTrue(results.all { OutputFiles.videoIdFromName(it.displayName) == id })
            assertEquals(results.map { it.uri }.toSet(), store.findSaved(MediaKind.AUDIO, id).map { it.uri }.toSet())
        } finally {
            saved.forEach { context.contentResolver.delete(it.uri, null, null) }
            dirs.forEach { it.deleteRecursively() }
        }
    }

    private fun downloadAndSave(
        url: String,
        kind: MediaKind,
        expectedExtension: String,
        expectedFolder: String,
        sourceMetadata: Map<String, String> = emptyMap(),
        expectedTags: Map<Int, String> = emptyMap(),
    ) {
        val workDir = File(context.cacheDir, "downloads/test-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            // A plain file URL does not report its height to the extractor.
            val request = if (kind == MediaKind.VIDEO) {
                videoRequest(workDir, listOf(videoFormat("sample360", 360, "mp4", url, silent = true)))
            } else YoutubeDLRequest(url)
            sourceMetadata.forEach { (field, value) ->
                // The prefix makes the source a literal template rather than a field reference.
                request.addOption("--parse-metadata", "fixture $value:^fixture (?P<$field>.+)$")
            }
            YtDlpOptions.build(kind, workDir).forEach { (name, value) ->
                if (value == null) request.addOption(name) else request.addOption(name, value)
            }
            val progress = mutableListOf<Float>()
            runBlocking {
                YtDlpRuntime.use(context) { runtime ->
                    FFmpeg.getInstance().init(context)
                    runtime.execute(request, "test-$kind") { p, _, _ -> progress += p }
                }
            }

            assertTrue("expected progress callbacks", progress.isNotEmpty())
            assertEquals(100f, progress.max(), 0.01f)

            val output = OutputFiles.pickResult(workDir)
            assertNotNull("yt-dlp produced no file", output)
            assertEquals(expectedExtension, output!!.extension)

            val store = MediaStoreSaver(context)
            val id = UUID.randomUUID().toString().replace("-", "").take(11)
            val namedOutput = File(workDir, "Library test [$id].$expectedExtension")
            output.copyTo(namedOutput)
            val saved = store.save(namedOutput, kind)
            var replacement: MediaStoreSaver.Saved? = null
            try {
                assertEquals(expectedFolder, saved.location)
                // Videos saved through Downloads are still addressed and listed as owned Video.Media rows.
                val collection = if (kind == MediaKind.VIDEO) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    else MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                assertEquals(collection.path, saved.uri.path!!.substringBeforeLast('/'))
                assertTrue(context.contentResolver.getType(saved.uri)!!.startsWith(if (kind == MediaKind.VIDEO) "video/" else "audio/"))
                val size = context.contentResolver.query(
                    saved.uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null,
                )!!.use { c -> c.moveToFirst(); c.getLong(0) }
                assertEquals(output.length(), size)
                val listed = checkNotNull(store.findSaved(saved.uri))
                assertEquals(saved.mimeType, listed.mimeType)
                val resolution = if (kind == MediaKind.VIDEO) "640 × 360" else null
                assertEquals(resolution, saved.resolution)
                assertEquals(resolution, listed.resolution)
                checkSharedFile(listed, namedOutput)
                assertEquals(saved.uri, store.findSaved(kind, id).single().uri)
                val otherFormat = if (kind == MediaKind.VIDEO) MediaKind.AUDIO else MediaKind.VIDEO
                assertTrue(store.findSaved(otherFormat, id).isEmpty())
                if (kind == MediaKind.VIDEO || expectedTags[MediaMetadataRetriever.METADATA_KEY_TITLE] == "Sample Song") {
                    checkCustomSave(store, listed, namedOutput, id)
                }
                if (expectedTags.isNotEmpty()) {
                    MediaMetadataRetriever().use { retriever ->
                        retriever.setDataSource(context, listed.uri)
                        expectedTags.forEach { (key, value) -> assertEquals(value, retriever.extractMetadata(key)) }
                    }
                    assertEquals(expectedTags[MediaMetadataRetriever.METADATA_KEY_TITLE], listed.title)
                    assertEquals(expectedTags[MediaMetadataRetriever.METADATA_KEY_ARTIST], listed.artist)
                    // Open and Share in the download queue use this result, so it needs the tags too.
                    assertEquals(listed.title, saved.title)
                    assertEquals(listed.artist, saved.artist)
                }
                if (kind == MediaKind.VIDEO) {
                    replacement = store.save(namedOutput, kind, replace = listOf(listed))
                    val replaced = store.findSaved(kind, id).single()
                    assertEquals(replacement.uri, replaced.uri)
                    assertEquals(null, store.findSaved(saved.uri))
                }
            } finally {
                // A replaced row is already gone, and deleting it again throws.
                setOfNotNull(saved.uri, replacement?.uri).forEach { runCatching { context.contentResolver.delete(it, null, null) } }
            }
            assertEquals(null, store.findSaved((replacement ?: saved).uri))
        } finally {
            workDir.deleteRecursively()
        }
    }


    @Test
    fun videoQualityPrefersTheHighestEligibleHeightAndNeverGoesAboveIt() = runBlocking {
        val workDir = File(context.cacheDir, "quality-test-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val formats = listOf(
                videoFormat("compatible360", 360, "mp4"),
                videoFormat("webm540", 540, "webm"),
                videoFormat("webm1080", 1080, "webm"),
                videoFormat("mp4_2160", 2160, "mp4"),
                videoFormat("unknownHeight", null, "mp4"),
            )
            val expected = mapOf(
                VideoQuality.AUTO to "compatible360",
                VideoQuality.P480 to "compatible360",
                VideoQuality.P720 to "webm540",
                VideoQuality.P1080 to "webm1080",
            )
            YtDlpRuntime.use(context) { runtime ->
                expected.forEach { (quality, formatId) ->
                    val request = videoRequest(workDir, formats).apply {
                        YtDlpOptions.build(MediaKind.VIDEO, workDir, quality).forEach { (name, value) ->
                            if (value == null) addOption(name) else addOption(name, value)
                        }
                        addOption("--simulate")
                        addOption("--print", "format_id")
                    }
                    assertEquals(quality.label, formatId, runtime.execute(request).out.trim())
                }
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun videoRequest(workDir: File, formats: List<JSONObject>): YoutubeDLRequest {
        val info = File(workDir, "fixture.json")
        info.writeText(JSONObject().put("id", "sample").put("title", "Sample video")
            .put("formats", JSONArray(formats)).toString())
        return YoutubeDLRequest(emptyList()).addOption("--load-info-json", info.absolutePath)
    }

    private fun videoFormat(id: String, height: Int?, ext: String,
                            url: String = "https://example.invalid/$id.$ext", silent: Boolean = false): JSONObject =
        JSONObject().put("format_id", id).put("url", url).put("height", height).put("ext", ext)
            .put("vcodec", if (ext == "mp4") "avc1" else "vp9")
            .put("acodec", if (silent) "none" else if (ext == "mp4") "mp4a" else "opus")


    private fun checkCustomSave(store: MediaStoreSaver, original: MediaStoreSaver.Saved, source: File, id: String) {
        val subfolder = "${SaveFolders.DEFAULT_SUBFOLDER}/Test/${UUID.randomUUID()}"
        // Custom videos keep the Movies root, which also covers the non-Downloads insert path.
        val root = if (original.kind == MediaKind.VIDEO) VideoRoot.MOVIES.directory else SaveFolders().root(original.kind)
        val saved = store.save(source, original.kind, relativePath = "$root/$subfolder", title = "Custom title")
        try {
            val initial = checkNotNull(store.findSaved(saved.uri))
            assertEquals("$root/$subfolder", initial.location)
            assertEquals("Custom title [$id].${source.extension}", initial.displayName)
            // MediaStore reads the title from the file's own tags, which the app writes before saving.
            assertEquals(original.title, initial.title)
            assertEquals(setOf(original.uri, saved.uri), store.findSaved(original.kind, id).map { it.uri }.toSet())
        } finally {
            context.contentResolver.delete(saved.uri, null, null)
        }
    }

    private fun checkSharedFile(file: MediaStoreSaver.Saved, expected: File) {
        val uri = SharedMediaProvider.uriFor(context, file)
        val resolver = context.contentResolver
        assertEquals(file.displayName, uri.lastPathSegment)
        assertEquals(file.mimeType, resolver.getType(uri))
        requireNotNull(resolver.query(uri, null, null, null, null)).use {
            assertTrue(it.moveToFirst())
            assertEquals(expected.name, it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            assertEquals(expected.length(), it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE)))
        }
        val header = DataInputStream(requireNotNull(resolver.openInputStream(uri))).use {
            ByteArray(32).also(it::readFully)
        }
        assertArrayEquals(DataInputStream(expected.inputStream()).use { ByteArray(32).also(it::readFully) }, header)
    }


    @Test
    fun downloaderAllowsTwoRuntimeUsersAtTheSameTime() = runBlocking {
        val bothStarted = CountDownLatch(2)
        val users = List(2) {
            async(Dispatchers.IO) {
                YtDlpRuntime.use(context) {
                    bothStarted.countDown()
                    assertTrue("The other download could not acquire the runtime", bothStarted.await(5, TimeUnit.SECONDS))
                }
            }
        }
        users.forEach { it.await() }
    }

    @Test
    fun videoDownloadIsSavedToDownload() =
        downloadAndSave(VIDEO_CLIP, MediaKind.VIDEO, "mp4", "Download/${SaveFolders.DEFAULT_SUBFOLDER}")

    /**
     * YouTube serves most videos as separate picture and sound files, which FFmpeg puts together in one
     * MP4 file: H.264 with AAC, and also VP9 with Opus when a chosen quality only exists like that.
     */
    @Test
    fun separateVideoAndAudioAreMergedIntoOneMp4() {
        val tone = arrayOf("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=3")
        val picture = arrayOf("-f", "lavfi", "-i", "testsrc2=size=320x180:rate=12:duration=3", "-pix_fmt", "yuv420p")
        Fixtures.video(context, fixtures, "merge-video", seconds = 3, width = 320, height = 180, silent = true)
        Fixtures.song(context, fixtures, "merge-audio", seconds = 3)
        Fixtures.ffmpeg(context, fixtures, *picture, "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8",
            File(fixtures, "merge-video.webm").absolutePath)
        Fixtures.ffmpeg(context, fixtures, *tone, "-c:a", "libopus", File(fixtures, "merge-audio.webm").absolutePath)
        for (name in listOf("merge-video.mp4", "merge-audio.m4a", "merge-video.webm", "merge-audio.webm")) {
            server.serve("/clips/$name", FixtureServer.Response.file(File(fixtures, name), "application/octet-stream"))
        }
        val cases = listOf(
            Triple(VideoQuality.AUTO, "mp4" to "m4a", setOf("video/avc", "audio/mp4a-latm")),
            Triple(VideoQuality.P480, "webm" to "webm", setOf("video/x-vnd.on2.vp9", "audio/opus")),
        )
        for ((quality, source, expected) in cases) {
            val workDir = File(context.cacheDir, "downloads/merge-${UUID.randomUUID()}").apply { mkdirs() }
            try {
                val sound = JSONObject().put("format_id", "sound").put("url", server.url("/clips/merge-audio.${source.second}"))
                    .put("ext", source.second).put("vcodec", "none").put("acodec", if (source.second == "m4a") "mp4a" else "opus")
                val formats = listOf(sound, videoFormat("picture", 180, source.first,
                    server.url("/clips/merge-video.${source.first}"), silent = true))
                run(videoRequest(workDir, formats), YtDlpOptions.build(MediaKind.VIDEO, workDir, quality))
                val output = checkNotNull(OutputFiles.pickResult(workDir)) { "yt-dlp produced no file" }
                assertEquals("mp4", output.extension)
                assertEquals(expected, trackTypes(output))
            } finally {
                workDir.deleteRecursively()
            }
        }
    }

    /** yt-dlp reads a file's codecs with FFprobe, and only falls back to FFmpeg when it can't find it. */
    @Test
    fun ytDlpReadsCodecsWithTheBundledFfprobe() {
        val workDir = File(context.cacheDir, "downloads/probe-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val log = run(YoutubeDLRequest(AUDIO_CLIP), YtDlpOptions.build(MediaKind.AUDIO, workDir) + ("--verbose" to null))
            // Older versions name both programs "ffmpeg" in this line, so only the program itself counts.
            val commands = log.lines().filter { " command line: " in it }
            assertTrue("yt-dlp did not run FFprobe:\n$log", commands.any { "libffprobe.so" in it && "-show_streams" in it })
            val output = checkNotNull(OutputFiles.pickResult(workDir)) { "yt-dlp produced no file" }
            assertEquals("m4a", output.extension)
            assertEquals(setOf("audio/mp4a-latm"), trackTypes(output))
        } finally {
            workDir.deleteRecursively()
        }
    }

    /** Runs yt-dlp and returns everything it printed. */
    private fun run(request: YoutubeDLRequest, options: List<Pair<String, String?>>): String = runBlocking {
        options.forEach { (name, value) -> if (value == null) request.addOption(name) else request.addOption(name, value) }
        YtDlpRuntime.use(context) { runtime ->
            YtDlpRuntime.initFfmpeg(context)
            runtime.execute(request).let { it.out + "\n" + it.err }
        }
    }

    private fun trackTypes(file: File): Set<String> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            return (0 until extractor.trackCount).map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!! }.toSet()
        } finally {
            extractor.release()
        }
    }

    @Test
    fun audioIsConvertedAndTaggedFromTheVideoTitleWhenSourceTagsAreMissing() =
        downloadAndSave(
            AUDIO_CLIP, MediaKind.AUDIO, "m4a", "Music/${SaveFolders.DEFAULT_SUBFOLDER}",
            sourceMetadata = mapOf("title" to "Sample Artist - Sample Song (Official Audio)"),
            expectedTags = mapOf(
                MediaMetadataRetriever.METADATA_KEY_TITLE to "Sample Song",
                MediaMetadataRetriever.METADATA_KEY_ARTIST to "Sample Artist",
            ),
        )

    @Test
    fun structuredSongTagsTakePriorityOverGuesses() =
        downloadAndSave(
            AUDIO_CLIP, MediaKind.AUDIO, "m4a", "Music/${SaveFolders.DEFAULT_SUBFOLDER}",
            sourceMetadata = mapOf(
                "title" to "Guessed Artist - Guessed Song",
                "artist" to "Credited Artist",
                "track" to "Credited Song",
                "album" to "Sample Album",
                "release_year" to "2020",
            ),
            expectedTags = mapOf(
                MediaMetadataRetriever.METADATA_KEY_TITLE to "Credited Song",
                MediaMetadataRetriever.METADATA_KEY_ARTIST to "Credited Artist",
                MediaMetadataRetriever.METADATA_KEY_ALBUM to "Sample Album",
                MediaMetadataRetriever.METADATA_KEY_YEAR to "2020",
            ),
        )

    @Test
    fun playlistPreviewShowsTitlesAndUsesOnlyYoutubeVideoIds() {
        val playlist = Playlist.parse("""
            {"entries":[
                {"id":"aaaaaaaaaaa","title":"First song","url":"https://example.com/other"},
                null,
                {"id":"PL-nested","title":"Nested playlist"},
                {"id":"bbbbbbbbbbb","title":"Second song"}
            ]}
        """.trimIndent())

        assertEquals(listOf("First song", "Item 2", "Nested playlist", "Second song"), playlist.entries.mapIndexed { index, it -> it.name(index, AppWords(context)) })
        assertEquals(setOf(0, 3), playlist.selected(MediaKind.AUDIO))
        assertEquals(listOf("https://www.youtube.com/watch?v=bbbbbbbbbbb"), playlist.toggle(0, MediaKind.AUDIO)
            .selectedIndexed(MediaKind.AUDIO).map { it.second.url })
    }
}
