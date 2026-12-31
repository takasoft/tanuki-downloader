package io.takasoft.tanukidownloader

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.Instrumentation
import android.app.LocaleManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertTrue
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.io.File

/**
 * Drives the real app through the accessibility tree, like a user (or TalkBack) would, rather than
 * through Compose's test APIs, which wait for an idle UI that never comes while downloads run.
 *
 * Every lookup polls until its deadline instead of sleeping a fixed time, so a slow, shared emulator
 * only makes a run slower, not flaky. Failures list what was on screen.
 */
class UiDriver(private val instrumentation: Instrumentation) {
    companion object {
        /** Lookups poll, so a generous limit costs nothing when the app is quick and absorbs a busy host. */
        const val DEFAULT_TIMEOUT_MS = 20_000L

        /** Every wait is logged under this tag, to see where a slow test spends its time. */
        const val WAIT_TAG = "TanukiWait"

        /** How long the same window must keep the focus before a key is sent to it. */
        const val STEADY_FOCUS_MS = 500L

        /** Android lists one of these for as long as it is turning the screen. Which one depends on its version. */
        val TURNING = Regex("""^\s*(AsyncRotationController|mScreenRotationAnimation:)\s*$""", RegexOption.MULTILINE)
        val FOCUSED_WINDOW = Regex("""mCurrentFocus=Window\{([0-9a-f]+) """)
        val KEY_WINDOW = Regex("""FocusedWindows:\s+displayId=0, name='(?:Window\{)?([0-9a-f]+) """)
    }

