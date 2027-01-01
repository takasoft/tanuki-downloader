package io.takasoft.tanukidownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiStartTest {
    private val home = Connection(wifi = true, validated = true)
    private val hotspot = home.copy(metered = true)
    private val noInternet = home.copy(validated = false)
    private val none = Connection()

    @Test fun onlyWorkingUnmeteredWifiStartsDownloads() {
        assertTrue(home.ready)
        for (other in listOf(hotspot, noInternet, none, Connection(unusedWifi = true))) assertFalse("$other", other.ready)
        // A short loss of the internet stops nothing, unlike a change to another network.
        assertFalse(noInternet.lost)
        for (other in listOf(hotspot, none, Connection(unusedWifi = true))) assertTrue("$other", other.lost)
    }

    @Test fun aWaitingEntrySaysWhyItDoesntStart() {
        val item = DownloadItem("a", "https://www.youtube.com/watch?v=aaaaaaaaaaa", MediaKind.AUDIO, 1, phase = Phase.Waiting)
        fun texts(connection: Connection, startOnWifi: Boolean = true) = FileWords.all.map { EntryDetails.status(item, it, startOnWifi, connection) }
        assertEquals(listOf("Waiting for Wi-Fi.", "Wi-Fi接続を待っています。", "Esperando una conexión Wi-Fi."), texts(none))
        val metered = listOf("Waiting, because this Wi-Fi is metered. Tap Start to download anyway.",
            "このWi-Fiは従量制のため、待機中です。このままダウンロードするには「開始」をタップしてください。",
            "En espera, porque esta red Wi-Fi es de uso medido. Toca Empezar para descargar de todos modos.")
        assertEquals(metered, texts(hotspot))
        assertEquals("it wouldn't start with internet either", metered, texts(hotspot.copy(validated = false)))
        val offline = listOf("Waiting, because this Wi-Fi has no internet yet.", "このWi-Fiはまだインターネットにつながっていないため、待機中です。",
            "En espera, porque esta red Wi-Fi todavía no tiene internet.")
        for (connection in listOf(noInternet, Connection(unusedWifi = true))) assertEquals(offline, texts(connection))
        for (connection in listOf(home, hotspot, none)) assertEquals("Waiting. Tap Start to download.", texts(connection, startOnWifi = false).first())
    }

    @Test fun theJobsFitWhatTheItemsWaitFor() {
        val arrive = setOf(WifiJob.ARRIVE, WifiJob.TRANSFER)
        val leave = setOf(WifiJob.TRANSFER, WifiJob.LEAVE, WifiJob.CHECK)
        fun wanted(connection: Connection) = WifiJob.wanted(waiting = true, running = false, connection)
        assertEquals(emptySet<WifiJob>(), WifiJob.wanted(waiting = false, running = false, home))
        for (connection in listOf(home, none, noInternet)) assertEquals("$connection", arrive, wanted(connection))
        assertEquals(leave, wanted(hotspot))
        assertEquals("kept until the downloads are done", arrive, WifiJob.wanted(waiting = false, running = true, home))
    }

    /** A job whose network condition is met runs at once, so one that found nothing to do must not come back right away. */
    @Test fun aJobWithNothingToDoIsNotScheduledAgainAtOnce() {
        fun after(job: WifiJob, connection: Connection) = WifiJob.wanted(waiting = true, running = false, connection, justRan = job)
        assertFalse(WifiJob.ARRIVE in after(WifiJob.ARRIVE, none))
        assertFalse(WifiJob.ARRIVE in after(WifiJob.ARRIVE, hotspot))
        assertFalse(WifiJob.LEAVE in after(WifiJob.LEAVE, hotspot))
        assertTrue(WifiJob.ARRIVE in after(WifiJob.LEAVE, none))
        assertTrue("added while the job was ending", WifiJob.ARRIVE in after(WifiJob.ARRIVE, home))
    }
}
