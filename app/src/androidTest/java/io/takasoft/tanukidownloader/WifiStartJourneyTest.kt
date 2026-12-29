package io.takasoft.tanukidownloader

import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch

/**
 * "Add to queue", Start, and the start on Wi-Fi, through the app's real screen and Android's own job scheduler.
 * The tests switch the device's Wi-Fi off and on. Mobile data stays on, so a download that wrongly went on without
 * Wi-Fi would be noticed. [WifiStartKilledTest] has the part that needs the app to be killed.
 */
@RunWith(AndroidJUnit4::class)
class WifiStartJourneyTest : Journey() {
    @get:Rule(order = -1) val network = WifiRule()

    /** On the Wi-Fi the phone already has, added downloads wait. Start runs one, and Start all the rest. */
    @Test
    fun addedDownloadsWaitUntilTheyAreStarted() {
        val ids = List(3) { song("Queue $it") }
        launch()
        ui.select("Audio (M4A)")
        for (id in ids) add(id)
        ui.scrollTo("Waiting. Tap Start, or it starts the next time Wi-Fi connects.")
        SystemClock.sleep(5_000)
        assertEquals("nothing may start by itself", emptySet<String>(), asked(ids))

        // The same video again joins the waiting entry.
        toTop()
        add(ids[2])
        awaitToast(context.getString(R.string.already_queued))
        assertEquals(3, phases().size)

        // The waiting entries come back after the app was stopped. The newest one is on top.
        finishActivities()
        launch()
        assertEquals(List(3) { Phase.Waiting }, phases())
        ui.clickAfterScrolling("Start")
        awaitSaved(MediaKind.AUDIO, ids[2])
        assertEquals(setOf(ids[2]), asked(ids))
        // Downloading a video that only waits starts its entry, instead of adding another one.
        share("https://youtu.be/${ids[0]}")
        awaitSaved(MediaKind.AUDIO, ids[0])
        toTop()
        ui.clickAfterScrolling("Start all")
        awaitSaved(MediaKind.AUDIO, ids[1])
        awaitPhases(List(3) { Phase.Done })
        assertNothingLeftBehind()
    }

    /**
     * Wi-Fi starts a waiting download and shows its progress. Without Wi-Fi it goes back to waiting, although there
     * is mobile data, and continues with the part it has when Wi-Fi is back. A download that the user started runs on.
     */
    @Test
    fun wifiStartsPausesAndContinuesAWaitingDownload() {
        val release = CountDownLatch(1)
        val own = CountDownLatch(1)
        val waiting = song("Wi-Fi song", release)
        val started = song("My song", own)
        try {
            network.off()
            launch()
            ui.select("Audio (M4A)")
            add(waiting)
            ui.scrollTo("Waiting for Wi-Fi.")
            share("https://youtu.be/$started")
            ui.waitFor("the user's download to run", timeoutMs = 90_000) { Unit.takeIf { started in asked(listOf(started)) } }
            assertEquals(emptySet<String>(), asked(listOf(waiting)))

            network.on()
            awaitAsked(waiting, 1)
            val notification = ui.waitFor("the progress notification") { notification() }
            assertEquals(listOf("Cancel"), notification.actions.map { it.title.toString() })
            if (Build.VERSION.SDK_INT < 34) awaitForegroundService()
            ui.waitFor("part of the song") { workFolders().firstOrNull { waiting in it.name && it.walk().any { file -> file.name.endsWith(".part") && file.length() > 0 } } }

            network.off()
            awaitPhases(listOf(Phase.Waiting, Phase.Downloading))
            ui.waitFor("the notification to go") { Unit.takeIf { notification() == null } }
            SystemClock.sleep(5_000)
            assertEquals("nothing may go on with mobile data", 1, requests(waiting).size)
            assertEquals(listOf(Phase.Waiting, Phase.Downloading), phases())

            network.on()
            awaitAsked(waiting, 2)
            assertTrue("${requests(waiting)}", requests(waiting).last().headers["range"].orEmpty().matches(Regex("bytes=[1-9]\\d*-.*")))
        } finally {
            release.countDown()
            own.countDown()
        }
        for (id in listOf(waiting, started)) awaitSaved(MediaKind.AUDIO, id)
        awaitPhases(listOf(Phase.Done, Phase.Done))
        ui.waitFor("the notification to go") { Unit.takeIf { notification() == null } }
        assertNothingLeftBehind()
    }