    /**
     * The active window, read from the app itself. Android caches the tree in the test process and can
     * miss an update, so the cached text sometimes stayed at "2 of 3 done" for a minute while the
     * screen already showed "Saved 3 of 3." The cache can be cleared from Android 14 on.
     */
    fun root(): AccessibilityNodeInfo? {
        if (Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
        return instrumentation.uiAutomation.rootInActiveWindow
    }

    fun descendants(node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        yield(node)
        repeat(node.childCount) { index -> node.getChild(index)?.let { yieldAll(descendants(it)) } }
    }

    fun nodes(): List<AccessibilityNodeInfo> = root()?.let { descendants(it).toList() }.orEmpty()

    /** The visible texts and descriptions, for failure messages. */
    fun screenText(): List<String> = nodes().mapNotNull { (it.text ?: it.contentDescription)?.toString() }

    /** Polls [condition] until it returns a value or [timeoutMs] passes. */
    fun <T : Any> waitFor(description: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS, condition: () -> T?): T {
        val started = SystemClock.elapsedRealtime()
        val deadline = started + timeoutMs
        var looks = 0
        do {
            looks++
            try {
                dismissSystemNotResponding()
                condition()?.let {
                    Log.d(WAIT_TAG, "${SystemClock.elapsedRealtime() - started} ms, $looks looks: $description")
                    return it
                }
            } catch (_: IllegalStateException) {
                // The window can change while its tree is read. Read it again.
            }
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Timed out after ${timeoutMs / 1000} s waiting for $description. On screen: ${screenText()}")
    }

    /** Android's own dialogs are in the device's language, which the app doesn't have to share. */
    private val system by lazy {
        val app = instrumentation.targetContext
        if (Build.VERSION.SDK_INT < 33) app else app.createConfigurationContext(Configuration(app.resources.configuration).apply {
            setLocales(app.getSystemService(LocaleManager::class.java).systemLocales)
        })
    }

    /** A text of Android itself, by its name in Android's code. */
    @SuppressLint("DiscouragedApi")
    fun systemText(name: String): String = system.getString(Resources.getSystem().getIdentifier(name, "string", "android").also {
        check(it != 0) { "This version of Android has no text $name" }
    })

    /** One of Android's texts with any names in it. */
    private fun systemPattern(name: String) =
        Regex(systemText(name).split(Regex("""%\d+[$]s""")).joinToString(".*") { Regex.escape(it) }, RegexOption.DOT_MATCHES_ALL)

    private val notResponding by lazy { listOf("anr_activity_application", "anr_activity_process", "anr_application_process", "anr_process").map(::systemPattern) }
    private val stopped by lazy { listOf("aerr_application", "aerr_process", "aerr_application_repeated", "aerr_process_repeated").map(::systemPattern) }
    private val appNames by lazy { listOf(instrumentation.targetContext, system).map { it.getString(R.string.app_name) } }

    /**
     * A busy emulator can show Android's "<app> isn't responding" or "<app> keeps stopping" dialog for
     * the launcher, Bluetooth, or another system app, which covers the app under test. Tapping Wait or
     * Close app is what a user would do, and it changes nothing in the app under test. Dialogs about
     * Tanuki Downloader itself are left on screen, so a real crash or hang still fails the test.
     */
    private fun dismissSystemNotResponding() {
        val root = root() ?: return
        if (root.packageName?.toString() != "android") return
        val all = descendants(root).toList()
        val texts = all.mapNotNull { it.text?.toString() }
        val hangs = texts.firstOrNull { text -> notResponding.any { it.matches(text) } }
        val message = hangs ?: texts.firstOrNull { text -> stopped.any { it.matches(text) } } ?: return
        if (appNames.any { it in message }) return
        val answer = systemText(if (hangs != null) "wait" else "aerr_close_app")
        all.firstOrNull { it.text?.toString() == answer }?.let { button ->
            Log.w("TanukiDownloader", "answering a system dialog: $message")
            generateSequence(button) { it.parent }.firstOrNull { it.isClickable }?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes().decodeToString() }

    /**
     * Presses Back once, as soon as Android would hand it to the window on screen.
     *
     * While the screen turns, or a window opens or closes, the old window can still report the focus. Then
     * for a moment no window has it, and Android drops a key pressed in that gap.
     */
    fun pressBack() {
        var window: String? = null
        var since = 0L
        waitFor("a window ready for keys") {
            val now = SystemClock.elapsedRealtime()
            val current = keyWindow()
            if (current != window) {
                window = current
                since = now
            }
            Unit.takeIf { current != null && now - since >= STEADY_FOCUS_MS }
        }
        assertTrue("Could not press Back", instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
    }

    /** The window that gets the next key, or null while the screen turns or the focus is moving to another window. */
    private fun keyWindow(): String? {
        val windows = shell("dumpsys window displays")
        if (TURNING.containsMatchIn(windows)) return null
        // The input system hears about a new focus later than the window manager and is what sends the keys.
        val receiver = KEY_WINDOW.find(shell("dumpsys input"))?.groupValues?.get(1)
        return receiver?.takeIf { it == FOCUSED_WINDOW.find(windows)?.groupValues?.get(1) }
    }

    fun findLabel(label: String, clickable: Boolean = false, editable: Boolean = false, timeoutMs: Long = DEFAULT_TIMEOUT_MS) =
        waitFor("\"$label\"", timeoutMs) {
            // Compose exposes virtual nodes that need to be traversed to read their labels.
            nodes().filter { it.text?.toString() == label || it.contentDescription?.toString() == label }
                .mapNotNull { node ->
                    when {
                        editable -> generateSequence(node) { it.parent }.firstOrNull { it.isEditable && it.isEnabled }
                        clickable -> generateSequence(node) { it.parent }
                            .takeWhile { !it.isEditable }.firstOrNull { it.isClickable && it.isEnabled }
                        else -> node
                    }
                }.firstOrNull()
        }

    /** The first node whose text matches [pattern]. */
    fun findText(pattern: Regex, timeoutMs: Long = DEFAULT_TIMEOUT_MS): AccessibilityNodeInfo =
        waitFor("text matching $pattern", timeoutMs) {
            nodes().firstOrNull { node -> node.text?.toString()?.let(pattern::containsMatchIn) == true }
        }

    fun exists(label: String) = nodes().any { it.text?.toString() == label || it.contentDescription?.toString() == label }

    fun waitUntilGone(label: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS) =
        waitFor("\"$label\" to disappear", timeoutMs) { if (exists(label)) null else Unit }

    fun click(label: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS) {
        val button = findLabel(label, clickable = true, timeoutMs = timeoutMs)
        assertTrue("Could not click $label", button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    /**
     * Selects a radio button or chip. A selected one has no click action, so it is left as it is.
     */
    fun select(label: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS) {
        val target = waitFor("\"$label\" to select", timeoutMs) {
            nodes().filter { it.text?.toString() == label || it.contentDescription?.toString() == label }
                .firstNotNullOfOrNull { node ->
                    generateSequence(node) { it.parent }.firstOrNull { it.isSelected || it.isChecked || (it.isClickable && it.isEnabled) }
                }
        }
        if (!target.isSelected && !target.isChecked) assertTrue("Could not select $label", target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("\"$label\" to be selected", timeoutMs) {
            nodes().filter { it.text?.toString() == label || it.contentDescription?.toString() == label }
                .firstOrNull { node -> generateSequence(node) { it.parent }.any { it.isSelected || it.isChecked } }
        }
    }

    /**
     * Puts [text] into the link box, the screen's first text field, in one edit. The app sees the same
     * single edit from the box's Paste action. The clipboard isn't used, because emulators on one
     * computer share it and another one could replace the text in between.
     */
    fun pasteLink(text: String) {
        val box = waitFor("the link box") { nodes().firstOrNull { it.isEditable && it.isVisibleToUser } }
        assertTrue("Could not paste into the link box", box.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }))
    }

    /**
     * Sets [value] on the field labelled [label] and waits until an editable field actually shows it.
     * A freshly opened editor can recompose its state right after the first set, dropping the text,
     * so the set is retried until the value sticks instead of assuming one action is enough.
     */
    fun enterText(label: String, value: String) {
        val deadline = SystemClock.elapsedRealtime() + DEFAULT_TIMEOUT_MS
        do {
            val field = findLabel(label, editable = true)
            field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            })
            val settle = SystemClock.elapsedRealtime() + 1_000
            do {
                if (nodes().any { it.isEditable && it.text?.toString() == value }) return
                SystemClock.sleep(100)
            } while (SystemClock.elapsedRealtime() < settle)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("$label never showed $value")
    }

    /** Scrolls the first scrollable container until a node labelled [label] is on screen. */
    fun scrollTo(label: String, timeoutMs: Long = 15_000): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            val all = nodes()
            all.firstOrNull { (it.text?.toString() == label || it.contentDescription?.toString() == label) && it.isVisibleToUser }
                ?.let { return it }
            all.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            SystemClock.sleep(350)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Could not scroll to $label. On screen: ${screenText()}")
    }

    fun clickAfterScrolling(label: String, timeoutMs: Long = 15_000) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            val all = nodes()
            val button = all.filter { (it.text?.toString() == label || it.contentDescription?.toString() == label) && it.isVisibleToUser }
                .firstNotNullOfOrNull { node -> generateSequence(node) { it.parent }.firstOrNull { it.isClickable } }
            if (button != null && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            all.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            SystemClock.sleep(350)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Could not scroll to and click $label. On screen: ${screenText()}")
    }

    /** A PNG of the screen and a text outline of the window, for a failed test. */
    fun saveArtifacts(directory: File, name: String) {
        directory.mkdirs()
        try {
            instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        } catch (e: RuntimeException) {
            Log.w("TanukiDownloader", "could not take a screenshot", e)
        }
        val outline = buildString {
            // The small test image has an empty, black home screen, so without the app a black picture is right.
            root()?.let { append("Active window: ${it.packageName}\n"); outline(it, 0, this) } ?: append("(no active window)\n")
        }
        File(directory, "$name.txt").writeText(outline)
    }

    private fun outline(node: AccessibilityNodeInfo, depth: Int, out: StringBuilder) {
        val bounds = Rect().also(node::getBoundsInScreen)
        out.append("  ".repeat(depth)).append(node.className?.toString()?.substringAfterLast('.'))
        node.text?.let { out.append(" text=\"").append(it).append('"') }
        node.contentDescription?.let { out.append(" desc=\"").append(it).append('"') }
        if (Build.VERSION.SDK_INT >= 30) node.stateDescription?.let { out.append(" state=\"").append(it).append('"') }
        if (node.isClickable) out.append(" clickable")
        if (!node.isEnabled) out.append(" disabled")
        out.append(' ').append(bounds.toShortString()).append('\n')
        repeat(node.childCount) { index -> node.getChild(index)?.let { outline(it, depth + 1, out) } }
    }
}

/**
 * Saves a screenshot and the window outline when a test fails, to the app's external files folder
 * (`Android/data/<app>/files/test-artifacts`), where the release gate script collects them.
 */
class FailureArtifacts(private val instrumentation: Instrumentation) : TestWatcher() {
    override fun failed(e: Throwable?, description: Description) {
        val directory = File(instrumentation.targetContext.getExternalFilesDir(null), "test-artifacts")
        UiDriver(instrumentation).saveArtifacts(directory, "${description.testClass.simpleName}.${description.methodName}")
    }
}
