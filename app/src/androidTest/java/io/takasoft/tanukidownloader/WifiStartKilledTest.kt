package io.takasoft.tanukidownloader

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Android starts the app by itself when Wi-Fi connects, after the app was killed or the phone was restarted. The
 * steps are separate instrumentation calls, chosen with the `wifiStart` argument: `add` refuses the notification
 * permission, adds a song without Wi-Fi, and ends in a crash report because the process dies. `addOnMeteredWifi` does
 * the same on metered Wi-Fi, where the song must wait. The release gate then turns Wi-Fi on, restarts the emulator
 * first, or changes to Wi-Fi that isn't metered, and `verify` checks what the app did before the test opened it.
 *
 * No test code runs in the app that Android starts, so nothing could point it at the fixture server. The song is
 * therefore already saved, which the app finds out without asking the internet.
 */
@SeparateRun
@RunWith(AndroidJUnit4::class)
class WifiStartKilledTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val ui = UiDriver(instrumentation)
    private val store = MediaStoreSaver(context)
    private val notes = context.getSharedPreferences("wifi-start-test", Context.MODE_PRIVATE)
    private val history = File(context.filesDir, DownloadHistory.FILE_NAME)

    @get:Rule val artifacts = FailureArtifacts(instrumentation)

    @Test
    fun androidStartsTheAppWhenWifiConnects() {
        val step = InstrumentationRegistry.getArguments().getString("wifiStart")
        assumeTrue("Run with -e wifiStart <step>", step != null)
        when (step) {
            "add" -> add(onMeteredWifi = false)
            "addOnMeteredWifi" -> add(onMeteredWifi = true)
            "verify" -> verify()
            else -> error("Unknown step $step")
        }
    }

    private fun add(onMeteredWifi: Boolean) {
        val id = Fixtures.videoId()
        check(notes.edit().putString("id", id).commit())
        context.deleteSharedPreferences("notifications")
        history.delete()
        Fixtures.initFfmpeg(context)
        val work = File(context.cacheDir, "wifi-start-test")
        store.save(Fixtures.song(context, work, "Waiting song [$id]", seconds = 3), MediaKind.AUDIO)
        work.deleteRecursively()
        val server = FixtureServer()
        server.redirectVideos()
        TestHooks.previewBase = server.url("")
        WifiRule().apply { before() }.let { if (onMeteredWifi) it.metered(true) else it.off() }

        instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ui.findLabel("Paste a link or type words to search")
        ui.select("Audio (M4A)")
        ui.pasteLink("https://www.youtube.com/watch?v=$id")
        ui.clickAfterScrolling("Add to queue")
        if (Build.VERSION.SDK_INT >= 33) {
            val refuse = ui.waitFor("Android's question about notifications") {
                ui.nodes().firstOrNull { it.isClickable && it.viewIdResourceName?.endsWith("permission_deny_button") == true }
            }
            assertTrue(refuse.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
        }
        ui.scrollTo(if (onMeteredWifi) "Waiting, because this Wi-Fi is metered. Tap Start to download anyway." else "Waiting for Wi-Fi.")
        if (onMeteredWifi) SystemClock.sleep(5_000)
        ui.waitFor("the waiting song in the saved queue") { Unit.takeIf { history.isFile && "\"Waiting\"" in history.readText() } }
        Process.killProcess(Process.myPid())
        error("the process should be dead")
    }

    private fun verify() {
        val id = checkNotNull(notes.getString("id", null)) { "Run the add step first" }
        try {
            val record = DownloadHistory.decode(history.readText()).single()
            assertEquals(id, LinkParser.videoId(record.url))
            assertEquals(record.toString(), Phase.Done, record.phase)
            assertEquals("Already downloaded", statusOf(record.toItem()))
            val opened = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
            assertTrue("it must be done before this test started the app", checkNotNull(record.finishedAt) < opened)
        } finally {
            WifiRule().after()
            history.delete()
            store.findSaved(MediaKind.AUDIO, id).forEach { context.contentResolver.delete(it.uri, null, null) }
            context.deleteSharedPreferences("wifi-start-test")
        }
    }
}
