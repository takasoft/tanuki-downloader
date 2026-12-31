package io.takasoft.tanukidownloader

import android.annotation.SuppressLint
import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

private const val TAG = "TanukiDownloader"

/**
 * What the phone is connected to, as far as waiting downloads care. [wifi] is whether the phone's traffic goes through
 * Wi-Fi. While Wi-Fi has no working internet, Android sends the traffic over mobile data if it can, and then only
 * [unusedWifi] is set.
 */
data class Connection(val wifi: Boolean = false, val metered: Boolean = false, val validated: Boolean = false,
                      val unusedWifi: Boolean = false) {
    /** Wi-Fi that Android treats as metered, such as another phone's hotspot, would use up mobile data too. */
    val lost: Boolean get() = !wifi || metered

    /** Whether waiting downloads start on this connection. */
    val ready: Boolean get() = !lost && validated

    /** Whether the phone is on Wi-Fi that doesn't have working internet, or not yet. */
    val offline: Boolean get() = unusedWifi || wifi && !validated
}

/** The Android jobs that watch for Wi-Fi while something waits. Their numbers stay clear of WorkManager's. */
internal enum class WifiJob(val id: Int) {
    /** Runs once there is Wi-Fi, and starts what waits. Android stops it after about 10 minutes. */
    ARRIVE(1_410_000_001),

    /**
     * The same as a user-initiated data transfer, from Android 14 on. It may run for hours, but Android only takes it
     * while the app is on screen. It is scheduled ahead for that reason, also while the phone is on metered Wi-Fi.
     * It then finds nothing to start, and Android tries it again after growing pauses.
     */
    TRANSFER(1_410_000_002),

    /** Runs once the phone has left metered Wi-Fi for another network, such as mobile data, and schedules [ARRIVE]. */
    LEAVE(1_410_000_003),

    /** Looks once an hour, on Wi-Fi only, whether it is still metered. For phones without mobile data. */
    CHECK(1_410_000_004);

    companion object {
        /**
         * The jobs to have while something is [waiting] or [running]. A job with a network condition runs at once when
         * it is met. No condition fits only Wi-Fi that isn't metered, because Android counts most VPNs as metered. So
         * on metered Wi-Fi, only its end can be waited for. [justRan] had nothing to start, so it isn't scheduled again
         * right away, which could go on in a loop.
         */
        fun wanted(waiting: Boolean, running: Boolean, connection: Connection, justRan: WifiJob? = null): Set<WifiJob> = when {
            running -> setOf(ARRIVE, TRANSFER)
            !waiting -> emptySet()
            connection.ready || !connection.metered && justRan != ARRIVE -> setOf(ARRIVE, TRANSFER)
            else -> setOf(TRANSFER, LEAVE, CHECK) - setOfNotNull(justRan.takeIf { it == LEAVE })
        }
    }
}

/**
 * Starts waiting downloads whenever the phone is on Wi-Fi, also while the app is closed, and puts them back to
 * waiting when Wi-Fi is lost. [WifiJob]s bring the app back for that. Belongs to [Downloads] and shares its [scope].
 *
 * Only [Phase.Waiting] items start. Cancelled and failed ones never go back to that by themselves, so they can't start
 * again and again on the same Wi-Fi.
 *
 * A job also keeps the app running while it downloads. How long Android allows depends on its version:
 *
 * - Android 14 and newer: hours, with [WifiJob.TRANSFER]. Only [WifiJob.ARRIVE] is there after a restart, or when
 *   Wi-Fi comes back during one of the transfer's pauses.
 * - Android 10 and 11: no limit, with a foreground service, which a job may start there.
 * - Android 12 and 13: the same. They refuse most services that start in the background, but not one that a job of
 *   the system is bound to, so [WifiStartService] has to be both. If a phone refuses it all the same, only
 *   [WifiJob.ARRIVE] is left with its 10 minutes. What isn't done by then waits again and goes on in the next job,
 *   from where it stopped.
 */
