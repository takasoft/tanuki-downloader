package io.takasoft.tanukidownloader

import android.annotation.SuppressLint
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import java.io.File
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val TAG = "TanukiDownloader"

/** What an update is doing. Without one, nothing was asked for. */
internal sealed interface UpdateStep {
    val release: Release

    data class Downloading(override val release: Release, val bytes: Long) : UpdateStep
    data class Checking(override val release: Release) : UpdateStep
    /** Downloads or conversions are running, and installing would cut them off. */
    data class Waiting(override val release: Release) : UpdateStep
    /** The file is there, but the user has left the page, so installing needs another tap. */
    data class Ready(override val release: Release, val declined: Boolean = false) : UpdateStep
    /** Android doesn't allow this app to install anything yet. [refused] is set once the user came back without allowing it. */
    data class NeedsPermission(override val release: Release, val refused: Boolean) : UpdateStep
    /** Android's settings are open for that permission. */
    data class Allowing(override val release: Release) : UpdateStep
    /** Android has the file. */
    data class Installing(override val release: Release) : UpdateStep
    data class Failed(override val release: Release, val problem: UpdateProblem, val detail: String? = null) : UpdateStep
}

/** What "Check for updates" is doing or found. [problem] is null after a check that worked. */
internal data class UpdateCheck(val running: Boolean = false, val problem: UpdateProblem? = null, val until: Long? = null)

internal data class UpdateState(
    /** The installed version, see [Releases.installedMinute]. */
    val installed: Int,
    /** Whether this copy came from the project's releases. Any other one can only show the notes. */
    val canUpdate: Boolean,
    val releases: List<Release> = emptyList(),
    val daily: Boolean = true,
    /** Whether test versions are offered too. */
    val tests: Boolean = false,
    val skipped: String? = null,
    val check: UpdateCheck? = null,
    val step: UpdateStep? = null,
    /** One of Android's own screens that the app has to open now: the permission's settings, or its question before installing. */
    val screen: Intent? = null,
    /** The version before the last update, or [installed] without one. */
    val previous: Int = installed,
    /** The app was updated, and the user hasn't seen what changed. */
    val news: Boolean = false,
) {
    /** The version that can be installed now, also a skipped one. */
    val offered: Release? get() = step?.release ?: if (canUpdate) Releases.newest(releases, installed, tests) else null

    /** The version that the banner on the main screen is about. */
    val banner: Release? get() = offered?.takeIf { step != null || it.version != skipped }

    /** The notes of every version that comes with [release], also the ones in between. */
    fun notesFor(release: Release) = Releases.between(releases, installed, release.minute, tests)

    /** What the last update brought. */
    val newsNotes: List<Release> get() = Releases.between(releases, previous, installed, tests)

    /** The installed version and the ones before it. */
    val history: List<Release> get() = Releases.between(releases, 0, installed, tests)
}

/**
 * The app's own updates: looks for a new version on GitHub, and downloads and installs it after a tap on Update. There
 * is one for the whole app, so an update goes on when the screen is rebuilt. Call it from the main thread.
 *
 * Installing ends the app. So it only happens while the update's page is on screen, which says so, and while nothing
 * downloads or converts. [Downloads.pause] keeps new downloads back in the meantime.
 */
