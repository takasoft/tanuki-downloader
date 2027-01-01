package io.takasoft.tanukidownloader

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.rules.ExternalResource
import java.io.File
import java.security.MessageDigest

/**
 * What every user journey shares: a [FixtureServer] in place of YouTube, a start without remembered
 * settings or history, and a cleanup that puts the device's own back and deletes the saved files.
 * Add every video ID a journey may save to [created].
 */
abstract class Journey {
    protected val instrumentation = InstrumentationRegistry.getInstrumentation()
    protected val context = instrumentation.targetContext
    protected val ui = UiDriver(instrumentation)
    protected val store = MediaStoreSaver(context)
    protected val work = File(context.cacheDir, "journey-test")
    protected val server = FixtureServer()
    protected val created = mutableListOf<Pair<MediaKind, String>>()
    private val remembered = RememberedState(context)

    // Cleanup is an outer rule, so a failed test's screenshot is taken before the screen is closed.
    @get:Rule(order = 0) val cleanup = object : ExternalResource() {
        override fun after() = tearDown()
    }

    @get:Rule(order = 1) val artifacts = FailureArtifacts(instrumentation)

    @Before
    fun setUp() {
        work.mkdirs()
        // The question would cover the app the first time a download waits. One test refuses it on purpose.
        grantNotifications()
        // Each journey starts like a fresh install: no remembered choices or history.
        finishActivities()
        remembered.clear()
        Fixtures.initFfmpeg(context)
        server.redirectVideos()
        // Pictures come from the server too, or not at all. Nothing may ask the internet.
        TestHooks.previewBase = server.url("")
        TestHooks.updateServer = server.url("")
    }

    private fun tearDown() {
        finishActivities()
        TestHooks.videoSource = null
        TestHooks.previewBase = null
        TestHooks.playlistJson = null
        TestHooks.updateServer = null
        TestHooks.updateSigner = null
        server.close()
        remembered.restore()
        for ((kind, id) in created) {
            for (file in store.findSaved(kind, id)) context.contentResolver.delete(file.uri, null, null)
        }
        work.deleteRecursively()
    }

    /** Waits for visible text matching [pattern], scrolling down while it isn't on screen yet. */
    protected fun scrollToText(pattern: Regex, timeoutMs: Long = 15_000) =
        ui.waitFor("visible text matching $pattern", timeoutMs) {
            val all = ui.nodes()
            all.firstOrNull { node -> node.isVisibleToUser && node.text?.toString()?.let(pattern::containsMatchIn) == true }
                ?: run {
                    all.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    null
                }
        }

    /**
     * Waits for a download to reach MediaStore. The queue row is not used, because it can scroll out of
     * view while new rows are added.
     */
    protected fun awaitSaved(kind: MediaKind, id: String): MediaStoreSaver.Saved =
        ui.waitFor("the download of $id to be saved", timeoutMs = 180_000) {
            // A row exists while its file is still being written. It is finished once its pending name is gone.
            store.findSaved(kind, id).singleOrNull()?.takeIf { saved ->
                listOfNotNull(saved.displayName, saved.title).none { it.startsWith(".pending") }
            }
        }

    /** The grouping tag of a saved file, read with the bundled FFmpeg. */
    protected fun groupingOf(saved: MediaStoreSaver.Saved): String? =
        TagWriter(context).savedGrouping(saved.uri, saved.displayName.substringAfterLast('.'), work)

    protected fun coverOf(uri: Uri): ByteArray? = MediaMetadataRetriever().run {
        try {
            setDataSource(context, uri)
            embeddedPicture
        } finally {
            release()
        }
    }

    protected fun albumTagOf(uri: Uri): String? = MediaMetadataRetriever().run {
        try {
            setDataSource(context, uri)
            extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
        } finally {
            release()
        }
    }

    protected fun launch() {
        instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        ui.findLabel("Paste a link or type words to search")
    }

    protected fun openSettings() {
        ui.click(context.getString(R.string.settings))
        ui.findLabel("Show a preview first")
    }

    protected fun closeSettings() {
        ui.click("Back")
        ui.findLabel("Paste a link or type words to search")
    }

