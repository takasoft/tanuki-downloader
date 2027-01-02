package io.takasoft.tanukidownloader

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch

/**
 * The app's own updates on its real screens: what is offered, everything that can go wrong before installing, and the
 * notes. Releases are made up and come from the test's server. [SelfUpdateTest] really installs one.
 */
@RunWith(AndroidJUnit4::class)
class UpdateJourneyTest : Journey() {
    private val releases = FakeReleases(context, server)
    private val settings = context.getSharedPreferences("download_settings", Context.MODE_PRIVATE)
    private val own = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    /** Another host for the app, although it is the same device. */
    private val elsewhere = FixtureServer()

    @Before
    fun asRelease() {
        releases.install()
        // Like a phone on which this version was opened before.
        own.edit().putInt("seen", releases.installed).commit()
    }

    @After
    fun closeElsewhere() = elsewhere.close()

    /**
     * The banner names the main changes and opens the notes of every version since the installed one. Skip hides only
     * that version, also after a restart, and a check by hand still shows it. The app itself looks once a day.
     */
    @Test
    fun aNewVersionIsOfferedAndCanBeSkipped() {
        val (next, newest, later) = listOf(1, 2, 3).map(releases::version)
        releases.publish(FakeReleases.Entry(newest, "**Big change**\n\n- It can do more. See [the page](https://example.com/more)."), FakeReleases.Entry(next, "- A small change"),
            FakeReleases.Entry(releases.version(0), "- Already here"), FakeReleases.Entry(releases.version(-1), "- Long here"))
        launch()
        ui.findLabel("Version $newest is available")
        ui.findLabel("• Big change")
        ui.findLabel("• A small change")
        ui.click("Version $newest is available")
        ui.findLabel("App update")
        ui.findLabel(newest)
        ui.findLabel("It can do more. See the page.")
        ui.scrollTo("A small change")
        assertFalse(ui.screenText().toString(), ui.nodes().any { it.text?.contains(Regex("Already here|Secret install|One sentence")) == true })
        ui.pressBack()
        ui.findLabel(LINK_BOX)
        ui.click("Skip this version")
        ui.waitUntilGone("Version $newest is available")

        finishActivities()
        launch()
        ui.findLabel(LINK_BOX)
        assertFalse(ui.exists("Version $newest is available"))
        assertEquals("one look a day", 1, releases.checks())
        openSettings()
        ui.clickAfterScrolling("Check for updates")
        ui.findLabel("App update")
        ui.findLabel("Version $newest is available")
        assertFalse("it is skipped already", ui.exists("Skip this version"))
        ui.click("Back")
        ui.scrollTo("Version $newest is available")

        releases.publish(FakeReleases.Entry(later, "- Even more"))
        ui.clickAfterScrolling("Check for updates")
        ui.findLabel("Version $later is available")
        ui.click("Back")
        ui.findLabel("Settings")
        ui.click("Back")
        ui.findLabel("• Even more")
        assertEquals(3, releases.checks())
    }

    /**
     * A test version needs the switch. After it was made a normal release, everyone gets it. One that was taken back
     * isn't offered any more, and corrected notes replace the saved ones. Without the daily check, nothing is asked.
     */
    @Test
    fun testVersionsNeedTheSwitchAndCanBeTakenBack() {
        val tried = releases.version(2)
        val normal = releases.version(1)
        releases.publish(FakeReleases.Entry(tried, "- Trial", test = true), FakeReleases.Entry(releases.version(0), "- Tpyo"))
        launch()
        openSettings()
        ui.clickAfterScrolling("Check for updates")
        ui.scrollTo("You have the newest version.")
        toggle("Test versions")
        ui.scrollTo("Version $tried is available")
        ui.clickAfterScrolling("Check for updates")
        ui.findLabel("App update")
        ui.findLabel("Test version")
        ui.findLabel("Trial")
        ui.click("Back")

        // Taken back, and the notes of the installed version are corrected.
        releases.publish(FakeReleases.Entry(releases.version(0), "- Typo"))
        ui.clickAfterScrolling("Check for updates")
        ui.scrollTo("You have the newest version.")
        ui.clickAfterScrolling("What's new")
        ui.findLabel("Typo")
        assertFalse(ui.exists("Tpyo") || ui.exists("Trial"))
        ui.click("Back")

        toggle("Test versions")
        releases.publish(FakeReleases.Entry(tried, "- Trial"), FakeReleases.Entry(normal, "- Normal"))
        ui.clickAfterScrolling("Check for updates")
        ui.findLabel("Trial")
        ui.findLabel("Normal")
        assertFalse(ui.exists("Test version"))
        ui.click("Back")
        toggle("Check every day")
        val checks = releases.checks()
        own.edit().remove("checked_at").remove("tried_at").commit()
        finishActivities()
        launch()
        ui.findLabel("Version $tried is available")
        assertEquals("the daily check is off", checks, releases.checks())
        assertEquals(mapOf("check_for_updates" to false, "test_versions" to false), settings.all.toMap())
    }

