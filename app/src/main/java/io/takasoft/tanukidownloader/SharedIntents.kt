package io.takasoft.tanukidownloader

import android.content.Intent

/**
 * Decides whether an incoming share is new. A share can start a download at once, so the same
 * intent must never be acted on twice: Android hands the activity its old intent again when it is
 * reopened from recents, and an intent the activity already handled carries the [HANDLED] mark.
 * Rotation is covered separately, because the activity only reads its intent on a fresh start.
 */
object SharedIntents {
    const val HANDLED = "io.takasoft.tanukidownloader.HANDLED"

    fun shouldHandle(flags: Int, handled: Boolean): Boolean =
        !handled && flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
}