    /** Closes the app like a stop by Android would, so the next [launch] reads the saved queue again. */
    protected fun finishActivities() {
        closeScreens()
        runBlocking { forgetApp() }
    }

    /** Closes every app screen and waits until they are destroyed. The app itself stays, with its downloads. */
    protected fun closeScreens() {
        val monitor = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
        val open = androidx.test.runner.lifecycle.Stage.entries.filter { it != androidx.test.runner.lifecycle.Stage.DESTROYED }
        fun alive(): List<android.app.Activity> {
            var activities = emptyList<android.app.Activity>()
            instrumentation.runOnMainSync { activities = open.flatMap { monitor.getActivitiesInStage(it) } }
            return activities
        }
        instrumentation.runOnMainSync { open.flatMap { monitor.getActivitiesInStage(it) }.forEach { it.finish() } }
        ui.waitFor("the app's screens to close") { if (alive().isEmpty()) Unit else null }
    }

    protected fun shell(command: String): String = ui.shell(command)

    /** Waits for one of the app's short messages. Android draws them outside the app, and test images not at all. */
    protected fun awaitToast(text: String) {
        ui.waitFor("the message \"$text\"") {
            val shown = shell("dumpsys notification")
            // Android 10 lists only which app shows a message, not its text.
            Unit.takeIf { if (Build.VERSION.SDK_INT >= 30) text in shown
                else shown.lines().any { "ToastRecord" in it && context.packageName in it } }
        }
    }

    protected fun share(text: String) {
        context.startActivity(Intent(Intent.ACTION_SEND).setClass(context, MainActivity::class.java).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ---- players

    /**
     * Answers Android's own question about which app to use. The first time it lists every player. Later
     * the one used last is already chosen in the title, and only the others are listed.
     */
    protected fun pickPlayer(label: String, button: String) {
        fun listed(name: String) = ui.nodes().firstOrNull { it.text?.toString() == name }
        // Android 10 shows these in capitals.
        fun answer(name: String) = ui.nodes().firstNotNullOfOrNull { node -> node.text?.toString()?.takeIf { it.equals(ui.systemText(name), ignoreCase = true) } }
        ui.waitFor("Android to ask which player to use") {
            Unit.takeIf { ANSWERS.values.all { answer(it) != null } && PLAYERS.any { listed(it) != null } }
        }
        listed(label)?.let { node ->
            val entry = generateSequence(node) { it.parent }.first { it.isClickable }
            assertTrue("Could not choose $label", entry.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        ui.click(checkNotNull(answer(ANSWERS.getValue(button))))
    }

    /** Checks what the stand-in player reported about [saved], then goes back to the app. */
    protected fun checkHandedOver(saved: MediaStoreSaver.Saved, action: String, player: String) {
        val text = ui.waitFor("the player's report") {
            ui.nodes().firstNotNullOfOrNull { node ->
                node.text?.toString()?.takeIf { it.startsWith("stand-in=") && it.endsWith("\nend") }
            }
        }
        val facts = text.lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        assertNull(text, facts["failed"])
        assertEquals(text, player, facts["stand-in"])
        assertNotEquals("the player must be another app", Process.myUid().toString(), facts["uid"])
        assertEquals(text, action, facts["action"])
        assertEquals(text, if (saved.kind == MediaKind.AUDIO) "audio/mp4" else "video/mp4", facts["type"])
        assertEquals(text, facts["type"], facts["resolved"])
        assertEquals(text, saved.displayName, facts["name"])
        val bytes = copyOf(saved).readBytes()
        val half = bytes.size / 2
        assertEquals(text, bytes.size.toString(), facts["size"])
        assertEquals(text, sha256(bytes.copyOfRange(half, bytes.size)), facts["second half"])
        assertEquals(text, sha256(bytes.copyOfRange(0, half)), facts["first half"])
        assertTrue(text, (facts["duration"]?.toLongOrNull() ?: 0) > 1_000)
        assertEquals(text, "no", facts["writable"])
        ui.pressBack()
        ui.findLabel(context.getString(R.string.settings))
    }

    /** Makes Android forget an "Always" answer for the stand-in players. No other app's choice is changed. */
    protected fun forgetPlayers() {
        shell("pm clear-package-preferred-activities ${instrumentation.context.packageName}")
    }

    // ---- files

    protected fun copyOf(saved: MediaStoreSaver.Saved): File =
        File(work, "copy.${saved.displayName.substringAfterLast('.')}").apply {
            context.contentResolver.openInputStream(saved.uri)!!.use { input -> outputStream().use { input.copyTo(it) } }
        }

    protected fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    protected companion object {
        /** What Android calls these two buttons in its own code. */
        val ANSWERS = mapOf("Just once" to "activity_resolver_use_once", "Always" to "activity_resolver_use_always")
        val PLAYERS = listOf("Test player A", "Test player B")
        const val FIRST_PLAYER = "io.takasoft.tanukidownloader.StandInPlayer"
        const val SECOND_PLAYER = "io.takasoft.tanukidownloader.StandInPlayer\$Second"
    }
}

/** What the queue says about [item] in the app's language. */
internal fun statusOf(item: DownloadItem) = EntryDetails.status(item, AppWords(InstrumentationRegistry.getInstrumentation().targetContext))

/** Ends what lives as long as the app, like a stop by Android would. */
internal suspend fun forgetApp() {
    Updates.forget()
    Downloads.forget()
}

/** Allows notifications, which Android only asks about since version 13. */
internal fun grantNotifications() {
    if (Build.VERSION.SDK_INT < 33) return
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, "android.permission.POST_NOTIFICATIONS")
}

/** The folders of downloads that are running, or were cut off. */
internal fun workFolders(): List<File> =
    File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "downloads").listFiles().orEmpty().toList()

/** Checks that no download left a working folder, a hidden unfinished file, or a running program behind. */
internal fun assertNothingLeftBehind() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    assertEquals("working folders", emptyList<File>(), workFolders())
    // Android 10 doesn't know the newer query argument for this and would count every file.
    @Suppress("DEPRECATION")
    val all = MediaStore.setIncludePending(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY))
    context.contentResolver.query(all, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
        "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 1",
        arrayOf(context.packageName), null)!!.use { rows ->
        assertEquals("unfinished files in shared storage", 0, rows.count)
    }
    // Android shows an app only its own processes, which include the ones it started.
    val programs = File("/proc").listFiles().orEmpty().filter { it.name.toIntOrNull() != null }.mapNotNull { process ->
        runCatching { File(process, "cmdline").readText().replace('\u0000', ' ') }.getOrNull()
            ?.takeIf { "/cache/downloads/" in it }
    }
    assertEquals("running programs", emptyList<String>(), programs)
}