internal class WifiStart(private val app: Application, private val downloads: Downloads, private val scope: CoroutineScope) {
    private val preferences = app.getSharedPreferences(DownloadViewModel.PREFS, Context.MODE_PRIVATE)
    private val scheduler = app.getSystemService(JobScheduler::class.java)
    private val manager = app.getSystemService(ConnectivityManager::class.java)
    private val notification = DownloadNotification(app)
    private val main = Handler(Looper.getMainLooper())

    /** Running jobs, each waiting until the downloads are done. */
    private val held = mutableMapOf<Int, Job>()
    private var foreground = false
    private val _connection = MutableStateFlow(read())
    val connection = _connection.asStateFlow()

    private inner class Callback : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { refresh() }
        override fun onLost(network: Network) { refresh() }
    }

    /** One for the network in use, and one for Wi-Fi that isn't used because it has no internet. */
    private val callbacks = listOf(Callback(), Callback())

    var enabled: Boolean = preferences.getBoolean(DownloadViewModel.START_ON_WIFI, DownloadViewModel.DEFAULT_START_ON_WIFI)
        set(value) {
            if (field == value) return
            field = value
            preferences.edit().putBoolean(DownloadViewModel.START_ON_WIFI, value).apply()
            refresh()
            arm(fresh = true)
        }

    /** Whether the app is on screen. */
    var visible = false
        set(value) {
            field = value
            if (value) {
                refresh()
                // Only now does Android take a transfer job, or start one again that is in a long pause.
                arm(fresh = true)
                holdInForeground()
            }
        }

    init {
        manager.registerDefaultNetworkCallback(callbacks[0], main)
        manager.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callbacks[1], main)
        scope.launch {
            downloads.historyLoaded.await()
            // An app that was killed can't take its notification away.
            notification.clear()
            launch {
                downloads.items.map { items -> items.filter { it.phase == Phase.Waiting }.map { it.id } to running() }
                    .distinctUntilChanged().collect { arm() }
            }
            downloads.items.map { running() }.distinctUntilChanged().collect { if (it) showProgress() }
        }
    }

    /** Whether something that Wi-Fi started isn't done yet. */
    private fun running() = downloads.items.value.any { it.runsOnWifi }

    private fun waiting() = downloads.items.value.any { it.phase == Phase.Waiting }

    private fun read(): Connection {
        fun validated(capabilities: NetworkCapabilities) = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val active = manager.getNetworkCapabilities(manager.activeNetwork)
        if (active == null || !active.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return Connection(unusedWifi = anyWifi()?.let { !validated(it) } == true)
        }
        // A VPN is a network of its own that can stay up when Wi-Fi changes, and counts as metered unless it says
        // otherwise. The Wi-Fi below it is what matters.
        val own = if (isWifi(active)) active else anyWifi() ?: active
        return Connection(wifi = true, metered = !own.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED), validated(active))
    }

    @Suppress("DEPRECATION")
    private fun anyWifi() = manager.allNetworks.firstNotNullOfOrNull { manager.getNetworkCapabilities(it)?.takeIf(::isWifi) }

    private fun isWifi(capabilities: NetworkCapabilities) =
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)

    /** The connection as it is now. A change stops downloads that need Wi-Fi, or gets the jobs ready for them. */
    fun refresh(): Connection {
        val now = read()
        if (now != connection.value) {
            _connection.value = now
            Log.i(TAG, "Wi-Fi: ${if (now.wifi) "connected" else "none"}, metered=${now.metered}, checked=${now.validated}")
            // Posted, because this is also called while a download is failing or starting.
            main.post {
                if (connection.value.lost) downloads.pauseWifiRun()
                arm(fresh = true)
            }
        }
        return now
    }

    /**
     * Starts what waits if it can start now, schedules the jobs that fit the queue and the connection, and cancels the
     * others. [fresh] also restarts a [WifiJob.TRANSFER] that is in a long pause.
     */
    private fun arm(justRan: WifiJob? = null, fresh: Boolean = false) {
        if (!downloads.historyLoaded.isCompleted) return
        // On screen nothing has to wait for Android to run a job. The jobs then keep it going when the app is closed.
        if (visible && enabled && waiting()) {
            downloads.startOnWifi(refresh())
            holdInForeground()
        }
        val wanted = if (enabled || running()) WifiJob.wanted(waiting(), running(), connection.value, justRan) else emptySet()
        for (job in WifiJob.entries) {
            // Scheduling or cancelling a running job would stop it.
            if (job.id in held) continue
            if (job == WifiJob.TRANSFER && (Build.VERSION.SDK_INT < 34 || job in wanted && !visible)) continue
            if (job !in wanted) scheduler.cancel(job.id)
            else if (scheduler.getPendingJob(job.id) == null || fresh && job == WifiJob.TRANSFER) {
                if (scheduler.schedule(info(job)) != JobScheduler.RESULT_SUCCESS) Log.w(TAG, "Android refused the job $job")
            }
        }
    }

    private fun info(job: WifiJob): JobInfo {
        val network = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        if (job == WifiJob.LEAVE) {
            // Any one of these is enough.
            for (transport in listOf(NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.TRANSPORT_ETHERNET,
                NetworkCapabilities.TRANSPORT_BLUETOOTH)) network.addTransportType(transport)
        } else network.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        val builder = JobInfo.Builder(job.id, ComponentName(app, WifiStartService::class.java))
            .setRequiredNetwork(network.build()).setPersisted(true)
        if (job == WifiJob.CHECK) builder.setPeriodic(TimeUnit.HOURS.toMillis(1))
        if (job == WifiJob.TRANSFER && Build.VERSION.SDK_INT >= 34) {
            builder.setUserInitiated(true).setBackoffCriteria(TimeUnit.MINUTES.toMillis(15), JobInfo.BACKOFF_POLICY_EXPONENTIAL)
        }
        return builder.build()
    }

    /** Runs [params]' job: starts what the connection lets start, and holds on until it is done. */
    fun startJob(service: JobService, params: JobParameters) {
        val job = WifiJob.entries.first { it.id == params.jobId }
        lateinit var hold: Job
        hold = scope.launch(start = CoroutineStart.LAZY) {
            downloads.historyLoaded.await()
            // An update is about to end the app. The new version schedules the jobs again.
            downloads.awaitResumed()
            if (enabled) downloads.startOnWifi(refresh())
            if (running()) {
                Log.i(TAG, "$job holds the downloads that Wi-Fi started")
                if (job == WifiJob.TRANSFER && Build.VERSION.SDK_INT >= 34) {
                    service.setNotification(params, DownloadNotification.ID, notification.build(downloads.items.value),
                        JobService.JOB_END_NOTIFICATION_POLICY_REMOVE)
                }
                holdInForeground()
                downloads.items.first { !running() }
                // Android stops a job itself when its network is gone, and then runs it again without a pause.
                if (connection.value.lost) delay(10_000)
            }
            downloads.awaitWritten()
            // The user has to open the app before Android takes another transfer, so this one is kept while items wait.
            service.jobFinished(params, job == WifiJob.TRANSFER && enabled && waiting())
            // After the job's own message to Android. Until then it still counts as running there.
            main.post {
                if (held[job.id] === hold) held.remove(job.id)
                arm(justRan = job)
            }
        }
        held[job.id] = hold
        hold.start()
    }

    /** Android stops the job of [params]. Returns whether it should run again. */
    fun stopJob(params: JobParameters): Boolean {
        Log.i(TAG, "Android stopped job ${params.jobId}" + if (Build.VERSION.SDK_INT >= 31) ", reason ${params.stopReason}" else "")
        held.remove(params.jobId)?.cancel()
        // On screen, downloads go on like the ones that the user started.
        val lost = refresh().lost
        if (lost || held.isEmpty() && !foreground && !visible) downloads.pauseWifiRun()
        if (!lost && params.jobId == WifiJob.ARRIVE.id && running()) scope.launch {
            // Android's own next try can be 10 minutes late, because the timer behind it is not exact. A new job runs
            // as soon as Android has room for it. The old one is still there if the app is killed before this.
            downloads.items.first { !running() }
            downloads.awaitWritten()
            if (enabled && WifiJob.ARRIVE.id !in held && waiting() && connection.value.ready) scheduler.schedule(info(WifiJob.ARRIVE))
        }
        return enabled && (running() || waiting())
    }

    /** Before Android 14, keeps the downloads running with a foreground service where Android allows it to start. */
    private fun holdInForeground() {
        if (Build.VERSION.SDK_INT >= 34 || foreground || !running()) return
        try {
            app.startForegroundService(Intent(app, WifiStartService::class.java).setAction(WifiStartService.HOLD))
        } catch (e: IllegalStateException) {
            // Android 12 and 13 can refuse it in the background. The job itself is enough for shorter downloads.
            Log.i(TAG, "no foreground service: ${e.message}")
        }
    }

    /** Runs in the foreground service until the downloads are done. */
    fun holdForeground(service: WifiStartService) {
        // Android expects this call after every start, also when there is nothing left to do.
        service.startForeground(DownloadNotification.ID, notification.build(downloads.items.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (foreground) return
        foreground = true
        scope.launch {
            // Wi-Fi can come back and start downloads again while the queue is being saved.
            do {
                downloads.items.first { !running() }
                downloads.awaitWritten()
            } while (running())
            foreground = false
            service.stopForeground(android.app.Service.STOP_FOREGROUND_REMOVE)
            service.stopSelf()
        }
    }

    private suspend fun showProgress() {
        notification.begin()
        while (running()) {
            notification.show(downloads.items.value)
            delay(1_000)
        }
        notification.clear()
    }

    /** Whether the service was started to stay in the foreground and still is. */
    val inForeground get() = foreground

    /** Schedules the jobs once the queue is loaded. */
    suspend fun ready() {
        downloads.historyLoaded.await()
        refresh()
        arm()
    }

    /** For device tests. See [Downloads.forget]. */
    fun close() {
        callbacks.forEach(manager::unregisterNetworkCallback)
        main.removeCallbacksAndMessages(null)
        WifiJob.entries.forEach { scheduler.cancel(it.id) }
        notification.clear()
    }
}

/** Runs the [WifiJob]s, and the foreground service of Android 13 and older. Everything else is in [WifiStart]. */
// WorkManager counts its job numbers up from 0, so it never gets to the ones in WifiJob.
@SuppressLint("SpecifyJobSchedulerIdRange")
class WifiStartService : JobService() {
    private val wifi get() = Downloads.get(this).wifi

    override fun onStartJob(params: JobParameters): Boolean {
        wifi.startJob(this, params)
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = wifi.stopJob(params)

    override fun onNetworkChanged(params: JobParameters) {
        wifi.refresh()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            HOLD -> wifi.holdForeground(this)
            CANCEL -> Downloads.get(this).cancelWifiRun()
        }
        if (!wifi.inForeground) stopSelf(startId)
        return START_NOT_STICKY
    }

    companion object {
        const val HOLD = "io.takasoft.tanukidownloader.HOLD"
        const val CANCEL = "io.takasoft.tanukidownloader.CANCEL"
    }
}

/** Gets the jobs ready after a restart of the phone, and after an update, which can stop a running job. */
class WifiStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val result = goAsync()
        val downloads = Downloads.get(context)
        downloads.launch {
            downloads.wifi.ready()
            result.finish()
        }
    }
}
