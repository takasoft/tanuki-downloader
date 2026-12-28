package io.takasoft.tanukidownloader

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The real view model reads the saved history, brings running work back as interrupted, marks files
 * that are gone, and writes every change back. The app's own history file is kept and put back.
 */
@RunWith(AndroidJUnit4::class)
class DownloadHistoryDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @get:Rule val artifacts = FailureArtifacts(instrumentation)
    private val file = File(context.filesDir, DownloadHistory.FILE_NAME)

    @Test
    fun historyIsRestoredAndEveryChangeIsSaved() = runBlocking<Unit> {
        val original = file.takeIf { it.isFile }?.readBytes()
        val store = ViewModelStore()
        try {
            val seeded = seedRecords()
            DownloadHistoryStore(file).write(seeded)
            val vm = newViewModel(store)
            withTimeout(10_000) { vm.historyLoaded.await() }

            val running = waitFor { vm.state.value.downloads.firstOrNull { it.id == RUNNING_ID } }
            assertEquals(Phase.Interrupted, running.phase)
            assertTrue(running.canRetry)
            // The saved file in the seeded history doesn't exist on this device.
            val done = waitFor { vm.state.value.downloads.firstOrNull { it.id == DONE_ID && it.fileMissing } }
            assertEquals("Saved to Music/TanukiDownloader", done.status)

            // Each change reaches the file: removing one item, then clearing the rest of the history.
            instrumentation.runOnMainSync { vm.remove(RUNNING_ID) }
            waitFor { DownloadHistoryStore(file).read().map { it.id }.takeIf { it == listOf(DONE_ID) } }
            instrumentation.runOnMainSync { vm.clearFinished() }
            waitFor { DownloadHistoryStore(file).read().takeIf { it.isEmpty() } }
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            // A write that had already started finishes on its own thread before the file is put back.
            Thread.sleep(500)
            if (original != null) file.writeBytes(original) else file.delete()
        }
    }

    private fun newViewModel(store: ViewModelStore): DownloadViewModel {
        var vm: DownloadViewModel? = null
        instrumentation.runOnMainSync {
            val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(context.applicationContext as Application)
            vm = ViewModelProvider(store, factory)[DownloadViewModel::class.java]
        }
        return checkNotNull(vm)
    }

    private fun <T : Any> waitFor(read: () -> T?): T {
        val end = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end) {
            read()?.let { return it }
            Thread.sleep(100)
        }
        return checkNotNull(read()) { "timed out" }
    }

    companion object {
        const val DONE_ID = "history-test-done"
        const val RUNNING_ID = "history-test-running"

        /** A finished song whose file is not on the device, and a video download that was running. */
        internal fun seedRecords(): List<DownloadRecord> {
            val options = DownloadOptions(MediaKind.AUDIO, VideoQuality.AUTO, false, "Music/TanukiDownloader")
            val done = DownloadRecord(
                id = DONE_ID, url = "https://youtu.be/aaaaaaaaaaa", kind = MediaKind.AUDIO,
                videoQuality = VideoQuality.AUTO, itemCount = 1, title = "History test song",
                request = DownloadRequest(listOf(DownloadSource("https://youtu.be/aaaaaaaaaaa", "History test song")),
                    options),
                phase = Phase.Done, status = "Saved to Music/TanukiDownloader", error = null, errorDetail = null,
                file = SavedFileRecord("content://media/external_primary/audio/media/987654321",
                    "History test song [aaaaaaaaaaa].m4a", "audio/mp4", "Music/TanukiDownloader", MediaKind.AUDIO,
                    "History test song", null, null, null),
                fileMissing = false, savedCount = 0, skippedCount = 0, failedCount = 0,
                createdAt = 1_766_000_000_000, finishedAt = 1_766_000_030_000,
            )
            val running = done.copy(id = RUNNING_ID, url = "https://youtu.be/bbbbbbbbbbb", kind = MediaKind.VIDEO,
                title = null, phase = Phase.Downloading, status = "Downloading 40.0%", file = null,
                request = DownloadRequest(listOf(DownloadSource("https://youtu.be/bbbbbbbbbbb", null)),
                    options.copy(kind = MediaKind.VIDEO, relativePath = "Download/TanukiDownloader")),
                finishedAt = null)
            return listOf(done, running)
        }
    }
}
