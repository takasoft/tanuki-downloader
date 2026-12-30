package io.takasoft.tanukidownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiStartTest {
    private val home = Connection("1:100", validated = true)
    private val none = Connection()
    private fun waiting(heldOn: String? = null) = DownloadItem("i", "u", MediaKind.AUDIO, 1, phase = Phase.Waiting, heldOn = heldOn)

    @Test fun onlyAnotherWifiConnectionStartsAnItem() {
        assertTrue(home.starts(waiting()))
        assertFalse("the Wi-Fi it was added on", home.starts(waiting(heldOn = "1:100")))
        assertTrue("the same router, connected again", Connection("1:104", validated = true).starts(waiting(heldOn = "1:100")))
        assertTrue("the same number after a restart", Connection("2:100", validated = true).starts(waiting(heldOn = "1:100")))
        assertFalse("mobile data or no network", none.starts(waiting()))
        assertFalse("a hotspot", home.copy(metered = true).starts(waiting()))
        assertFalse("a sign-in page", home.copy(validated = false).starts(waiting()))
        assertFalse("already started", home.starts(waiting().copy(phase = Phase.Downloading)))
    }

    @Test fun theJobsFitWhatTheItemsWaitFor() {
        val arrive = setOf(WifiJob.ARRIVE, WifiJob.TRANSFER)
        val leave = setOf(WifiJob.TRANSFER, WifiJob.LEAVE, WifiJob.CHECK)
        val held = listOf(waiting(heldOn = "1:100"))
        assertEquals(emptySet<WifiJob>(), WifiJob.wanted(emptyList(), false, home))
        assertEquals(arrive, WifiJob.wanted(held, false, none))
        assertEquals(arrive, WifiJob.wanted(held + waiting(), false, home))
        assertEquals(leave, WifiJob.wanted(held, false, home))
        assertEquals(leave, WifiJob.wanted(listOf(waiting()), false, home.copy(metered = true)))
        assertEquals("kept until the downloads are done", arrive, WifiJob.wanted(emptyList(), true, home))
    }

    /** A job whose network condition is met runs at once, so one that found nothing to do must not come back right away. */
    @Test fun aJobWithNothingToDoIsNotScheduledAgainAtOnce() {
        val held = listOf(waiting(heldOn = "1:100"))
        assertFalse(WifiJob.ARRIVE in WifiJob.wanted(listOf(waiting()), false, none, justRan = WifiJob.ARRIVE))
        assertFalse(WifiJob.LEAVE in WifiJob.wanted(held, false, home, justRan = WifiJob.LEAVE))
        assertTrue(WifiJob.ARRIVE in WifiJob.wanted(held, false, none, justRan = WifiJob.LEAVE))
    }
}
