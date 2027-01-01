package io.takasoft.tanukidownloader

import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue

/** Folders outside the app for device tests, and access to them without the folder picker, see [FolderGrant]. */
internal class FolderAccess(private val ui: UiDriver, private val packageName: String, private val testPackage: String) {
    /** An SD card that is in the device: what Android calls its volume, and its ID. */
    data class Card(val volume: String, val id: String) {
        val path get() = "/storage/$id"
    }

    fun assumeRoot() = assumeTrue("It needs root, which only emulators have", ui.shell("su 0 id").startsWith("uid=0"))

    fun tree(id: String): Uri = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", id)

    fun grant(tree: Uri) = run(tree, "")

    fun revoke(tree: Uri) = run(tree, " -e revoke true")

    private fun run(tree: Uri, more: String) {
        // Android restarts the storage provider for this, and would end the app too if it was still using it.
        SystemClock.sleep(2_000)
        val answer = ui.shell("su 0 am instrument -w -e folder $tree -e to $packageName$more $testPackage/io.takasoft.tanukidownloader.FolderGrant")
        assertTrue(answer, "folder=done" in answer)
    }

    fun make(path: String) {
        ui.shell("su 0 mkdir -p $path")
    }

    fun delete(path: String) {
        ui.shell("su 0 rm -rf $path")
    }

    /** Every file in the folder, also the hidden ones. */
    fun names(path: String): List<String> = ui.shell("su 0 ls -A $path").lines().filter { it.isNotBlank() }

    fun card(): Card? = ui.shell("sm list-volumes public").lines().map { it.trim().split(' ') }
        .firstOrNull { it.size >= 3 && it[1] == "mounted" }?.let { Card(it[0], it[2]) }
}
