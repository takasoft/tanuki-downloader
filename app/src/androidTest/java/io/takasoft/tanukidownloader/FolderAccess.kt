package io.takasoft.tanukidownloader

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue

/** Folders outside the app for device tests, opened with Android's real folder picker like a user would. */
internal class FolderAccess(private val instrumentation: Instrumentation, private val ui: UiDriver) {
    private val context = instrumentation.targetContext

    /** An SD card that is in the device: what Android calls its volume, and its ID. */
    data class Card(val volume: String, val id: String) {
        val path get() = "/storage/$id"
    }

    val hasPicker get() = "No activity found" !in ui.shell("cmd package resolve-activity --brief -a android.intent.action.OPEN_DOCUMENT_TREE")

    fun assumePicker() = assumeTrue("The device has no folder picker, see CONTRIBUTING.md", hasPicker)

    fun tree(id: String): Uri = DocumentsContract.buildTreeDocumentUri(STORAGE, id)

    /** Opens the picker in the folder with this [id], on top of the app's screen, and allows access to it. */
    fun pick(id: String, onPicked: (ComponentActivity, Uri) -> Unit) {
        instrumentation.runOnMainSync {
            val screen = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single() as ComponentActivity
            screen.activityResultRegistry.register("folder-test", ActivityResultContracts.OpenDocumentTree()) { it?.let { tree -> onPicked(screen, tree) } }
                .launch(DocumentsContract.buildDocumentUri(STORAGE, id))
        }
        allow(id.substringAfterLast('/').substringAfterLast(':'))
    }

    /** Goes to the folder [name] through "Downloads" in the open picker's menu, and allows access to it. */
    fun allowFromDownloadsMenu(name: String) {
        press(Regex("(?i)^(show roots|show side menu)$"))
        // The phone's own storage is always in the menu, so it is complete once that is there.
        ui.waitFor("the picker's menu") { Unit.takeIf { ui.exists("Open from") } }
        SystemClock.sleep(2_000)
        assumeTrue("This version's picker has no Downloads in its menu", ui.exists("Downloads"))
        press(Regex("^Downloads$"))
        open(name)
        allow(name)
    }

    /** Opens the folder [name] in the picker's list. Older pickers only react to a real touch there. */
    fun open(name: String) {
        // The picker slides in, and a tap during that is lost.
        var last: Rect? = null
        var since = 0L
        val bounds = ui.waitFor("the folder $name to stand still in the picker", timeoutMs = 30_000) {
            val now = Rect().also { ui.nodes().firstOrNull { node -> node.isVisibleToUser && node.text?.toString() == name }?.getBoundsInScreen(it) }
            if (now != last) {
                last = now
                since = SystemClock.elapsedRealtime()
            }
            now.takeIf { !it.isEmpty && SystemClock.elapsedRealtime() - since >= 1_000 }
        }
        // The heading of the list, or Android 10's button, names the folder that is open.
        fun opened() = ui.screenText().filter { Regex("(?i)^(files in|allow access to) .*").matches(it) }
        val before = opened()
        ui.shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
        ui.waitFor("the picker to open $name") { Unit.takeIf { opened() != before } }
    }

    /** Takes the folder that the picker shows. Android 10 names it on its button. */
    fun allow(name: String) {
        ui.waitFor("the picker in $name", timeoutMs = 60_000) {
            Unit.takeIf { ui.root()?.packageName?.contains("documentsui") == true && ui.screenText().any { name in it } }
        }
        press(Regex("(?i)^(use this folder|allow access to .*)$"))
        press(Regex("(?i)^allow$"))
    }

    private fun press(label: Regex) {
        val button = ui.waitFor("the button $label", timeoutMs = 30_000) {
            ui.nodes().filter { node -> listOfNotNull(node.text, node.contentDescription).any { label.matches(it) } }
                .firstNotNullOfOrNull { node -> generateSequence(node) { it.parent }.firstOrNull { it.isClickable && it.isEnabled } }
        }
        assertTrue("Could not press $label", button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    /**
     * Takes the lasting access away, like "Clear access" in Android's settings. The screen that opened the picker can still
     * use the folder until it is closed, see [awaitNoAccess].
     */
    fun revoke(tree: Uri) {
        context.revokeUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertTrue("lasting access", context.contentResolver.persistedUriPermissions.none { it.uri == tree })
    }

    /** Waits until Android refuses everything in the folder. */
    fun awaitNoAccess(tree: Uri) {
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        ui.waitFor("Android to refuse the folder") {
            try {
                context.contentResolver.query(folder, null, null, null, null)?.close()
                null
            } catch (e: SecurityException) {
                Unit
            }
        }
    }

    fun make(path: String) {
        ui.shell("mkdir -p $path")
        assertEquals("$path should be there", "", ui.shell("ls -d $path").trim().removePrefix(path))
    }

    fun delete(path: String) {
        ui.shell("rm -rf $path")
    }

    /** Every file in the folder, also the hidden ones. */
    fun names(path: String): List<String> = ui.shell("ls -A $path").lines().filter { it.isNotBlank() }

    fun card(): Card? = ui.shell("sm list-volumes public").lines().map { it.trim().split(' ') }
        .firstOrNull { it.size >= 3 && it[1] == "mounted" }?.let { Card(it[0], it[2]) }

    private companion object {
        const val STORAGE = "com.android.externalstorage.documents"
    }
}
