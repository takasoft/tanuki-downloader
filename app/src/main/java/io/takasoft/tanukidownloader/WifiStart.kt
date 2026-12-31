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
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

private const val TAG = "TanukiDownloader"

/**
 * What the phone is connected to, as far as waiting downloads care. [wifi] names the Wi-Fi connection that the
 * phone's traffic goes through, or is null without one. Android gives every new connection another number, also when
 * it is to the same router, so the name tells whether the phone has connected again.
 */
internal data class Connection(val wifi: String? = null, val metered: Boolean = false, val validated: Boolean = false) {
    /** Wi-Fi that Android treats as metered, such as another phone's hotspot, would use up mobile data too. */
    val lost: Boolean get() = wifi == null || metered

    /** Whether this connection starts [item]. The one that the phone already had when the item was added doesn't. */
    fun starts(item: DownloadItem) = !lost && validated && item.phase == Phase.Waiting && item.heldOn != wifi
}

/** The Android jobs that watch for Wi-Fi while something waits. Their numbers stay clear of WorkManager's. */
internal enum class WifiJob(val id: Int) {
    /** Runs once there is Wi-Fi, and starts what waits. Android stops it after about 10 minutes. */
    ARRIVE(1_410_000_001),

    /**
     * The same as a user-initiated data transfer, from Android 14 on. It may run for hours, but Android only takes it
     * while the app is on screen. It is scheduled ahead for that reason, also when the phone is on Wi-Fi already.
     * It then finds nothing to start, and Android tries it again after growing pauses.
     */
    TRANSFER(1_410_000_002),

    /** Runs once the phone has left Wi-Fi for another network, such as mobile data, and schedules [ARRIVE]. */
    LEAVE(1_410_000_003),

    /** Looks once an hour, on Wi-Fi only, whether it is still the same connection. For phones without mobile data. */
    CHECK(1_410_000_004);

    companion object {
        /**
         * The jobs to have for the [waiting] items. A job with a network condition runs at once when it is met, so
         * while the phone stays on the Wi-Fi it had, only its end can be waited for. [justRan] had nothing to
         * start, so it isn't scheduled again right away, which could go on in a loop.
         */
        fun wanted(waiting: List<DownloadItem>, running: Boolean, connection: Connection, justRan: WifiJob? = null): Set<WifiJob> = when {
            running -> setOf(ARRIVE, TRANSFER)
            waiting.isEmpty() -> emptySet()
            waiting.any(connection::starts) || connection.wifi == null && justRan != ARRIVE -> setOf(ARRIVE, TRANSFER)
            else -> setOf(TRANSFER, LEAVE, CHECK) - setOfNotNull(justRan.takeIf { it == LEAVE })
        }
    }
}

/**
 * Starts waiting downloads when the phone connects to Wi-Fi, also while the app is closed, and puts them back to
 * waiting when Wi-Fi is lost. [WifiJob]s bring the app back for that. Belongs to [Downloads] and shares its [scope].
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
    private val boot = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, 0)

    /** Running jobs, each waiting until the downloads are done. */
    private val held = mutableMapOf<Int, Job>()
    private var foreground = false
    private var connection = read()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { refresh() }
        override fun onLost(network: Network) { refresh() }
    }

    var enabled: Boolean = preferences.getBoolean(DownloadViewModel.START_ON_WIFI, DownloadViewModel.DEFAULT_START_ON_WIFI)
        set(value) {
            if (field == value) return
            field = value
            preferences.edit().putBoolean(DownloadViewModel.START_ON_WIFI, value).apply()
            // Turning it on is no new connection, so nothing starts on the Wi-Fi that the phone has now.
            if (value) downloads.holdWaiting(refresh().wifi)
            arm(fresh = true)
        }

    /** Whether the app is on screen. */
    var visible = false
        set(value) {
            field = value
            if (value) {
                refresh()
                // Only now does Android take a transfer job, or start one again that is in a long pause.
                arm(fresh = connection.lost || running() || waiting().any(connection::starts))
                holdInForeground()
            }
        }

    init {
        manager.registerDefaultNetworkCallback(callback, main)
        scope.launch {
            downloads.historyLoaded.await()
            // An app that was killed can't take its notification away.
            notification.clear()
            launch {
                downloads.items.map { items -> items.filter { it.phase == Phase.Waiting }.map { it.id to it.heldOn } to running() }
                    .distinctUntilChanged().collect { arm() }
            }
            downloads.items.map { running() }.distinctUntilChanged().collect { if (it) showProgress() }
        }
    }

    /** Whether something that Wi-Fi started isn't done yet. */
    private fun running() = downloads.items.value.any { it.runsOnWifi }

    private fun waiting() = downloads.items.value.filter { it.phase == Phase.Waiting }

    private fun read(): Connection {
        val active = manager.activeNetwork ?: return Connection()
        val capabilities = manager.getNetworkCapabilities(active) ?: return Connection()
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return Connection()
        val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        // A VPN is a network of its own that can stay up when Wi-Fi changes, and counts as metered unless it says
        // otherwise. The Wi-Fi below it is what matters.
        val (network, own) = if (isWifi(capabilities)) active to capabilities else {
            @Suppress("DEPRECATION")
            manager.allNetworks.firstNotNullOfOrNull { network ->
                manager.getNetworkCapabilities(network)?.takeIf(::isWifi)?.let { network to it }
            } ?: (active to capabilities)
        }
        return Connection("$boot:${network.networkHandle}",
            metered = !own.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED), validated)
    }

    private fun isWifi(capabilities: NetworkCapabilities) =
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)

    /** The connection as it is now. A change stops downloads that need Wi-Fi, or gets the jobs ready for them. */
    fun refresh(): Connection {
        val now = read()
        if (now != connection) {
            connection = now
            Log.i(TAG, "Wi-Fi: ${if (now.wifi == null) "none" else "connected"}, metered=${now.metered}, checked=${now.validated}")
            // Posted, because this is also called while a download is being added or is failing.
            main.post {
                if (connection.lost) downloads.pauseWifiRun()
                arm(fresh = true)
            }
        }
        return now
    }

    /** Schedules the jobs that fit the queue and the connection, and cancels the others. [fresh] also restarts a [WifiJob.TRANSFER] that is in a long pause. */
    private fun arm(justRan: WifiJob? = null, fresh: Boolean = false) {
        if (!downloads.historyLoaded.isCompleted) return
        val wanted = if (enabled || running()) WifiJob.wanted(waiting(), running(), connection, justRan) else emptySet()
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
                if (connection.lost) delay(10_000)
            }
            downloads.awaitWritten()
            // The user has to open the app before Android takes another transfer, so this one is kept while items wait.
            service.jobFinished(params, job == WifiJob.TRANSFER && enabled && waiting().isNotEmpty())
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
            if (enabled && WifiJob.ARRIVE.id !in held && waiting().any(connection::starts)) scheduler.schedule(info(WifiJob.ARRIVE))
        }
        return enabled && (running() || waiting().isNotEmpty())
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
        manager.unregisterNetworkCallback(callback)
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

/** After a restart of the phone every Wi-Fi connection is a new one, and an update can stop a running job. */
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