    /** With the app closed, Wi-Fi starts the download. Opening the app meanwhile shows it and starts no second one. */
    @Test
    fun aClosedAppDownloadsOnceAndCanBeOpenedMeanwhile() {
        val release = CountDownLatch(1)
        val ids = listOf(song("Closed song", release), song("Cancelled song", CountDownLatch(1)))
        try {
            network.off()
            launch()
            ui.select("Audio (M4A)")
            add(ids[0])
            closeScreens()
            network.on()
            awaitAsked(ids[0], 1)

            checkNotNull(ui.waitFor("the progress notification") { notification() }).contentIntent.send()
            ui.waitFor("the queue") { Unit.takeIf { ui.nodes().any { it.isVisibleToUser && it.text?.toString() == "Download queue" } } }
            ui.scrollTo("Cancel")
            SystemClock.sleep(3_000)
            assertEquals(1, requests(ids[0]).size)
        } finally {
            release.countDown()
        }
        val saved = awaitSaved(MediaKind.AUDIO, ids[0])
        awaitPhases(listOf(Phase.Done))
        assertEquals(listOf(saved.uri), store.findSaved(MediaKind.AUDIO, ids[0]).map { it.uri })

        // The notification's Cancel ends what Wi-Fi started.
        network.off()
        toTop()
        add(ids[1])
        closeScreens()
        network.on()
        awaitAsked(ids[1], 1)
        checkNotNull(ui.waitFor("the progress notification") { notification() }).actions.single().actionIntent.send()
        awaitPhases(listOf(Phase.Done, Phase.Cancelled))
        assertNothingLeftBehind()
    }

    /**
     * Without a transfer job, as after a restart, Android stops the ordinary one after about 10 minutes. The
     * download then waits, and the next job continues it with the part it has. Before Android 14 the foreground
     * service keeps it running instead.
     */
    @Test
    fun aDownloadThatAndroidCutsOffContinuesInTheNextJob() {
        val release = CountDownLatch(1)
        val id = song("Long song", release)
        try {
            network.off()
            launch()
            ui.select("Audio (M4A)")
            add(id)
            closeScreens()
            shell("cmd jobscheduler cancel ${context.packageName} ${WifiJob.TRANSFER.id}")
            network.on()
            awaitAsked(id, 1)
            ui.waitFor("part of the song") { workFolders().firstOrNull { it.walk().any { file -> file.name.endsWith(".part") && file.length() > 0 } } }
            if (Build.VERSION.SDK_INT < 34) awaitForegroundService()
            shell("cmd jobscheduler timeout ${context.packageName} ${WifiJob.ARRIVE.id}")
            if (Build.VERSION.SDK_INT < 34) {
                SystemClock.sleep(5_000)
                assertEquals(listOf(Phase.Downloading), phases())
                assertEquals(1, requests(id).size)
            } else {
                awaitAsked(id, 2)
                assertTrue("${requests(id)}", requests(id).last().headers["range"].orEmpty().matches(Regex("bytes=[1-9]\\d*-.*")))
            }
        } finally {
            release.countDown()
        }
        awaitSaved(MediaKind.AUDIO, id)
        awaitPhases(listOf(Phase.Done))
        assertNothingLeftBehind()
    }

    /** With the setting off nothing starts, and turning it on doesn't start anything on the Wi-Fi the phone has. */
    @Test
    fun theSettingTurnsItOff() {
        val id = song("Setting song")
        network.off()
        launch()
        ui.select("Audio (M4A)")
        add(id)
        switchSetting("Start on Wi-Fi: On")
        ui.scrollTo("Waiting. Tap Start to download.")
        network.on()
        SystemClock.sleep(6_000)
        assertEquals(emptySet<String>(), asked(listOf(id)))

        toTop()
        switchSetting("Start on Wi-Fi: Off")
        ui.scrollTo("Waiting. Tap Start, or it starts the next time Wi-Fi connects.")
        SystemClock.sleep(6_000)
        assertEquals(emptySet<String>(), asked(listOf(id)))
        network.off()
        network.on()
        awaitSaved(MediaKind.AUDIO, id)
        awaitPhases(listOf(Phase.Done))
    }

    /**
     * With "New links" set to "Add to queue", a shared link only waits. The entry comes on screen and says so, a
     * second share doesn't start it, and the next Wi-Fi connection does.
     */
    @Test
    fun aSharedLinkWaitsForWifiWhenTheSettingSaysSo() {
        val id = song("Shared later")
        launch()
        ui.select("Audio (M4A)")
        ui.click(context.getString(R.string.app_menu))
        ui.click("New links: Download now")
        ui.select("Add to queue")
        ui.click("Done")
        ui.waitUntilGone("Done")
        share("https://youtu.be/$id")
        ui.waitFor("the waiting entry on screen") {
            val shown = ui.nodes().filter { it.isVisibleToUser }.mapNotNull { it.text?.toString() }
            Unit.takeIf { "Waiting. Tap Start, or it starts the next time Wi-Fi connects." in shown && "Start" in shown && "Shared link" in shown }
        }
        share("https://youtu.be/$id")
        awaitToast(context.getString(R.string.already_queued))
        SystemClock.sleep(3_000)
        assertEquals(listOf(Phase.Waiting), phases())
        assertEquals(emptySet<String>(), asked(listOf(id)))

        // The setting and the waiting entry are still there after a restart.
        finishActivities()
        launch()
        ui.click(context.getString(R.string.app_menu))
        ui.findLabel("New links: Add to queue")
        instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        ui.waitUntilGone("New links: Add to queue")
        network.off()
        network.on()
        awaitSaved(MediaKind.AUDIO, id)
        awaitPhases(listOf(Phase.Done))
        assertNothingLeftBehind()
    }

