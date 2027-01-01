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
        folder = SaveFolder("Music/TanukiDownloader"), playlistTitle = "Morning mix")
    private val sources = listOf(DownloadSource("https://youtu.be/aaaaaaaaaaa", "First", "Someone", "Album", position = 1),
        DownloadSource("https://youtu.be/bbbbbbbbbbb", null, position = 3))
    private val done = DownloadRecord(
        id = "done", url = "https://www.youtube.com/playlist?list=PL123", kind = MediaKind.AUDIO,
        videoQuality = VideoQuality.AUTO, itemCount = 2, title = "Morning mix", request = DownloadRequest(sources, options),
        phase = Phase.Done, note = Note.COUNTED, problem = null, errorDetail = null,
        file = SavedFileRecord("content://media/external_primary/audio/media/7", "First [aaaaaaaaaaa].m4a",
            "audio/mp4", "Music/TanukiDownloader", MediaKind.AUDIO, "First", "Someone", null, null),
        fileMissing = true, savedCount = 2, skippedCount = 0, failedCount = 0,
        createdAt = 1_766_000_000_000, finishedAt = 1_766_000_060_000,
    )
    private val failed = done.copy(id = "failed", url = "https://youtu.be/ccccccccccc", kind = MediaKind.VIDEO,
        videoQuality = VideoQuality.P720, itemCount = 1, title = null, request = null, phase = Phase.Failed,
        note = null, problem = Problem.UNAVAILABLE, errorDetail = "ERROR: [youtube] gone", file = null,
        fileMissing = false, savedCount = 0, finishedAt = null)

    /** The status in [words]. A saved file needs Android, and the status doesn't. */
    private fun status(record: DownloadRecord, words: Words = FileWords.english) = EntryDetails.status(record.copy(file = null).toItem(), words)

    @Test fun recordsSurviveARoundTrip() {
        val detailed = failed.copy(id = "details", source = LinkSource.SEARCH, pageTitle = "Page title", channel = "Channel",
            durationMs = 225_000, sizeBytes = 48_000_000, file = done.file!!.copy(durationMs = 224_870, sizeBytes = 5_200_000))
        val records = listOf(done, detailed, failed.copy(id = "step", errorStep = FailedStep.CONVERT, source = LinkSource.CONVERTED))
        assertEquals(records, DownloadHistory.decode(DownloadHistory.encode(records)))
        val json = JSONObject(DownloadHistory.encode(records))
        assertEquals(DownloadHistory.VERSION, json.getInt("version"))
        assertEquals(3, json.getJSONArray("items").length())
    }

    /** What a chosen folder adds is kept, and entries of older versions, which have none of it, mean the same as before. */
    @Test fun chosenFoldersAreKept() {
        val tree = "content://com.android.externalstorage.documents/tree/1A2B-3C4D%3AClips"
        val chosen = done.copy(request = DownloadRequest(sources, options.copy(folder = SaveFolder("SD_CARD:Clips", tree))),
            file = done.file!!.copy(uri = "$tree/document/1A2B-3C4D%3AClips%2FFirst%20%5Baaaaaaaaaaa%5D.m4a", location = "SD_CARD:Clips", own = false),
            folderProblem = FolderProblem.FULL)
        assertEquals(listOf(chosen), DownloadHistory.decode(DownloadHistory.encode(listOf(chosen))))
        val plain = DownloadHistory.encode(listOf(done))
        for (name in listOf("tree", "own", "folderProblem")) assertFalse(name, "\"$name\"" in plain)
    }

    /** The saved songs that only get a playlist's name are kept with the entry, also when nothing downloads. */
    @Test fun songsThatOnlyGetThePlaylistsNameAreKept() {
        val named = listOf(DownloadSource("https://youtu.be/ccccccccccc", null, position = 2))
        val some = done.copy(request = DownloadRequest(sources, options, named), namedCount = 1, unnamedCount = 2)
        val all = done.copy(id = "all", itemCount = 0, savedCount = 0, note = null, request = DownloadRequest(emptyList(), options, named), namedCount = 1)
        assertEquals(listOf(some, all), DownloadHistory.decode(DownloadHistory.encode(listOf(some, all))))
        val empty = done.copy(id = "empty", request = DownloadRequest(emptyList(), options))
        assertEquals(null, DownloadHistory.decode(DownloadHistory.encode(listOf(empty))).single().request)
        assertFalse("\"named" in DownloadHistory.encode(listOf(done)))
    }

    @Test fun waitingAndRunningItemsComeBackInterruptedAndNeverRestart() {
        val running = failed.copy(id = "running", phase = Phase.Downloading, problem = null)
        val queued = failed.copy(id = "queued", phase = Phase.Queued, problem = null)
        val partial = done.copy(id = "partial", phase = Phase.Downloading, note = Note.NAMING, savedCount = 1, finishedAt = null)
        val cancelling = failed.copy(id = "cancelling", phase = Phase.Cancelling, problem = null)
        val store = DownloadHistoryStore(File(tmp.root, DownloadHistory.FILE_NAME))
        store.write(listOf(done, running, queued, partial, cancelling))

        val restored = store.read().associateBy { it.id }
        assertEquals(done, restored.getValue("done"))
        assertEquals(Phase.Interrupted, restored.getValue("running").phase)
        assertEquals("Interrupted", status(restored.getValue("running")))
        assertEquals(Phase.Interrupted, restored.getValue("queued").phase)
        assertEquals("Interrupted. Saved 1 of 2.", status(restored.getValue("partial")))
        assertEquals(Phase.Cancelled, restored.getValue("cancelling").phase)
        // Interrupted items can be retried or removed, and count as history for Clear finished.
        val item = DownloadItem("i", "u", MediaKind.AUDIO, 1, phase = Phase.Interrupted,
            request = DownloadRequest(sources.take(1), options))
        assertTrue(item.finished && item.canRetry && item.canRemove && !item.canCancel)
    }

    @Test fun waitingItemsAndDownloadsThatWifiStartedKeepWaiting() {
        val waiting = done.copy(id = "waiting", phase = Phase.Waiting, note = null, finishedAt = null,
            savedCount = 1, doneSources = setOf(1))
        val running = waiting.copy(id = "running", phase = Phase.Downloading, onWifi = true, failedCount = 1)
        val cancelling = running.copy(id = "cancelling", phase = Phase.Cancelling)
        val unusable = waiting.copy(id = "unusable", request = null)
        val store = DownloadHistoryStore(File(tmp.root, DownloadHistory.FILE_NAME))
        store.write(listOf(waiting, running, cancelling, unusable))
        val restored = store.read().associateBy { it.id }
        assertEquals(waiting, restored.getValue("waiting"))
        // It may start again on Wi-Fi, and skips the song that it had saved.
        assertEquals(waiting.copy(id = "running"), restored.getValue("running"))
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
            transfer = Transfer(null, false, 9))
        val other = DownloadItem("b", "u", MediaKind.VIDEO, 1, phase = Phase.Done)
        val before = listOf(item, other)
        assertTrue(DownloadHistory.samePersisted(before, listOf(item.copy(progress = 55f, transfer = Transfer(5_200_000, true, 4), note = Note.NAMING), other)))
        assertFalse(DownloadHistory.samePersisted(before, listOf(item.copy(phase = Phase.Saving), other)))
        assertFalse(DownloadHistory.samePersisted(before, listOf(item, other.copy(note = Note.EXISTING))))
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

    /** 2026.12.30-1914 and 2026.12.31-1333 save the same. The file is from their own code and has every sentence they wrote. */
    @Test fun listsFromReleasedVersionsFollowTheLanguage() {
        val old = checkNotNull(javaClass.getResource("/history-2026.12.30-1914-to-2026.12.31-1333.json")).readText()
        val file = File(tmp.root, DownloadHistory.FILE_NAME).apply { writeText(old) }
        val records = DownloadHistoryStore(file).read()
        assertEquals(JSONObject(old).getJSONArray("items").length(), records.size)
        val byId = records.associateBy { it.id }

        // Failures are named after their problem.
        val failures = records.filter { it.id == it.id.uppercase() }
        assertEquals(35, failures.size)
        for (failure in failures) assertEquals(failure.id, failure.problem?.name)
        assertEquals(Problem.UNAVAILABLE, byId.getValue("playlist-mixed").problem)
        // yt-dlp's own words stay. The app's sentence isn't repeated as its details.
        assertTrue(byId.getValue("DROPPED").errorDetail!!.startsWith("ERROR: [download] Got error"))
        assertEquals(null, byId.getValue("NO_SOUND").errorDetail)
        assertEquals(setOf("playlist-mixed", "playlist-none"), records.filter { it.problem != null }.map { it.id }.toSet() - failures.map { it.id }.toSet())

        val expected = mapOf(
            "saved-video" to listOf("Saved", "保存済み", "Guardada"),
            "existing" to listOf("Already downloaded", "ダウンロード済み", "Ya estaba descargado"),
            "existing-song" to listOf("Already saved as audio", "音声として保存済み", "Ya estaba guardado como audio"),
            "duplicate" to listOf("Already downloading", "すでにダウンロード中", "Ya se está descargando"),
            "playlist" to listOf("Saved 3 of 3.", "3件中3件を保存しました。", "Guardados: 3 de 3."),
            "playlist-mixed" to listOf("Saved 2 of 4. Skipped 1 already saved or downloading. 1 failed.",
                "4件中2件を保存しました。保存済みまたはダウンロード中の1件をスキップしました。1件が失敗しました。",
                "Guardados: 2 de 4. Omitidos (ya guardados o en descarga): 1. Con error: 1."),
            "playlist-none" to listOf("Saved 0 of 3. 3 failed.", "3件中0件を保存しました。3件が失敗しました。", "Guardados: 0 de 3. Con error: 3."),
            "playlist-named" to listOf(null, null, null),
            "OLD_COPY" to listOf("Saved the new copy.", "新しいファイルを保存しました。", "Se guardó la copia nueva."),
            "DRM" to listOf("Failed", "失敗しました", "Fallida"),
            "cancelled" to listOf("Cancelled", "キャンセルしました", "Cancelada"),
            "cancelled-playlist" to listOf("Cancelled. Saved 1 of 3.", "キャンセルしました。3件中1件を保存しました。", "Cancelada. Guardados: 1 de 3."),
            "interrupted-playlist" to listOf("Interrupted. Saved 2 of 5.", "中断しました。5件中2件を保存しました。", "Interrumpida. Guardados: 2 de 5."),
            "queued" to listOf("Interrupted", "中断しました", "Interrumpida"),
            "running" to listOf("Interrupted", "中断しました", "Interrumpida"),
            "running-on-wifi" to listOf("Waiting for Wi-Fi.", "Wi-Fi接続を待っています。", "Esperando una conexión Wi-Fi."),
            "cancelling" to listOf("Cancelled", "キャンセルしました", "Cancelada"),
            // Those versions kept it from starting on the Wi-Fi that it was added on.
            "waiting-playlist" to listOf("Waiting for Wi-Fi. 1 of 3 done.", "Wi-Fi接続を待っています。3件中1件が完了。", "Esperando una conexión Wi-Fi. Listos: 1 de 3."),
        )
        for ((id, texts) in expected) assertEquals(id, texts, FileWords.all.map { status(byId.getValue(id), it) })

        // From now on it is saved without sentences, and reads the same.
        val again = DownloadHistory.encode(records)
        assertEquals(records, DownloadHistory.decode(again))
        assertFalse("\"status\"" in again || "\"error\"" in again)
    }

    @Test fun aProblemThatIsNotKnownIsKept() {
        val json = JSONObject(DownloadHistory.encode(listOf(failed, failed)))
        val items = json.getJSONArray("items")
        // From a newer version, and a sentence that no released version wrote.
        items.getJSONObject(0).put("problem", "SOMETHING_NEW").put("note", "LATER")
        items.getJSONObject(1).apply { remove("problem"); remove("errorDetail") }.put("status", "Failed").put("error", "Odd failure")
        assertEquals(listOf(failed.copy(problem = Problem.UNKNOWN), failed.copy(problem = Problem.UNKNOWN, errorDetail = "Odd failure")),
            DownloadHistory.decode(json.toString()))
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