    /** Checks that fail say why when the user asked, and stay silent otherwise. */
    @Test
    fun aFailedCheckExplainsItselfOnlyWhenAsked() {
        fun answer(response: FixtureServer.Response) = server.serve(FakeReleases.LIST, response)
        answer(FixtureServer.Response.text("<html>Unicorn</html>", status = 502))
        launch()
        ui.waitFor("the daily check") { Unit.takeIf { releases.checks() == 1 } }
        openSettings()
        ui.scrollTo("Check for updates")
        assertFalse(ui.exists(SERVER))
        fun check(expected: Regex) {
            ui.clickAfterScrolling("Check for updates")
            scrollToText(expected)
        }
        check(Regex(Regex.escape(SERVER)))
        val end = System.currentTimeMillis() / 1000 + 1800
        answer(FixtureServer.Response.json("{\"message\":\"API rate limit exceeded\"}", 403, mapOf("X-RateLimit-Remaining" to "0", "X-RateLimit-Reset" to "$end")))
        check(Regex("^GitHub only allows a few checks per hour from one network\\. Try again after \\d+:\\d\\d"))
        for (broken in listOf("{\"message\":\"Not Found\"}", "[{", "[".repeat(200_000), " ".repeat(3 * 1024 * 1024))) {
            answer(FixtureServer.Response.json("[]"))
            check(Regex("^You have the newest version\\.$"))
            answer(FixtureServer.Response.json(broken))
            check(Regex(Regex.escape(SERVER)))
        }
        // A repository that moved is another address, which the app doesn't follow.
        elsewhere.serve(FakeReleases.LIST, FixtureServer.Response.json("[]"))
        answer(FixtureServer.Response.redirect("http://localhost:${elsewhere.port}${FakeReleases.LIST}"))
        check(Regex(Regex.escape(SERVER)))
        assertEquals(emptyList<FixtureServer.Request>(), elsewhere.requests())
        server.close()
        check(Regex("^Couldn't reach GitHub\\. Check your connection and try again\\.$"))
    }