    /** A playlist waits as one entry, and after Wi-Fi was lost it goes on with the songs that are left. */
    @Test
    fun aWaitingPlaylistGoesOnWhereItStopped() {
        val tag = Fixtures.tag()
        val release = CountDownLatch(1)
        val ids = listOf(song("List 1"), song("List 2", release), song("List 3", release))
        TestHooks.playlistJson = { _, _ ->
            JSONObject().put("_type", "playlist").put("id", "PLwifi$tag").put("title", "Wi-Fi Mix $tag").put("entries",
                JSONArray(ids.mapIndexed { index, id -> JSONObject().put("id", id).put("title", "List ${index + 1}") })).toString()
        }
        try {
            network.off()
            launch()
            ui.select("Audio (M4A)")
            ui.pasteLink("https://www.youtube.com/playlist?list=PLwifi$tag")
            ui.findLabel("3 selected", timeoutMs = 30_000)
            ui.click("Add to queue")
            ui.scrollTo("Waiting for Wi-Fi.")
            network.on()
            awaitSaved(MediaKind.AUDIO, ids[0])
            for (id in ids.drop(1)) awaitAsked(id, 1)
            network.off()
            ui.scrollTo("Waiting for Wi-Fi. 1 of 3 done.")
            network.on()
            for (id in ids.drop(1)) awaitAsked(id, 2)
        } finally {
            release.countDown()
        }
        val saved = ids.map { awaitSaved(MediaKind.AUDIO, it) }
        ui.scrollTo("Saved 3 of 3.")
        assertEquals(1, requests(ids[0]).size)
        assertEquals(List(3) { "Wi-Fi Mix $tag #${it + 1}" }, saved.map(::groupingOf))
        assertNothingLeftBehind()
    }

    // ---- helpers

    /** Serves a song and returns its video ID. With [release], the file stops halfway until that opens. */
    private fun song(title: String, release: CountDownLatch? = null): String {
        val id = Fixtures.videoId()
        val file = Fixtures.song(context, work, "song-$id", seconds = 4)
        server.watchPage(id, "Wi-Fi Artist - $title", file)
        if (release != null) server.serve("/media/$id.m4a", FixtureServer.Response.held(file, "audio/mp4", release))
        created += MediaKind.AUDIO to id
        return id
    }

    private fun add(id: String) {
        ui.pasteLink("https://www.youtube.com/watch?v=$id")
        // Without this, the test could scroll past the button before it is there.
        ui.findLabel("Add to queue")
        ui.clickAfterScrolling("Add to queue")
        toTop()
    }

    private fun toTop() = ui.waitFor("the top of the list") {
        val list = ui.nodes().firstOrNull { it.isScrollable }
        Unit.takeIf { list?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) != true }
    }

    private fun switchSetting(menu: String) {
        ui.click(context.getString(R.string.app_menu))
        ui.click(menu)
        val switch = ui.waitFor("the switch") { ui.nodes().firstOrNull { it.isCheckable } }
        assertTrue(switch.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
        ui.click("Done")
        ui.waitUntilGone("Done")
    }

    private fun requests(id: String) = server.requests().filter { it.method == "GET" && it.path == "/media/$id.m4a" }

    private fun asked(ids: List<String>) = ids.filter { requests(it).isNotEmpty() }.toSet()

    private fun awaitAsked(id: String, times: Int) =
        ui.waitFor("$times requests for $id", timeoutMs = 90_000) { Unit.takeIf { requests(id).size >= times } }

    private fun phases(): List<Phase> {
        var phases = emptyList<Phase>()
        instrumentation.runOnMainSync { phases = Downloads.get(context).items.value.map { it.phase } }
        return phases
    }

    private fun awaitPhases(wanted: List<Phase>) =
        ui.waitFor("the queue to be $wanted", timeoutMs = 60_000) { Unit.takeIf { phases() == wanted } }

    /** Android itself marks the notification of a service that really is in the foreground. */
    private fun awaitForegroundService() = ui.waitFor("the foreground service") {
        notification()?.takeIf { it.flags and Notification.FLAG_FOREGROUND_SERVICE != 0 }
    }

    private fun notification() = context.getSystemService(NotificationManager::class.java).activeNotifications
        .firstOrNull { it.id == DownloadNotification.ID }?.notification
}
