package io.takasoft.tanukidownloader

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch

/**
 * "Add to queue", Start, and the start on Wi-Fi, through the app's real screen and Android's own job scheduler.
 * The tests switch the device's Wi-Fi off and on. Mobile data stays on, so a download that wrongly went on without
 * Wi-Fi would be noticed. [WifiStartKilledTest] has the part that needs the app to be killed.
 */
@RunWith(AndroidJUnit4::class)
class WifiStartJourneyTest : Journey() {
    @get:Rule(order = -1) val network = WifiRule()
    private val settings = context.getSharedPreferences("download_settings", Context.MODE_PRIVATE)

    /** With "Start on Wi-Fi" off, added downloads wait, also on Wi-Fi. Start runs one, and Start all the rest. */
    @Test
    fun addedDownloadsWaitUntilTheyAreStarted() {
        val ids = List(3) { song("Queue $it") }
        settings.edit().putBoolean("start_on_wifi", false).commit()
        launch()
        ui.select("Audio (M4A)")
        for (id in ids) add(id)
        ui.scrollTo("Waiting. Tap Start to download.")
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
     * On the Wi-Fi that the phone already has, everything that is added starts by itself: one link, several links,
     * and a playlist. They still belong to Wi-Fi, so one that runs goes back to waiting without it.
     */
    @Test
    fun whatIsAddedOnWifiStartsAtOnce() {
        val tag = Fixtures.tag()
        val release = CountDownLatch(1)
        val held = song("Held on Wi-Fi", release)
        val single = song("Single")
        val several = List(2) { song("Several $it") }
        val listed = List(2) { song("Listed $it") }
        TestHooks.playlistJson = { _, _ ->
            JSONObject().put("_type", "playlist").put("id", "PLnow$tag").put("title", "Now $tag").put("entries",
                JSONArray(listed.map { JSONObject().put("id", it).put("title", "Listed") })).toString()
        }
        // Several pasted links are handled right away, as this setting says.
        settings.edit().putBoolean("queue_links", true).commit()
        try {
            launch()
            ui.select("Audio (M4A)")
            add(single)
            awaitSaved(MediaKind.AUDIO, single)
            ui.pasteLink(several.joinToString("\n") { "https://youtu.be/$it" })
            several.forEach { awaitSaved(MediaKind.AUDIO, it) }
            toTop()
            ui.pasteLink("https://www.youtube.com/playlist?list=PLnow$tag")
            ui.findLabel("2 selected", timeoutMs = 30_000)
            ui.click("Add to queue")
            listed.forEach { awaitSaved(MediaKind.AUDIO, it) }
            awaitPhases(List(4) { Phase.Done })

            toTop()
            add(held)
            awaitAsked(held, 1)
            network.off()
            awaitPhases(List(4) { Phase.Done } + Phase.Waiting)
            ui.scrollTo("Waiting for Wi-Fi.")
            network.on()
            awaitAsked(held, 2)
        } finally {
            release.countDown()
        }
        awaitSaved(MediaKind.AUDIO, held)
        awaitPhases(List(5) { Phase.Done })
        assertNothingLeftBehind()
    }

    /** What was cancelled or failed stays that way, although the phone is still on the Wi-Fi that started it. */
    @Test
    fun cancelledAndFailedDownloadsDontStartAgain() {
        val ids = listOf(song("Cancelled here", CountDownLatch(1)), song("Cancelled in the notification", CountDownLatch(1)))
        // Nothing is served for this one.
        val broken = Fixtures.videoId()
        launch()
        ui.select("Audio (M4A)")
        add(ids[0])
        awaitAsked(ids[0], 1)
        ui.clickAfterScrolling("Cancel")
        awaitPhases(listOf(Phase.Cancelled))
        toTop()
        add(ids[1])
        awaitAsked(ids[1], 1)
        checkNotNull(ui.waitFor("the progress notification") { notification() }).actions.single().actionIntent.send()
        awaitPhases(listOf(Phase.Cancelled, Phase.Cancelled))
        toTop()
        add(broken)
        val ended = listOf(Phase.Cancelled, Phase.Cancelled, Phase.Failed)
        awaitPhases(ended)

        // Neither at once, nor when the app is opened again.
        SystemClock.sleep(5_000)
        closeScreens()
        launch()
        SystemClock.sleep(5_000)
        assertEquals(ended, phases())
        assertEquals(listOf(1, 1), ids.map { requests(it).size })
        assertNothingLeftBehind()
    }

    /** Metered Wi-Fi starts nothing, and the entry says why. Once it isn't metered, the download starts, also with the app closed. */
    @Test
    fun meteredWifiDoesntStartADownload() {
        val id = song("Metered song")
        network.metered(true)
        launch()
        ui.select("Audio (M4A)")
        add(id)
        ui.scrollTo("Waiting, because this Wi-Fi is metered. Tap Start to download anyway.")
        SystemClock.sleep(5_000)
        assertEquals(emptySet<String>(), asked(listOf(id)))
        closeScreens()
        SystemClock.sleep(3_000)
        assertEquals(emptySet<String>(), asked(listOf(id)))
        network.metered(false)
        awaitSaved(MediaKind.AUDIO, id)
        awaitPhases(listOf(Phase.Done))
    }

    /** On Wi-Fi without working internet the traffic goes over mobile data, so nothing starts, and the entry says why. */
    @Test
    fun wifiWithoutInternetDoesntStartADownload() {
        val id = song("Offline song")
        network.off()
        launch()
        ui.select("Audio (M4A)")
        add(id)
        ui.scrollTo("Waiting for Wi-Fi.")
        network.onWithoutInternet()
        ui.scrollTo("Waiting, because this Wi-Fi has no internet yet.")
        SystemClock.sleep(5_000)
        assertEquals(emptySet<String>(), asked(listOf(id)))
    }

    /**
     * Older versions saved the Wi-Fi connection that an item was added on, and didn't start it there. After
     * the update it starts when the app is opened, on that same connection.
     */
    @Test
    fun itemsHeldBackByAnOlderVersionStart() {
        val id = song("Held song")
        settings.edit().putBoolean("start_on_wifi", false).commit()
        launch()
        ui.select("Audio (M4A)")
        add(id)
        val history = File(context.filesDir, DownloadHistory.FILE_NAME)
        ui.waitFor("the song in the saved queue") { Unit.takeIf { history.isFile && "\"Waiting\"" in history.readText() } }
        finishActivities()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        val saved = JSONObject(history.readText())
        saved.getJSONArray("items").getJSONObject(0).put("heldOn", "$boot:${checkNotNull(manager.activeNetwork).networkHandle}")
        history.writeText(saved.toString())
        settings.edit().remove("start_on_wifi").commit()
        launch()
        awaitSaved(MediaKind.AUDIO, id)
        awaitPhases(listOf(Phase.Done))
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

    /** With the setting off nothing starts, and turning it on starts what waits on the Wi-Fi the phone has. */
    @Test
    fun theSettingTurnsItOff() {
        val id = song("Setting song")
        network.off()
        launch()
        ui.select("Audio (M4A)")
        add(id)
        switchSetting(from = true)
        ui.scrollTo("Waiting. Tap Start to download.")
        network.on()
        SystemClock.sleep(6_000)
        assertEquals(emptySet<String>(), asked(listOf(id)))

        toTop()
        switchSetting(from = false)
        awaitSaved(MediaKind.AUDIO, id)
        awaitPhases(listOf(Phase.Done))
    }

    /**
     * With "New links" set to "Add to queue", a shared link waits for Wi-Fi. The entry comes on screen and says so, a
     * second share doesn't start it, and Wi-Fi does. The next one starts at once.
     */
    @Test
    fun aSharedLinkWaitsForWifiWhenTheSettingSaysSo() {
        val id = song("Shared later")
        val next = song("Shared on Wi-Fi")
        network.off()
        launch()
        ui.select("Audio (M4A)")
        openSettings()
        ui.scrollTo("Add to queue")
        ui.select("Add to queue")
        closeSettings()
        share("https://youtu.be/$id")
        ui.waitFor("the waiting entry on screen") {
            val shown = ui.nodes().filter { it.isVisibleToUser }.mapNotNull { it.text?.toString() }
            Unit.takeIf { "Waiting for Wi-Fi." in shown && "Start" in shown && "youtube.com" in shown }
        }
        share("https://youtu.be/$id")
        awaitToast(context.getString(R.string.already_queued))
        SystemClock.sleep(3_000)
        assertEquals(listOf(Phase.Waiting), phases())
        assertEquals(emptySet<String>(), asked(listOf(id)))

        // The setting and the waiting entry are still there after a restart.
        finishActivities()
        launch()
        openSettings()
        assertTrue(generateSequence(ui.scrollTo("Add to queue")) { it.parent }.first { it.isCheckable }.isChecked)
        closeSettings()
        network.on()
        awaitSaved(MediaKind.AUDIO, id)
        share("https://youtu.be/$next")
        awaitSaved(MediaKind.AUDIO, next)
        awaitPhases(listOf(Phase.Done, Phase.Done))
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

    private fun switchSetting(from: Boolean) {
        openSettings()
        fun switch() = generateSequence(ui.scrollTo("Start on Wi-Fi")) { it.parent }.first { it.isCheckable }
        assertEquals(from, switch().isChecked)
        assertTrue(switch().performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
        ui.waitFor("the switch to change") { Unit.takeIf { switch().isChecked != from } }
        closeSettings()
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