    /** Whatever is wrong with a download, it says so, deletes the file, installs nothing, and Try again works. */
    @Test
    fun aWrongFileIsDeletedAndNeverInstalled() {
        val version = releases.version(1)
        val before = UpdatePackage.installed(context)
        val file = File(work, "update.bin").apply { writeBytes(ByteArray(300_000) { it.toByte() }) }
        val path = releases.path(version)
        fun offer(content: File, size: Long? = null, sha: String? = null) = releases.publish(FakeReleases.Entry(version, "- Change", file = content, size = size, sha256 = sha))
        offer(file, sha = "f".repeat(64))
        launch()
        // Update in the banner starts it and shows the page.
        tapUpdate()
        fun fails(message: String) {
            ui.findLabel(message, timeoutMs = 60_000)
            ui.waitFor("the file to be deleted") { Unit.takeIf { FakeReleases.leftovers(context).isEmpty() } }
            ui.click("Back")
            ui.findLabel("Version $version couldn't be installed")
            openSettings()
            ui.clickAfterScrolling("Check for updates")
            ui.findLabel(message)
        }
        fun again(message: String) {
            // The app holds on to what was offered, so a changed file means another offer.
            ui.click("Cancel")
            ui.click("Back")
            ui.waitUntilGone("Checking for updates…")
            ui.clickAfterScrolling("Check for updates")
            tapUpdate()
            ui.findLabel(message, timeoutMs = 60_000)
            ui.waitFor("the file to be deleted") { Unit.takeIf { FakeReleases.leftovers(context).isEmpty() } }
        }
        fails(DAMAGED)

        offer(file, size = 200_000)
        again(DAMAGED)
        // An endless file without a length is stopped too.
        offer(file)
        server.serve(path, FixtureServer.Response(200, FakeReleases.APK, -1) { generateSequence { 7 }.iterator().let { more -> object : java.io.InputStream() { override fun read() = more.next() } } })
        again(DAMAGED)
        offer(file)
        again(NOT_THIS_APP)
        offer(File(instrumentation.context.packageCodePath))
        again(NOT_THIS_APP)
        // This very version, although the release says that it is newer.
        offer(File(context.packageCodePath))
        again(NOT_THIS_APP)

        offer(file)
        elsewhere.serve(path, FixtureServer.Response.file(file, FakeReleases.APK))
        server.serve(path, FixtureServer.Response.redirect("http://localhost:${elsewhere.port}$path"))
        again("The download was sent to an unknown address, so the app stopped it. Nothing was installed.")
        assertEquals(emptyList<FixtureServer.Request>(), elsewhere.requests())
        offer(file)
        server.serve(path, FixtureServer.Response.redirect(server.url(path)))
        again(SERVER)
        server.serve(path, FixtureServer.Response.notFound)
        again("GitHub doesn't have this version any more. Check for updates again in the settings.")
        val cut = file.readBytes().copyOf(1_000)
        server.serve(path, FixtureServer.Response(200, FakeReleases.APK, file.length()) { cut.inputStream() })
        again("Couldn't reach GitHub. Check your connection and try again.")
        // A redirect inside GitHub is normal. The file still isn't this app.
        server.serve("/stored", FixtureServer.Response.file(file, FakeReleases.APK))
        server.serve(path, FixtureServer.Response.redirect("/stored"))
        ui.click("Try again")
        ui.findLabel(NOT_THIS_APP)
        assertEquals(before, UpdatePackage.installed(context))
        assertEquals(emptyList<Any>(), context.packageManager.packageInstaller.mySessions)
    }

    /** The right app and version, but signed by someone else. */
    @Test
    fun anUpdateFromSomeoneElseIsRefused() {
        val file = FakeReleases.prepared("other-signer.apk")
        releases.publish(FakeReleases.Entry(FakeReleases.versionOf(context, file), "- Change", file = file))
        launch()
        tapUpdate()
        ui.findLabel(NOT_THIS_APP, timeoutMs = 60_000)
        assertEquals(emptyList<String>(), FakeReleases.leftovers(context))
    }

    /** Progress is shown, Cancel stops the download at once, and Update starts over. */
    @Test
    fun aDownloadCanBeCancelled() {
        val version = releases.version(1)
        val file = File(work, "update.bin").apply { writeBytes(ByteArray(4_000_000)) }
        val release = CountDownLatch(1)
        releases.publish(FakeReleases.Entry(version, "- Change", file = file))
        server.serve(releases.path(version), FixtureServer.Response.held(file, FakeReleases.APK, release))
        try {
            launch()
            tapUpdate()
            ui.findText(Regex("^2\\.0 MB of 4\\.0 MB$"))
            assertEquals(listOf("$version.part"), FakeReleases.leftovers(context))
            ui.click("Back")
            ui.findLabel("Downloading version $version")
            ui.click("Show details")
            ui.click("Cancel")
            ui.findLabel("Update (4.0 MB)")
            ui.waitFor("the part to be deleted") { Unit.takeIf { FakeReleases.leftovers(context).isEmpty() } }
            ui.click("Update (4.0 MB)")
            ui.findText(Regex("^2\\.0 MB of 4\\.0 MB$"))
        } finally {
            release.countDown()
        }
        ui.findLabel(NOT_THIS_APP)
    }

