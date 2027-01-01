package io.takasoft.tanukidownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking

/** Error output captured from yt-dlp 2026.12.12, as youtubedl-android passes it on. */
class ErrorMessagesTest {
    private val english = FileWords.english

    // What yt-dlp prints when a download runs out of retries. The carriage return hid the message.
    private val gaveUp = "WARNING: [youtube] Some formats may be missing\n" +
        "ERROR: \r[download] Got error: 1000 bytes read, 199000 more expected. Giving up after 10 retries\n"

    @Test fun retriesRunningOutKeepsTheMessageAfterTheCarriageReturn() {
        val failure = ErrorMessages.describe(gaveUp, FailedStep.DOWNLOAD)
        assertEquals("ERROR: [download] Got error: 1000 bytes read, 199000 more expected. Giving up after 10 retries",
            failure.detail)
        assertTrue(english.text(failure.problem).startsWith("The connection dropped during the download"))
        val serverError = "ERROR: \r[download] Got error: HTTP Error 503: Service Unavailable. Giving up after 10 retries"
        assertTrue(friendly(serverError).startsWith("The site's server stopped responding"))
    }

    @Test fun aBareErrorFallsBackToEarlierLinesAndNamesTheStep() {
        val raw = "WARNING: [youtube] SIsm0N18AIc: nsig extraction failed\nERROR: \n"
        val failure = ErrorMessages.describe(raw, FailedStep.CONVERT, output = listOf("[ExtractAudio] Destination: a.m4a"),
            errorType = "YoutubeDLException")
        assertEquals(listOf("ERROR: (yt-dlp gave no message)", "Earlier output:",
            "WARNING: [youtube] SIsm0N18AIc: nsig extraction failed", "Error type: YoutubeDLException"),
            failure.detail!!.lines())
        assertEquals("Download failed while converting. The reason isn't clear. " +
            "Tap Retry. If it keeps failing, use Copy error details to report it.", english.text(failure.problem))

        // With nothing before it, the run's own output explains what was happening.
        val output = listOf("[download]  40.0% of 3.10MiB", "[download] Got error: timed out. Retrying (1/10)...",
            "[download]  41.0% of 3.10MiB")
        val detail = ErrorMessages.detail("ERROR:", output)!!
        assertEquals(listOf("ERROR: (yt-dlp gave no message)", "Earlier output:",
            "[download] Got error: timed out. Retrying (1/10)..."), detail.lines())
    }

    @Test fun messagesOnFollowingLinesAreKept() {
        val raw = "ERROR: [youtube] abc: The uploader has not made this video available in your country\n" +
            "This video is available in Japan.\nYou might want to use a VPN or a proxy server\n"
        val detail = ErrorMessages.detail(raw)!!
        assertEquals(3, detail.lines().size)
        assertTrue(detail.endsWith("You might want to use a VPN or a proxy server"))
    }

    @Test fun noErrorLineKeepsTheEndOfATraceback() {
        val raw = "Traceback (most recent call last):\n  File \"yt_dlp/__main__.py\", line 17\n" +
            "  File \"yt_dlp/YoutubeDL.py\", line 3700\n    raise x\nKeyError: 'url'\n"
        assertEquals(listOf("File \"yt_dlp/__main__.py\", line 17", "File \"yt_dlp/YoutubeDL.py\", line 3700",
            "raise x", "KeyError: 'url'"), ErrorMessages.detail(raw)!!.lines())
    }

    @Test fun emptyOutputStillSaysSomethingUseful() {
        assertNull(ErrorMessages.detail("  \n"))
        // A cancelled or killed process can leave no text at all. The exception type is still shown.
        assertEquals("Error type: CanceledException",
            ErrorMessages.describe(null, FailedStep.DOWNLOAD, errorType = "CanceledException").detail)
        assertEquals("No error text was given while saving.", ErrorMessages.describe("", FailedStep.SAVE).detail)
        assertTrue(ErrorMessages.describe("ERROR:", null, output = listOf("[download] 10%")).detail!!.contains("[download] 10%"))
    }

    @Test fun veryLongOutputIsBounded() {
        val raw = "ERROR: " + "x".repeat(5_000) + "\n" + (1..40).joinToString("\n") { "line $it" }
        val detail = ErrorMessages.detail(raw)!!
        assertTrue(detail.length <= 1_520)
        assertTrue(detail.lines().first().length <= 301)
        assertFalse(detail.contains("line 40"))
    }