internal class Updates private constructor(private val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** Kept in a backup, like every other setting. */
    private val settings = app.getSharedPreferences(DownloadViewModel.PREFS, Context.MODE_PRIVATE)
    /** What belongs to this installation. A restored backup must not make a new phone look updated. */
    private val own = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val files = UpdateFiles(app)
    private val saved = SavedReleases(app)
    private val installer = app.packageManager.packageInstaller
    private val installedApp = UpdatePackage.installed(app)

    private val _state = MutableStateFlow(UpdateState(
        installed = Releases.installedMinute(installedApp.versionCode),
        canUpdate = UpdatePackage.isRelease(installedApp),
        daily = settings.getBoolean(DAILY, true),
        tests = settings.getBoolean(TESTS, false),
        skipped = own.getString(SKIPPED, null),
        previous = own.getInt(PREVIOUS, Releases.installedMinute(installedApp.versionCode)),
    ))
    val state = _state.asStateFlow()

    /** Completes once the saved notes are in [state] and leftovers of an earlier update are gone. */
    val loaded = CompletableDeferred<Unit>()

    private var checking: Job? = null
    private var whenFound: (() -> Unit)? = null
    private var updating: Job? = null
    /** Whether the update's page is on screen. */
    private val attended = MutableStateFlow(false)
    /** Waits for the button of the current [UpdateStep]. */
    private var tap: CompletableDeferred<Unit>? = null
    /** Waits until the user is back from Android's settings. */
    private var back: CompletableDeferred<Unit>? = null
    private var session = NO_SESSION
    private val results = Channel<Result>(Channel.UNLIMITED)

    private class Result(val session: Int, val status: Int, val message: String?, val question: Intent?)

    init {
        scope.launch {
            val allowed = allowedVersion()
            val releases = withContext(Dispatchers.IO) {
                files.clear(except = allowed)
                // Sessions of an earlier start can't report back any more.
                installer.mySessions.forEach { session ->
                    runCatching { installer.abandonSession(session.sessionId) }
                }
                saved.read()
            }
            _state.update { it.copy(releases = releases) }
            lookForNews()
            loaded.complete(Unit)
            val release = state.value.offered
            if (release != null && release.version == allowed) start(release, resumed = true)
        }
    }

    // ---- checking

    /** The app came on screen. That is the only time it looks for updates by itself, at most once a day. */
    fun opened() {
        // Android's settings can also go away without a word, for example when the user swipes them away.
        if (state.value.screen == null) back?.complete(Unit)
        scope.launch {
            loaded.await()
            if (automatic() && isDue(System.currentTimeMillis())) check(manual = false)
        }
    }

    private fun checkSoon() = own.edit().remove(CHECKED).remove(TRIED).apply()

    private fun automatic() = state.value.canUpdate && state.value.daily

    private fun isDue(now: Long) = isDue(now, own.getLong(CHECKED, 0), own.getLong(TRIED, 0))

    /** The button. Unlike the daily check, it says what came out, and calls [onFound] for a new version, also a skipped one. */
    fun checkNow(onFound: () -> Unit = {}) {
        whenFound = onFound
        check(manual = true)
    }

    private fun check(manual: Boolean) {
        if (manual) _state.update { it.copy(check = UpdateCheck(running = true)) }
        if (checking?.isActive == true) return
        checking = scope.launch {
            loaded.await()
            own.edit().putLong(TRIED, System.currentTimeMillis()).apply()
            val result = try {
                val fresh = UpdateServer.releases().let { answer -> withContext(Dispatchers.Default) { Releases.parse(answer, UpdatePackage.abi()) } }
                own.edit().putLong(CHECKED, System.currentTimeMillis()).apply()
                refresh(fresh)
                UpdateCheck()
            } catch (e: UpdateException) {
                Log.i(TAG, "Update check failed: ${e.message}")
                UpdateCheck(problem = e.problem, until = e.until)
            } catch (e: JSONException) {
                Log.w(TAG, "Update check failed", e)
                UpdateCheck(problem = UpdateProblem.SERVER)
            }
            // Called here, because the screen can miss a check that only takes a moment.
            val found = whenFound
            whenFound = null
            if (result.problem == null && state.value.offered != null) found?.invoke()
            // A tap on the button while a daily check runs waits for that one.
            _state.update { if (it.check?.running == true) it.copy(check = result) else it }
        }
    }

    private suspend fun refresh(fresh: List<Release>) {
        val releases = Releases.refreshed(state.value.releases, fresh, state.value.installed)
        withContext(Dispatchers.IO) { saved.write(releases) }
        // A version that was taken back must not be installed, unless Android has it already.
        val step = state.value.step
        val listed = step != null && releases.any { it.version == step.release.version && it.file == step.release.file }
        val stopped = updating?.isActive != true
        _state.update { it.copy(releases = releases) }
        if (step != null && (!listed || stopped && step.release.version != newest()?.version)) cancel()
        // The new version isn't on GitHub, so there is nothing to show about it.
        if (state.value.news && state.value.newsNotes.isEmpty()) newsShown()
    }

    private fun newest() = state.value.run { Releases.newest(releases, installed, tests) }

    /** The settings page was closed, so the last result is old news. */
    fun forgetCheck() = _state.update { if (it.check?.running == true) it else it.copy(check = null) }

    fun setDaily(on: Boolean) {
        settings.edit().putBoolean(DAILY, on).apply()
        _state.update { it.copy(daily = on) }
        if (on) opened()
    }

    /** The saved list has test versions too, so a change shows at once. */
    fun setTests(on: Boolean) {
        settings.edit().putBoolean(TESTS, on).apply()
        if (!on && state.value.step?.release?.test == true && state.value.step !is UpdateStep.Installing) cancel()
        _state.update { it.copy(tests = on) }
    }

    /** Hides [release] until there is a newer one. */
    fun skip(release: Release) {
        cancel()
        own.edit().putString(SKIPPED, release.version).apply()
        _state.update { it.copy(skipped = release.version) }
    }

    // ---- what the last update brought

    /** Notices at the first start of a version that it was an update, also from a version that didn't have this feature. */
    private fun lookForNews() {
        val seen = own.getInt(SEEN, -1)
        val now = state.value.installed
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        val updated = if (seen < 0) info.lastUpdateTime > info.firstInstallTime else seen < now
        if (!updated) {
            if (seen != now) own.edit().putInt(SEEN, now).apply()
            return
        }
        // Without the version before, only the installed one counts as new.
        _state.update { it.copy(news = true, previous = if (seen < 0) now - 1 else seen) }
        if (state.value.newsNotes.isNotEmpty()) return
        // Only a check can bring the notes. Without the daily one, nothing would.
        if (automatic()) checkSoon() else newsShown()
    }

    /** The user has seen what is new, or there is nothing to show. */
    fun newsShown() {
        own.edit().putInt(SEEN, state.value.installed).putInt(PREVIOUS, state.value.previous).apply()
        _state.update { it.copy(news = false) }
    }

    // ---- updating

    /** The user tapped Update, Install, or Try again for [release]. */
    fun update(release: Release) {
        val waiting = tap
        if (waiting != null && updating?.isActive == true && state.value.step?.release == release) waiting.complete(Unit)
        else if (updating?.isActive != true || state.value.step == null) start(release)
    }

    /** Stops the update and deletes its file. Nothing can be stopped any more once Android has it. */
    fun cancel() {
        if (state.value.step is UpdateStep.Installing) return
        updating?.cancel()
        own.edit().remove(ALLOWING).apply()
        _state.update { it.copy(step = null, screen = null) }
    }

    /** [resumed] is an update that Android cut off while the user allowed it to install. */
    private fun start(release: Release, resumed: Boolean = false) {
        val file = release.file ?: return
        val before = updating
        step(UpdateStep.Checking(release))
        updating = scope.launch {
            before?.join()
            own.edit().remove(ALLOWING).apply()
            var keep = false
            try {
                val apk = files.kept(release, file) ?: download(release, file)
                // The page needs a moment to come back after a restart.
                if (resumed) awaitPage()
                install(release, file, apk)
            } catch (e: UpdateException) {
                Log.w(TAG, "Update to ${release.version} stopped: ${e.problem}, ${e.message}")
                keep = e.problem in setOf(UpdateProblem.DECLINED, UpdateProblem.NO_SPACE)
                // What GitHub listed may have changed since the last check.
                if (!keep) checkSoon()
                step(if (e.problem == UpdateProblem.DECLINED) UpdateStep.Ready(release, declined = true) else UpdateStep.Failed(release, e.problem, e.detail))
            } catch (e: IOException) {
                Log.w(TAG, "Update to ${release.version} stopped", e)
                step(UpdateStep.Failed(release, if (UpdateServer.isFull(e)) UpdateProblem.NO_SPACE else UpdateProblem.ANDROID, e.message))
            } finally {
                tap = null
                back = null
                if (!keep) withContext(NonCancellable + Dispatchers.IO) { files.clear() }
            }
        }
    }

    private suspend fun download(release: Release, file: ReleaseFile): File {
        step(UpdateStep.Downloading(release, 0))
        var shown = 0L
        val job = currentCoroutineContext().job
        return files.download(release, file, onProgress = { bytes ->
            // The screen doesn't need every one of the thousands of steps.
            if (bytes - shown >= file.size / 200 || bytes == file.size) {
                shown = bytes
                scope.launch { if (job.isActive && state.value.step is UpdateStep.Downloading) step(UpdateStep.Downloading(release, bytes)) }
            }
        }, onChecking = { step(UpdateStep.Checking(release)) })
    }

    /** Waits for a good moment and hands [apk] to Android. A successful installation ends the app, so this doesn't return then. */
    private suspend fun install(release: Release, file: ReleaseFile, apk: File) {
        val downloads = Downloads.get(app)
        downloads.historyLoaded.await()
        var refused = false
        while (true) {
            if (downloads.busy) {
                step(UpdateStep.Waiting(release))
                downloads.items.first { !downloads.busy }
            }
            if (!attended.value) {
                step(UpdateStep.Ready(release))
                awaitTap()
                // The banner's button opens the page, which takes a moment.
                awaitPage()
                continue
            }
            if (!app.packageManager.canRequestPackageInstalls()) {
                step(UpdateStep.NeedsPermission(release, refused))
                awaitTap()
                // Android 11 ends the app when this permission changes, so downloads have to wait here too.
                if (!downloads.pause()) continue
                try {
                    downloads.awaitWritten()
                    own.edit().putString(ALLOWING, release.version).putLong(ALLOWING_SINCE, System.currentTimeMillis()).apply()
                    val returned = CompletableDeferred<Unit>().also { back = it }
                    step(UpdateStep.Allowing(release))
                    open(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")))
                    // Not forever, because downloads are held back until then.
                    withTimeoutOrNull(ALLOWING_LIMIT_MS) { returned.await() }
                } finally {
                    back = null
                    own.edit().remove(ALLOWING).apply()
                    downloads.resume()
                }
                refused = true
                // The page is on screen again a moment after the answer.
                awaitPage()
                continue
            }
            if (!downloads.pause()) continue
            try {
                downloads.awaitWritten()
                step(UpdateStep.Installing(release))
                handOver(file, apk)
                return
            } finally {
                downloads.resume()
            }
        }
    }

    private suspend fun awaitTap() = CompletableDeferred<Unit>().also { tap = it }.await().also { tap = null }

    private suspend fun awaitPage() = withTimeoutOrNull(PAGE_MS) { attended.first { it } }

    /** Gives [apk] to Android and waits for its answer. */
    private suspend fun handOver(file: ReleaseFile, apk: File) {
        val id = withContext(Dispatchers.IO) { write(file, apk) }
        session = id
        try {
            val answer = withTimeoutOrNull(INSTALL_LIMIT_MS) { awaitAnswer(id) }
            Log.i(TAG, "Android's answer to the update: ${answer?.status}, ${answer?.message}")
            when (answer?.status) {
                PackageInstaller.STATUS_SUCCESS -> {}
                PackageInstaller.STATUS_FAILURE_ABORTED -> throw UpdateException(UpdateProblem.DECLINED, "not confirmed")
                PackageInstaller.STATUS_FAILURE_STORAGE -> throw UpdateException(UpdateProblem.NO_SPACE, "no space to install")
                else -> throw UpdateException(UpdateProblem.ANDROID, "Android refused the update", detail = answer?.message)
            }
        } finally {
            session = NO_SESSION
            runCatching { installer.abandonSession(id) }
        }
    }

    /** Android's final answer about the installation [id]. Before that it may ask the user. */
    private suspend fun awaitAnswer(id: Int): Result {
        while (true) {
            val result = results.receive()
            if (result.session != id) continue
            if (result.status != PackageInstaller.STATUS_PENDING_USER_ACTION) return result
            result.question?.let(::open)
        }
    }

    /** Copies [apk] into an installation and checks once more that it is the file that was agreed on. */
    // Android 12 and newer don't ask again about an app that updates itself, but they may, so both ways work.
    @SuppressLint("RequestInstallPackagesPolicy")
    private fun write(file: ReleaseFile, apk: File): Int = try {
        commit(file, apk)
    } catch (e: RuntimeException) {
        // For example when the phone's owner doesn't allow installations.
        throw UpdateException(UpdateProblem.ANDROID, "Android refused the installation: $e", detail = e.message)
    }

    private fun commit(file: ReleaseFile, apk: File): Int {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(file.size)
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                val digest = MessageDigest.getInstance("SHA-256")
                session.openWrite("update.apk", 0, file.size).use { output ->
                    DigestInputStream(apk.inputStream(), digest).use { it.copyTo(output, 64 * 1024) }
                    session.fsync(output)
                }
                if (digest.digest().toHex() != file.sha256) throw UpdateException(UpdateProblem.DAMAGED, "the file changed")
                // Android adds its answer to this, so it can't be immutable. It only reaches the app's own receiver.
                val answer = PendingIntent.getBroadcast(app, id, Intent(app, UpdateResultReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                session.commit(answer.intentSender)
            }
            return id
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    fun result(intent: Intent) {
        @Suppress("DEPRECATION")
        val question = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        results.trySend(Result(intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, NO_SESSION),
            intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE),
            intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE), question))
    }

    /** The update's page came on screen or left it. */
    fun attend(on: Boolean) {
        attended.value = on
    }

    private fun open(screen: Intent) = _state.update { it.copy(screen = screen) }

    /** [UpdateState.screen] is being opened, so it must not be opened again, for example after a rotation. */
    fun screenOpened() = _state.update { it.copy(screen = null) }

    /**
     * Android's screen was closed. After the settings, [install] looks whether it may install now. After a yes to the
     * question, the app ends within moments. The question can also be closed without any answer, for example by a
     * link from another app. Nobody would hear about that, so the installation is given up, which Android ignores
     * after a yes.
     */
    fun screenClosed() {
        back?.complete(Unit)
        val id = session
        if (id != NO_SESSION) scope.launch {
            delay(QUESTION_MS)
            if (session == id) runCatching { installer.abandonSession(id) }
        }
    }

    /** The version that Android's settings were opened for just before the app ended, see [UpdateStep.Allowing]. */
    private fun allowedVersion(): String? {
        val age = System.currentTimeMillis() - own.getLong(ALLOWING_SINCE, 0)
        return own.getString(ALLOWING, null)?.takeIf { age in 0..ALLOWING_LIMIT_MS }
    }

    private fun step(step: UpdateStep) = _state.update { it.copy(step = step) }

    companion object {
        /** Not in the backup rules on purpose. */
        internal const val PREFS = "updates"
        const val DAILY = "check_for_updates"
        const val TESTS = "test_versions"
        private const val SKIPPED = "skipped"
        private const val SEEN = "seen"
        private const val PREVIOUS = "previous"
        private const val CHECKED = "checked_at"
        private const val TRIED = "tried_at"
        private const val ALLOWING = "allowing"
        private const val ALLOWING_SINCE = "allowing_since"
        private const val NO_SESSION = -1
        private const val PAGE_MS = 5_000L
        private const val QUESTION_MS = 3_000L
        private val INSTALL_LIMIT_MS = TimeUnit.MINUTES.toMillis(5)
        private val ALLOWING_LIMIT_MS = TimeUnit.MINUTES.toMillis(10)
        private val DAY_MS = TimeUnit.DAYS.toMillis(1)
        private val HOUR_MS = TimeUnit.HOURS.toMillis(1)
        private var instance: Updates? = null

        fun get(context: Context): Updates = instance ?: Updates(context.applicationContext as Application).also { instance = it }

        /** A day after the last check, but only once an hour while checks fail. A clock that was set back doesn't stop them. */
        fun isDue(now: Long, checked: Long, tried: Long) = now - checked !in 0 until DAY_MS && now - tried !in 0 until HOUR_MS

        /** For device tests: ends everything like a stop of the app would. */
        internal suspend fun forget() = withContext(Dispatchers.Main) {
            val old = instance ?: return@withContext
            instance = null
            old.scope.coroutineContext.job.cancelAndJoin()
        }
    }
}

/** Gets Android's answers about an installation. */
class UpdateResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Updates.get(context).result(intent)
}
