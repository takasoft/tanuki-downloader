package io.takasoft.tanukidownloader

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Marks tests that need the real internet services (YouTube). The release gate runs them
 * only with `--live`, as a separate group that reports results without failing the gate, because
 * YouTube's sign-in check depends on the network the device is on. Plain device test runs skip them
 * unless `-e live true` is passed.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
annotation class LiveNetwork

/**
 * Marks tests that run in steps with something in between, such as the app being killed or installed
 * again. The release gate runs each of them by its steps, apart from all other tests.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS)
annotation class SeparateRun

/**
 * Marks tests that need moving animations: one that measures how quickly the screen reacts, and one whole download
 * journey. The release gate runs them in their own process, because Compose reads the setting only once. For all
 * other tests it turns animations off on its emulator, where drawing a moving progress bar slows yt-dlp down a lot.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class WithAnimations

/** Opt-in smoke tests against the real YouTube, through the app's own code paths. */
@LiveNetwork
@RunWith(AndroidJUnit4::class)
class LiveSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @get:Rule val artifacts = FailureArtifacts(instrumentation)

    private fun assumeLive() = org.junit.Assume.assumeTrue("live tests need -e live true",
        InstrumentationRegistry.getArguments().getString("live") == "true")

    /** Updates yt-dlp like the app does, then downloads a short, long-lived public video as audio with the app's options. */
    @Test
    fun youtubeVideoDownloadsAsAudio() = runBlocking {
        assumeLive()
        YtDlpRuntime.update(context)
        val work = File(context.cacheDir, "live-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            YtDlpRuntime.use(context) { runtime ->
                YtDlpRuntime.initFfmpeg(context)
                val request = YoutubeDLRequest(LinkParser.videoUrl(PlaylistLinks.PROBE_SEED))
                YtDlpOptions.build(MediaKind.AUDIO, work).forEach { (name, value) ->
                    if (value == null) request.addOption(name) else request.addOption(name, value)
                }
                runtime.execute(request, "live-youtube")
            }
            val output = OutputFiles.pickResult(work)
            assertNotNull("yt-dlp produced no file", output)
            assertEquals("m4a", output!!.extension)
            assertEquals(PlaylistLinks.PROBE_SEED, OutputFiles.videoIdFromName(output.name))
        } finally {
            work.deleteRecursively()
        }
    }

}