/**
 * The app's download settings, download history, and what it knows about its own updates. Journeys start from neither, so a choice made
 * in one journey can't change the next, and the device's own values are put back afterwards.
 */
internal class RememberedState(private val context: Context) {
    private val names = listOf("download_settings", "updates")
    private val files = listOf(DownloadHistory.FILE_NAME, SavedReleases.FILE_NAME, OwnFiles.FILE_NAME).map { File(context.filesDir, it) }
    private val saved = names.associateWith { context.getSharedPreferences(it, Context.MODE_PRIVATE).all.toMap() }
    private val savedFiles = files.associateWith { file -> file.takeIf { it.isFile }?.readBytes() }

    fun clear() {
        runBlocking { forgetApp() }
        names.forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        files.forEach { it.delete() }
    }

    fun restore() {
        runBlocking { forgetApp() }
        for ((name, values) in saved) {
            val edit = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear()
            for ((key, value) in values) {
                @Suppress("UNCHECKED_CAST")
                when (value) {
                    is Boolean -> edit.putBoolean(key, value)
                    is Int -> edit.putInt(key, value)
                    is Long -> edit.putLong(key, value)
                    is Float -> edit.putFloat(key, value)
                    is String -> edit.putString(key, value)
                    is Set<*> -> edit.putStringSet(key, value as Set<String>)
                }
            }
            edit.commit()
        }
        for ((file, bytes) in savedFiles) if (bytes == null) file.delete() else file.writeBytes(bytes)
    }
}
