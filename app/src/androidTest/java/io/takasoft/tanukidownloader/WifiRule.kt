package io.takasoft.tanukidownloader

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.ExternalResource

/**
 * Switches the device's Wi-Fi, and always turns it on again after a test, also after a failure. The small test
 * image has no access point for mobile data, so this adds one for the test and removes it again. A phone has its own.
 */
class WifiRule : ExternalResource() {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val manager = instrumentation.targetContext.getSystemService(ConnectivityManager::class.java)
    private val ui = UiDriver(instrumentation)

    public override fun before() {
        if ("No result found" in shell("content query --uri $ACCESS_POINTS --projection _id")) {
            shell("content insert --uri $ACCESS_POINTS --bind name:s:$NAME --bind numeric:s:310260 --bind mcc:s:310 " +
                "--bind mnc:s:260 --bind apn:s:tanuki.test --bind type:s:default --bind current:i:1 --bind carrier_enabled:i:1")
        }
        on()
    }

    public override fun after() {
        shell("content delete --uri $ACCESS_POINTS --where name='$NAME'")
        on()
    }

    fun on() {
        shell("svc wifi enable")
        ui.waitFor("Wi-Fi", timeoutMs = 60_000) { Unit.takeIf { usesWifi() == true } }
    }

    /** Waits for mobile data too, which a download must not use then. */
    fun off() {
        shell("svc data enable")
        shell("svc wifi disable")
        ui.waitFor("mobile data", timeoutMs = 60_000) { Unit.takeIf { usesWifi() == false } }
    }

    /** Null without a working connection. */
    private fun usesWifi(): Boolean? = manager.getNetworkCapabilities(manager.activeNetwork)
        ?.takeIf { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
        ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes().decodeToString() }

    private companion object {
        const val ACCESS_POINTS = "content://telephony/carriers"
        const val NAME = "TanukiTest"
    }
}
