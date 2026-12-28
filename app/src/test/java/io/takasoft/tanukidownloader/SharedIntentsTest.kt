package io.takasoft.tanukidownloader

import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedIntentsTest {
    @Test
    fun onlyAFreshShareIsHandled() {
        assertTrue(SharedIntents.shouldHandle(Intent.FLAG_ACTIVITY_NEW_TASK, handled = false))
        // The same intent delivered again after the activity acted on it.
        assertFalse(SharedIntents.shouldHandle(Intent.FLAG_ACTIVITY_NEW_TASK, handled = true))
        // Reopening the app from recents hands back the old share.
        assertFalse(SharedIntents.shouldHandle(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY, handled = false))
    }

    @Test
    fun theLinkBoxHintFollowsThePastedLinkSetting() {
        assertTrue(LinkInput.hint(previewPasted = true).contains("preview"))
        assertTrue(LinkInput.hint(previewPasted = false).contains("right away"))
        assertNotEquals(LinkInput.hint(true), LinkInput.hint(false))
    }
}
