package io.takasoft.tanukidownloader

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Settings and download history survive an app update, and a backup and restore. The steps run in
 * separate instrumentation calls around `adb install -r` or a `bmgr` restore, chosen with the
 * `tanukiPersistence` argument: `seed`, then `verifyUpdate`, or `removeSong` and `verifyRestore`, then
 * `clean`. The release gate runs all of them. Without the argument the test is skipped, so regular
 * device test runs never change settings.
 */
@SeparateRun
@RunWith(AndroidJUnit4::class)
class PersistenceAcrossInstallTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @get:Rule val artifacts = FailureArtifacts(instrumentation)
    private val step = InstrumentationRegistry.getArguments().getString("tanukiPersistence")

    @Test
    fun settingsAndHistorySurvive() = runBlocking<Unit> {
        assumeTrue("Run with -e tanukiPersistence <step>", step != null)
        when (step) {
            "seed" -> seed()
            "verifyUpdate" -> verify(sameInstall = true)
            "verifyRestore" -> verify(sameInstall = false)
            "removeSong" -> removeSong()
            "clean" -> clean()
            else -> error("Unknown step $step")
        }
    }

    private suspend fun seed() {
        withViewModel { vm ->
            instrumentation.runOnMainSync {
                vm.setKind(MediaKind.AUDIO)
                vm.setVideoQuality(VideoQuality.P480)
                vm.setParallelDownloads(2)
                MediaKind.entries.forEach { vm.setFolder(it, FOLDERS.of(it)) }
                vm.setPreviewShared(true)
                vm.setPreviewPasted(false)
                vm.setPreviewSearch(true)
                vm.setQueueLinks(true)
                vm.setStartOnWifi(false)
            }
        }
        DownloadHistoryStore(File(context.filesDir, DownloadHistory.FILE_NAME))
            .write(DownloadHistoryDeviceTest.seedRecords() + keptRecord(saveSong()) + waitingRecord())
        // The opposite of their defaults too. Without the daily check, nothing here asks GitHub.
        context.getSharedPreferences("download_settings", Context.MODE_PRIVATE).edit()
            .putBoolean(Updates.DAILY, false).putBoolean(Updates.TESTS, true).commit()
        flushPreferences()
    }

    private suspend fun verify(sameInstall: Boolean) {
        withViewModel { vm ->
            withTimeout(10_000) { vm.savedFilesChecked.await() }
            val state = vm.state.value
            assertEquals(MediaKind.AUDIO, state.kind)
            assertEquals(VideoQuality.P480, state.videoQuality)
            assertEquals(2, state.parallelDownloads)
            assertEquals(FOLDERS, state.folders)
            // The link settings are the opposite of their defaults, so a lost value shows up.
            assertEquals(true, state.previewShared)
            assertEquals(false, state.previewPasted)
            assertEquals(true, state.previewSearch)
            assertEquals(true, state.queueLinks)
            assertEquals(false, state.startOnWifi)
            instrumentation.runOnMainSync {
                val updates = Updates.get(context).state.value
                assertEquals(false to true, updates.daily to updates.tests)
            }
            val byId = state.downloads.associateBy { it.id }
            assertEquals(Phase.Waiting, byId.getValue(WAITING_ID).phase)
            val done = byId.getValue(DownloadHistoryDeviceTest.DONE_ID)
            assertEquals("History test song", done.title)
            assertEquals(Phase.Done, done.phase)
            assertEquals(true, done.fileMissing)
            // It was running when the app was replaced, so it waits for Retry.
            assertEquals(Phase.Interrupted, byId.getValue(DownloadHistoryDeviceTest.RUNNING_ID).phase)
            val kept = byId.getValue(KEPT_ID)
            if (sameInstall) {
                // The update keeps ownership, so the saved file is still found and can be opened.
                assertEquals(false, kept.fileMissing)
                assertEquals(SONG_FILE, checkNotNull(kept.saved).displayName)
            } else {
                // A reinstall can't open files the earlier installation saved. The record stays, and
                // a new download saves a fresh copy.
                assertEquals(Phase.Done, kept.phase)
            }
        }
    }

    /** A reinstalled app can't delete the old installation's song, so the restore check removes it first. */
    private fun removeSong() {
        val store = MediaStoreSaver(context)
        for (file in store.findSaved(MediaKind.AUDIO, "persistTst1")) context.contentResolver.delete(file.uri, null, null)
    }

    private suspend fun clean() {
        withViewModel { vm ->
            vm.state.value.downloads.firstOrNull { it.id == KEPT_ID }?.saved?.let { file ->
                // Only possible while this installation owns it. A reinstalled app can't delete it.
                try {
                    context.contentResolver.delete(file.uri, null, null)
                } catch (_: SecurityException) {
                }
            }
            instrumentation.runOnMainSync {
                vm.setKind(MediaKind.VIDEO)
                vm.setVideoQuality(VideoQuality.AUTO)
                vm.setParallelDownloads(DownloadViewModel.DEFAULT_PARALLEL)
                MediaKind.entries.forEach(vm::useDefaultFolder)
                vm.setPreviewShared(DownloadViewModel.DEFAULT_PREVIEW_SHARED)
                vm.setPreviewPasted(DownloadViewModel.DEFAULT_PREVIEW_PASTED)
                vm.setPreviewSearch(DownloadViewModel.DEFAULT_PREVIEW_SEARCH)
                vm.setQueueLinks(DownloadViewModel.DEFAULT_QUEUE_LINKS)
                vm.setStartOnWifi(DownloadViewModel.DEFAULT_START_ON_WIFI)
                vm.remove(DownloadHistoryDeviceTest.DONE_ID)
                vm.remove(DownloadHistoryDeviceTest.RUNNING_ID)
                vm.remove(KEPT_ID)
                vm.remove(WAITING_ID)
                Updates.get(context).setTests(false)
            }
            Thread.sleep(500)
        }
        context.getSharedPreferences("download_settings", Context.MODE_PRIVATE).edit().remove(Updates.DAILY).remove(Updates.TESTS).commit()
        flushPreferences()
    }

    private suspend fun withViewModel(block: suspend (DownloadViewModel) -> Unit) {
        val store = ViewModelStore()
        var vm: DownloadViewModel? = null
        instrumentation.runOnMainSync {
            val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(context.applicationContext as Application)
            vm = ViewModelProvider(store, factory)[DownloadViewModel::class.java]
        }
        try {
            withTimeout(10_000) { checkNotNull(vm).historyLoaded.await() }
            block(checkNotNull(vm))
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            // Nothing else may write the history while the test does.
            forgetApp()
        }
    }

    /** apply() writes later. A commit() returns once every earlier write of that file is on disk. */
    private fun flushPreferences() {
        context.getSharedPreferences("download_settings", Context.MODE_PRIVATE).edit().commit()
    }

    /** Saves a small stand-in song in the default audio folder, as a download would. */
    private fun saveSong(): MediaStoreSaver.Saved {
        val staged = File(context.cacheDir, SONG_FILE)
        staged.writeBytes(ByteArray(4096) { (it % 251).toByte() })
        try {
            return MediaStoreSaver(context).save(staged, MediaKind.AUDIO)
        } finally {
            staged.delete()
        }
    }

    private fun keptRecord(file: MediaStoreSaver.Saved): DownloadRecord {
        val url = "https://youtu.be/persistTst1"
        return DownloadHistoryDeviceTest.seedRecords().first().copy(
            id = KEPT_ID, url = url, title = null,
            request = DownloadRequest(listOf(DownloadSource(url, null)),
                DownloadOptions(MediaKind.AUDIO, VideoQuality.AUTO, false, SaveFolders().audio)),
            file = SavedFileRecord(file.uri.toString(), file.displayName, file.mimeType, file.location, file.kind,
                file.title, file.artist, file.album, file.resolution),
        )
    }

    /** Added to the queue. "Start on Wi-Fi" is off, so only Start would run it. */
    private fun waitingRecord() = DownloadHistoryDeviceTest.seedRecords().last().copy(id = WAITING_ID, url = "https://youtu.be/ccccccccccc",
        request = DownloadRequest(listOf(DownloadSource("https://youtu.be/ccccccccccc", null)), DownloadOptions(MediaKind.VIDEO, VideoQuality.AUTO, false, SaveFolder("Download/TanukiDownloader"))),
        phase = Phase.Waiting)

    private companion object {
        const val WAITING_ID = "history-test-waiting"
        const val SONG_FILE = "Kept song [persistTst1].m4a"
        const val KEPT_ID = "history-test-kept"
        val FOLDERS = SaveFolders(SaveFolder("Music/PracticeSongs"), SaveFolder("Download/PracticeClips"))
    }
}
