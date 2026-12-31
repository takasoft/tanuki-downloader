package io.takasoft.tanukidownloader

import android.content.Context
import android.content.Intent
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch

/**
 * The app really updates itself to a newer build. The steps are separate instrumentation calls, chosen with the
 * `selfUpdate` argument. `kill` ends the app in the middle of the update's download. `install` updates it, and
 * Android ends the app for that, so both end in a crash report. `verify` runs in the new version. The release gate runs
 * them between the steps of [PersistenceAcrossInstallTest], which checks that settings and the queue are still there.
 */
@SeparateRun
@RunWith(AndroidJUnit4::class)
class SelfUpdateTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val ui = UiDriver(instrumentation)
    private val server = FixtureServer()
    private val releases = FakeReleases(context, server)
    private val own = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    private val testVersions = context.getSharedPreferences("download_settings", Context.MODE_PRIVATE).getBoolean(Updates.TESTS, false)

    @get:Rule val artifacts = FailureArtifacts(instrumentation)

    @Test
    fun theAppUpdatesItself() {
        val step = InstrumentationRegistry.getArguments().getString("selfUpdate")
        assumeTrue("Run with -e selfUpdate <step>", step != null)
        TestHooks.previewBase = server.url("")
        releases.install()
        when (step) {
            "kill" -> kill()
            "install" -> install()
            "verify" -> verify()
            else -> error("Unknown step $step")
        }
    }

    private fun kill() {
        val version = offer(CountDownLatch(1))
        update()
        ui.waitFor("half of the file") { Unit.takeIf { FakeReleases.leftovers(context) == listOf("$version.part") } }
        Process.killProcess(Process.myPid())
        error("the process should be dead")
    }

    private fun install() {
        assertTrue("the kill should have left a part", FakeReleases.leftovers(context).single().endsWith(".part"))
        val version = offer()
        open()
        ui.waitFor("the half file to be deleted") { Unit.takeIf { FakeReleases.leftovers(context).isEmpty() } }
        check(own.edit().putString("test_version", version).putInt("test_from", releases.installed).commit())
        update()
        // Android ends the app here.
        ui.findText(Regex("^Installing version"), timeoutMs = 90_000)
        Thread.sleep(120_000)
        error("the app should have been updated by now. On screen: ${ui.screenText()}")
    }

    private fun verify() {
        try {
            val version = checkNotNull(own.getString("test_version", null)) { "Run the install step first" }
            assertEquals(Releases.minute(version), releases.installed)
            // The notes were saved before the update, so nothing is asked.
            instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ui.findLabel("Brand new")
            assertFalse(ui.exists("Old news"))
            ui.click("Done")
            ui.findLabel(LINK_BOX)
            assertFalse(ui.nodes().any { it.text?.contains("is available") == true })
            assertEquals(emptyList<String>(), FakeReleases.leftovers(context))
            assertEquals(emptyList<Any>(), context.packageManager.packageInstaller.mySessions)
            assertEquals(releases.installed, own.getInt("seen", 0))
        } finally {
            context.deleteSharedPreferences("updates")
            context.deleteFile(SavedReleases.FILE_NAME)
        }
    }

    /** Lists the newer build that the release gate made. With [release], its file stops halfway until that opens. */
    private fun offer(release: CountDownLatch? = null): String {
        val file = FakeReleases.prepared("newer.apk")
        val version = FakeReleases.versionOf(context, file)
        releases.publish(FakeReleases.Entry(version, "- Brand new", test = testVersions, file = file), FakeReleases.Entry(releases.version(0), "- Old news"))
        if (release != null) server.serve(releases.path(version), FixtureServer.Response.held(file, FakeReleases.APK, release))
        own.edit().clear().putInt("seen", releases.installed).commit()
        return version
    }

    private fun open() {
        instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ui.findLabel(LINK_BOX)
    }

    /** The check by hand, because the daily one can be off. */
    private fun update() {
        if (!ui.exists(LINK_BOX)) open()
        ui.click("Settings")
        ui.clickAfterScrolling("Check for updates")
        ui.click(ui.findText(Regex("^Update \\(")).text.toString())
    }

    private companion object {
        const val LINK_BOX = "Paste a link or type words to search"
    }
}