    @Test fun signedLinksPathsAndTokensAreRemoved() {
        val raw = "ERROR: unable to download video data: HTTP Error 403: Forbidden " +
            "https://rr3---sn-abc.googlevideo.com/videoplayback?expire=1&sig=SECRET&ip=1.2.3.4 " +
            "for https://www.youtube.com/watch?v=SIsm0N18AIc&pp=xyz&list=PL1 " +
            "while writing /data/user/0/io.takasoft.tanukidownloader/cache/downloads/a.m4a po_token=ABC visitor_data: XYZ"
        val detail = ErrorMessages.detail(raw)!!
        assertTrue(detail.contains("https://rr3---sn-abc.googlevideo.com/[link removed]"))
        assertTrue(detail.contains("https://www.youtube.com/watch?v=SIsm0N18AIc&list=PL1"))
        assertTrue(detail.contains("…/a.m4a"))
        listOf("SECRET", "1.2.3.4", "pp=xyz", "/data/user", "ABC", "XYZ").forEach { assertFalse(it, detail.contains(it)) }
    }

    @Test fun theReportHasWhatIsNeededAndNoAccountData() {
        val report = ErrorMessages.report("Download failed.", "ERROR: x", "https://youtu.be/SIsm0N18AIc?si=tracking",
            "Audio", FailedStep.DOWNLOAD, "2026.12.26-0800", "2026.12.12", 1_798_272_300_000)
        assertEquals(listOf("Tanuki Downloader error report", "Message: Download failed.",
            "Link: https://youtu.be/SIsm0N18AIc", "Format: Audio", "Failed while: downloading",
            "When: 2026-12-26T08:05:00Z", "App version: 2026.12.26-0800", "yt-dlp version: 2026.12.12",
            "Details:", "ERROR: x"), report.lines())
    }

    @Test fun recognizedCausesSayWhatToDo() {
        assertTrue(friendly("ERROR: [youtube] x: HTTP Error 429: Too Many Requests").contains("limiting"))
        assertTrue(friendly("ERROR: unable to download video data: HTTP Error 403: Forbidden")
            .startsWith("The site refused"))
        // A blocked web page is still a network problem, not a refused download.
        assertTrue(friendly("ERROR: [generic] Unable to download webpage: HTTP Error 403").startsWith("Network"))
        assertTrue(friendly("ERROR: Postprocessing: WARNING: unable to obtain file audio codec with ffprobe")
            .startsWith("Couldn't convert"))
        assertTrue(friendly("yt-dlp finished but produced no file").contains("no file was made"))
        // Captured on the emulator when the server closed the connection before sending any data.
        val noData = ErrorMessages.describe(
            "WARNING: [generic] Falling back on generic information extractor\n\n\nERROR: Did not get any data blocks\n",
            FailedStep.DOWNLOAD)
        assertTrue(english.text(noData.problem).startsWith("The connection dropped"))
        assertEquals("ERROR: Did not get any data blocks", noData.detail)
    }

    @Test fun outputLogFollowsTheStepAndKeepsTheLastLines() {
        val log = OutputLog(limit = 2)
        assertEquals(FailedStep.INFO, log.step)
        log.add("[youtube] x: Downloading webpage")
        log.add("[download]  12.0% of 3MiB")
        assertEquals(FailedStep.DOWNLOAD, log.step)
        log.add("[ExtractAudio] Destination: a.m4a")
        log.add("[download] stray line")
        assertEquals(FailedStep.CONVERT, log.step)
        assertEquals(listOf("[ExtractAudio] Destination: a.m4a", "[download] stray line"), log.lines())
    }

    // A read stuck on a lock that ignores interrupts used to hold Copy error details until it ended.
    @Test fun aStuckVersionReadDoesNotHoldUpTheReport() = runBlocking {
        val release = CountDownLatch(1)
        val started = System.nanoTime()
        val version = readWithin(100) {
            while (release.count > 0) {
                try { release.await() } catch (_: InterruptedException) { }
            }
            "2026.12.12"
        }
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        release.countDown()
        assertNull(version)
        assertTrue("waited $waitedMs ms", waitedMs < 2_000)
        assertEquals("2026.12.12", readWithin(2_000) { "2026.12.12" })
    }
}
