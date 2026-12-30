package io.takasoft.tanukidownloader

import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadHistoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private val options = DownloadOptions(MediaKind.AUDIO, VideoQuality.AUTO, overwrite = true,
        relativePath = "Music/TanukiDownloader", playlistTitle = "Morning mix")
    private val sources = listOf(DownloadSource("https://youtu.be/aaaaaaaaaaa", "First", "Someone", "Album", position = 1),
        DownloadSource("https://youtu.be/bbbbbbbbbbb", null, position = 3))
    private val done = DownloadRecord(
        id = "done", url = "https://www.youtube.com/playlist?list=PL123", kind = MediaKind.AUDIO,
        videoQuality = VideoQuality.AUTO, itemCount = 2, title = "Morning mix", request = DownloadRequest(sources, options),
        phase = Phase.Done, status = "Saved 2 of 2.", error = null, errorDetail = null,
        file = SavedFileRecord("content://media/external_primary/audio/media/7", "First [aaaaaaaaaaa].m4a",
            "audio/mp4", "Music/TanukiDownloader", MediaKind.AUDIO, "First", "Someone", null, null),
        fileMissing = true, savedCount = 2, skippedCount = 0, failedCount = 0,
        createdAt = 1_766_000_000_000, finishedAt = 1_766_000_060_000,
    )
    private val failed = done.copy(id = "failed", url = "https://youtu.be/ccccccccccc", kind = MediaKind.VIDEO,
        videoQuality = VideoQuality.P720, itemCount = 1, title = null, request = null, phase = Phase.Failed,
        status = "Failed", error = "Video unavailable", errorDetail = "ERROR: [youtube] gone", file = null,
        fileMissing = false, savedCount = 0, finishedAt = null)

    @Test fun recordsSurviveARoundTrip() {
        val detailed = failed.copy(id = "details", source = LinkSource.SEARCH, pageTitle = "Page title", channel = "Channel",
            durationMs = 225_000, sizeBytes = 48_000_000, file = done.file!!.copy(durationMs = 224_870, sizeBytes = 5_200_000))
        val records = listOf(done, detailed, failed.copy(id = "step", errorStep = FailedStep.CONVERT, source = LinkSource.CONVERTED))
        assertEquals(records, DownloadHistory.decode(DownloadHistory.encode(records)))
        val json = JSONObject(DownloadHistory.encode(records))
        assertEquals(DownloadHistory.VERSION, json.getInt("version"))
        assertEquals(3, json.getJSONArray("items").length())
    }

    /** The saved songs that only get a playlist's name are kept with the entry, also when nothing downloads. */
    @Test fun songsThatOnlyGetThePlaylistsNameAreKept() {
        val named = listOf(DownloadSource("https://youtu.be/ccccccccccc", null, position = 2))
        val some = done.copy(request = DownloadRequest(sources, options, named), namedCount = 1, unnamedCount = 2)
        val all = done.copy(id = "all", itemCount = 0, savedCount = 0, status = "", request = DownloadRequest(emptyList(), options, named), namedCount = 1)
        assertEquals(listOf(some, all), DownloadHistory.decode(DownloadHistory.encode(listOf(some, all))))
        val empty = done.copy(id = "empty", request = DownloadRequest(emptyList(), options))
        assertEquals(null, DownloadHistory.decode(DownloadHistory.encode(listOf(empty))).single().request)
        assertFalse("\"named" in DownloadHistory.encode(listOf(done)))
    }

    @Test fun waitingAndRunningItemsComeBackInterruptedAndNeverRestart() {
        val running = failed.copy(id = "running", phase = Phase.Downloading, status = "Downloading 40.0%", error = null)
        val queued = failed.copy(id = "queued", phase = Phase.Queued, status = "Queued", error = null)
        val partial = done.copy(id = "partial", phase = Phase.Downloading, savedCount = 1, finishedAt = null)
        val cancelling = failed.copy(id = "cancelling", phase = Phase.Cancelling, error = null)
        val store = DownloadHistoryStore(File(tmp.root, DownloadHistory.FILE_NAME))
        store.write(listOf(done, running, queued, partial, cancelling))

        val restored = store.read().associateBy { it.id }
        assertEquals(done, restored.getValue("done"))
        assertEquals(Phase.Interrupted, restored.getValue("running").phase)
        assertEquals("Interrupted", restored.getValue("running").status)
        assertEquals(Phase.Interrupted, restored.getValue("queued").phase)
        assertEquals("Interrupted. Saved 1 of 2.", restored.getValue("partial").status)
        assertEquals(Phase.Cancelled, restored.getValue("cancelling").phase)
        // Interrupted items can be retried or removed, and count as history for Clear finished.
        val item = DownloadItem("i", "u", MediaKind.AUDIO, 1, phase = Phase.Interrupted,
            request = DownloadRequest(sources.take(1), options))
        assertTrue(item.finished && item.canRetry && item.canRemove && !item.canCancel)
    }

    @Test fun waitingItemsAndDownloadsThatWifiStartedKeepWaiting() {
        val waiting = done.copy(id = "waiting", phase = Phase.Waiting, status = "Waiting", heldOn = "4:100", finishedAt = null,
            savedCount = 1, doneSources = setOf(1))
        val running = waiting.copy(id = "running", phase = Phase.Downloading, onWifi = true, heldOn = null, failedCount = 1)
        val cancelling = running.copy(id = "cancelling", phase = Phase.Cancelling)
        val unusable = waiting.copy(id = "unusable", request = null)
        val store = DownloadHistoryStore(File(tmp.root, DownloadHistory.FILE_NAME))
        store.write(listOf(waiting, running, cancelling, unusable))
        val restored = store.read().associateBy { it.id }
        assertEquals(waiting, restored.getValue("waiting"))
        // It may start again on any Wi-Fi, and skips the song that it had saved.
        assertEquals(waiting.copy(id = "running", heldOn = null), restored.getValue("running"))
        assertEquals(Phase.Cancelled, restored.getValue("cancelling").phase)
        assertEquals(Phase.Interrupted, restored.getValue("unusable").phase)
    }

    @Test fun clearFinishedKeepsOnlyWorkInProgress() {
        val items = Phase.entries.map { DownloadItem(it.name, "u", MediaKind.AUDIO, 1, phase = it) }
        val kept = DownloadHistory.clearFinished(items).map { it.phase }
        assertEquals(listOf(Phase.Waiting, Phase.Queued, Phase.Preparing, Phase.Downloading, Phase.Processing, Phase.Saving,
            Phase.Cancelling), kept)
    }

    @Test fun progressTicksDoNotCountAsChanges() {
        val item = DownloadItem("a", "u", MediaKind.VIDEO, 1, phase = Phase.Downloading, progress = 10f,
            status = "Downloading 10.0%")
        val other = DownloadItem("b", "u", MediaKind.VIDEO, 1, phase = Phase.Done, status = "Saved")
        val before = listOf(item, other)
        assertTrue(DownloadHistory.samePersisted(before, listOf(item.copy(progress = 55f, status = "Downloading 55.0%"), other)))
        assertFalse(DownloadHistory.samePersisted(before, listOf(item.copy(phase = Phase.Saving), other)))
        assertFalse(DownloadHistory.samePersisted(before, listOf(item, other.copy(status = "Already downloaded"))))
        assertFalse(DownloadHistory.samePersisted(before, listOf(item)))
    }

    @Test fun newerFormatsLoadWhatThisVersionKnows() {
        val newer = JSONObject(DownloadHistory.encode(listOf(done, failed)))
            .put("version", DownloadHistory.VERSION + 1)
            .put("somethingNew", true)
        val items = newer.getJSONArray("items")
        items.getJSONObject(0).put("futureField", "x")
        // A phase this version doesn't know is safe to show as interrupted.
        items.getJSONObject(1).put("phase", "Paused")
        // A broken entry is dropped without losing the rest.
        items.put(JSONObject().put("id", "broken"))
        val decoded = DownloadHistory.decode(newer.toString())
        assertEquals(listOf(done, failed.copy(phase = Phase.Interrupted)), decoded)
    }

    @Test fun missingFieldsGetDefaults() {
        val minimal = """{"version":1,"items":[{"id":"x","url":"https://youtu.be/ddddddddddd","kind":"VIDEO",
            "phase":"Done","status":"Saved","file":{"uri":"content://media/external/video/media/3",
            "displayName":"Clip [ddddddddddd].mp4","mimeType":"video/mp4","location":"Download/TanukiDownloader",
            "kind":"VIDEO"}}]}"""
        val record = DownloadHistory.decode(minimal).single()
        assertEquals(VideoQuality.AUTO, record.videoQuality)
        assertEquals(1, record.itemCount)
        assertEquals(null, record.request)
        assertEquals(null, record.finishedAt)
        // The first release didn't save these. An unknown source is not taken for any of the known ones.
        assertEquals(null, record.source)
        assertEquals(null, record.durationMs)
        assertEquals(null, record.file!!.sizeBytes)
        val newer = JSONObject(minimal).apply { getJSONArray("items").getJSONObject(0).put("source", "WIDGET") }
        assertEquals(null, DownloadHistory.decode(newer.toString()).single().source)
    }

    @Test(expected = JSONException::class)
    fun filesWithoutAVersionAreRejected() {
        DownloadHistory.decode("""{"items":[]}""")
    }

    @Test fun unreadableFilesAreSetAsideNotOverwritten() {
        val file = File(tmp.root, DownloadHistory.FILE_NAME)
        val store = DownloadHistoryStore(file)
        assertEquals(emptyList<DownloadRecord>(), store.read())
        file.writeText("{ not json")
        assertEquals(emptyList<DownloadRecord>(), store.read())
        assertEquals("{ not json", File(file.path + ".bad").readText())
        assertFalse(file.exists())
        // Writes replace the file whole, and leave no temporary file behind.
        store.write(listOf(done))
        store.write(listOf(done, failed))
        assertEquals(listOf(done, failed), store.read())
        assertFalse(File(file.path + ".tmp").exists())
    }
}