    /**
     * With a download running, the update waits for its end. If the user has left the page by then, it doesn't
     * surprise them. Without Android's permission it explains what to do, and keeps the file after a no.
     */
    @Test
    fun itWaitsForDownloadsAndForThePermission() {
        val file = FakeReleases.prepared("newer.apk")
        val version = FakeReleases.versionOf(context, file)
        releases.publish(FakeReleases.Entry(version, "- Change", file = file))
        val release = CountDownLatch(1)
        val id = Fixtures.videoId()
        val song = Fixtures.song(context, work, "song-$id", seconds = 4)
        server.watchPage(id, "Update Artist - Update Song", song)
        server.serve("/media/$id.m4a", FixtureServer.Response.held(song, "audio/mp4", release))
        created += MediaKind.AUDIO to id
        try {
            launch()
            ui.select("Audio (M4A)")
            share("https://youtu.be/$id")
            ui.waitFor("the song to run", timeoutMs = 90_000) { Unit.takeIf { server.requests().any { it.path == "/media/$id.m4a" } } }
            openSettings()
            ui.clickAfterScrolling("Check for updates")
            tapUpdate()
            ui.findLabel(WAITING, timeoutMs = 60_000)
            ui.click("Back")
            ui.findLabel("Settings")
            ui.click("Back")
        } finally {
            release.countDown()
        }
        awaitSaved(MediaKind.AUDIO, id)
        scrollUpTo("Version $version is ready to install")
        ui.click("Install")
        ui.findLabel(PERMISSION)
        ui.click("Open Android's settings")
        // The small test image has no settings app. On others, this is a no.
        if (context.packageManager.resolveActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES), 0) != null) {
            ui.waitFor("Android's settings") { Unit.takeIf { ui.root()?.packageName?.toString() != context.packageName } }
            ui.pressBack()
        }
        ui.findLabel("This app isn't allowed to install updates yet. The update is downloaded and waits here until you allow it.")
        assertEquals(listOf("$version.apk"), FakeReleases.leftovers(context))

        // Taken back on GitHub in the meantime, so it must not be installed any more.
        releases.publish(FakeReleases.Entry(releases.version(0), "- Here"))
        ui.click("Back")
        openSettings()
        ui.clickAfterScrolling("Check for updates")
        ui.scrollTo("You have the newest version.")
        ui.waitFor("the file to be deleted") { Unit.takeIf { FakeReleases.leftovers(context).isEmpty() } }
    }

    /** What is added while Android installs an update isn't started and cut off. It waits, and starts if the app is still there. */
    @Test
    fun nothingStartsWhileAnUpdateIsInstalled() {
        val id = Fixtures.videoId()
        server.watchPage(id, "Update Artist - Later", Fixtures.song(context, work, "song-$id", seconds = 3))
        created += MediaKind.AUDIO to id
        launch()
        ui.select("Audio (M4A)")
        fun <T> onMain(action: Downloads.() -> T): T {
            var result: Result<T>? = null
            instrumentation.runOnMainSync { result = runCatching { Downloads.get(context).action() } }
            return result!!.getOrThrow()
        }
        assertTrue(onMain { pause() })
        share("https://youtu.be/$id")
        ui.waitFor("the song in the queue") { Unit.takeIf { onMain { items.value.map { it.phase } } == listOf(Phase.Waiting) } }
        onMain { startOnWifi(Connection(wifi = true, validated = true)) }
        Thread.sleep(2_000)
        assertEquals(listOf(Phase.Waiting), onMain { items.value.map { it.phase } })
        assertFalse(server.requests().any { it.path.startsWith("/watch") })
        onMain { resume() }
        awaitSaved(MediaKind.AUDIO, id)
        assertFalse("something ran, so it can't be paused", onMain { add("https://youtu.be/$id", listOf(DownloadSource("https://youtu.be/$id", null)),
            DownloadOptions(MediaKind.AUDIO, VideoQuality.AUTO, false, SaveFolder("Music/TanukiDownloader")), LinkSource.SHARED); pause() })
        ui.waitFor("the second one to end") { Unit.takeIf { onMain { !busy } } }
    }

    /**
     * After an update from a version without this feature, nothing is saved, so the notes come from GitHub. They are
     * shown once, but never over a link that was just shared, and never after a fresh installation. Later they are in
     * the settings, also offline.
     */
    @Test
    fun whatsNewIsShownOnceAfterAnUpdate() {
        val id = Fixtures.videoId()
        server.previewPages(id, "Shared First", "Channel")
        settings.edit().putBoolean("preview_shared_links", true).commit()
        releases.publish(FakeReleases.Entry(releases.version(0), "- Now it updates itself"), FakeReleases.Entry(releases.version(-1), "- Before"))
        own.edit().clear().commit()
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (info.firstInstallTime == info.lastUpdateTime) {
            launch()
            ui.waitFor("the daily check") { Unit.takeIf { File(context.filesDir, "release-notes.json").isFile } }
            Thread.sleep(1_000)
            assertFalse(ui.exists("Done"))
            finishActivities()
            // Nothing can make Android say that the app was updated, so the version before is known here.
            File(context.filesDir, "release-notes.json").delete()
            own.edit().clear().putInt("seen", releases.installed - 24 * 60).commit()
        }
        share("https://youtu.be/$id")
        ui.findLabel("Shared First", timeoutMs = 60_000)
        ui.waitFor("the daily check") { Unit.takeIf { File(context.filesDir, "release-notes.json").isFile } }
        Thread.sleep(1_000)
        assertTrue(ui.exists("Shared First") && !ui.exists("Done"))

        finishActivities()
        context.startActivity(android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        ui.findLabel("You now have version ${BuildConfig.VERSION_NAME}.")
        ui.findLabel("Now it updates itself")
        assertFalse("the version before", ui.exists("Before"))
        ui.click("Done")
        ui.findLabel(LINK_BOX)
        finishActivities()
        server.close()
        launch()
        assertFalse(ui.exists("Done"))
        openSettings()
        ui.clickAfterScrolling("What's new")
        ui.findLabel("Now it updates itself")
        ui.findLabel("Before")
    }

    /** Someone who skipped some versions sees the notes of all of them, from what was saved before the update. */
    @Test
    fun whatsNewHasEveryVersionInBetween() {
        SavedReleases(context).write(listOf(0 to "- Third", -1 to "- Second", -2 to "- First").map { (days, notes) -> Release(releases.version(days), false, notes, null) })
        own.edit().putInt("seen", releases.installed - 2 * 24 * 60).putLong("checked_at", System.currentTimeMillis()).commit()
        context.startActivity(android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        ui.findLabel("Third")
        ui.findLabel("Second")
        assertFalse(ui.exists("First"))
        ui.pressBack()
        ui.findLabel(LINK_BOX)
        assertEquals(0, releases.checks())
    }

    /** A copy that someone built themselves asks nothing by itself and offers nothing. Its notes load on request. */
    @Test
    fun anOwnBuildOnlyShowsTheNotes() {
        TestHooks.updateSigner = null
        releases.publish(FakeReleases.Entry(releases.version(1), "- Too new"), FakeReleases.Entry(releases.version(-1), "- Known"))
        launch()
        openSettings()
        ui.scrollTo("This copy wasn't made by the project, so it can't update itself. Get a newer one the same way as this one.")
        assertFalse(ui.exists("Check for updates") || ui.exists("Test versions"))
        ui.clickAfterScrolling("What's new")
        assertEquals(0, releases.checks())
        ui.click("Load from GitHub")
        ui.findLabel("Known")
        assertFalse(ui.exists("Too new"))
        ui.click("Back")
        ui.findLabel("Settings")
        ui.click("Back")
        ui.findLabel(LINK_BOX)
        assertFalse(ui.nodes().any { it.text?.contains("is available") == true })
    }

    /** The button of the banner or the page, which has the file's size on it. */
    private fun tapUpdate() = ui.click(ui.findText(Regex("^Update \\(\\d.*B\\)$")).text.toString())

    private fun toggle(label: String) {
        fun switch(): AccessibilityNodeInfo {
            ui.scrollTo(label)
            return ui.waitFor("the switch $label") {
                ui.nodes().filter { it.text?.toString() == label }.firstNotNullOfOrNull { node -> generateSequence(node) { it.parent }.firstOrNull { it.isCheckable } }
            }
        }
        val on = switch().isChecked
        assertTrue(switch().performAction(AccessibilityNodeInfo.ACTION_CLICK))
        ui.waitFor("$label to change") { Unit.takeIf { switch().isChecked != on } }
        // Back to the button above it.
        ui.nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
    }

    private fun scrollUpTo(label: String) = ui.waitFor("\"$label\"", timeoutMs = 60_000) {
        val nodes = ui.nodes()
        nodes.firstOrNull { it.text?.toString() == label && it.isVisibleToUser } ?: run {
            nodes.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            null
        }
    }

    private companion object {
        const val LINK_BOX = "Paste a link or type words to search"
        const val SERVER = "GitHub gave an answer that the app can't use. Try again later."
        const val DAMAGED = "The downloaded file isn't the one that GitHub lists, so it was deleted. Nothing was installed."
        const val NOT_THIS_APP = "The downloaded file isn't a newer version of this app from the same makers, so it was deleted. Nothing was installed."
        const val WAITING = "The update waits until your downloads and conversions are finished. If this page is still open then, it installs and the app closes."
        const val PERMISSION = "Android needs your permission before this app can install its updates. Allow it on the next screen, then come back here."
    }
}
