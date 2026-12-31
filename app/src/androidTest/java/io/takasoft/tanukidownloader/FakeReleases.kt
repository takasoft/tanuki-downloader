package io.takasoft.tanukidownloader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Made-up releases on a [FixtureServer], in the shape of GitHub's own answer. The real GitHub is never asked. [install]
 * makes the app take the server for GitHub, and updates that are signed like the installed test build for its own.
 */
class FakeReleases(private val context: Context, private val server: FixtureServer) {
    /** One release. [file] is what its APK's address really sends, and the listed size and checksum can differ from it. */
    class Entry(val version: String, val notes: String, val test: Boolean = false, val file: File? = null, val size: Long? = null, val sha256: String? = null)

    val installed = Releases.installedMinute(UpdatePackage.installed(context).versionCode)

    fun install() {
        TestHooks.updateServer = server.url("")
        TestHooks.updateSigner = UpdatePackage.installed(context).signers.single()
    }

    /** The name of the version that is [days] newer than the installed one, or older. */
    fun version(days: Int) = name(installed + days * 24 * 60)

    /** Lists [entries] and nothing else from now on. */
    fun publish(vararg entries: Entry) = server.serve(LIST, FixtureServer.Response.json(JSONArray(entries.map(::release)).toString()))

    fun path(version: String) = "/takasoft/tanuki-downloader/releases/download/v$version/${fileName(version)}"

    private fun release(entry: Entry): JSONObject {
        val bytes = entry.file ?: File(context.packageCodePath)
        entry.file?.let { server.serve(path(entry.version), FixtureServer.Response.file(it, APK)) }
        return JSONObject().put("tag_name", "v${entry.version}").put("draft", false).put("prerelease", entry.test)
            .put("body", "One sentence about it.\n\n## What's new\n\n${entry.notes}\n\n## Install\n\n1. Secret install step.\n")
            .put("assets", JSONArray(listOf(JSONObject().put("name", fileName(entry.version)).put("state", "uploaded")
                .put("size", entry.size ?: bytes.length()).put("digest", "sha256:${entry.sha256 ?: entry.file?.let(::sha256) ?: "0".repeat(64)}"))))
    }

    /** How often the app asked for the list. */
    fun checks() = server.requests().count { it.path == LIST }

    companion object {
        const val LIST = "/repos/takasoft/tanuki-downloader/releases"
        const val APK = "application/vnd.android.package-archive"

        fun name(minute: Int): String = LocalDateTime.of(2020, 1, 1, 0, 0).plusMinutes(minute.toLong()).format(DateTimeFormatter.ofPattern("uuuu.MM.dd-HHmm"))

        fun fileName(version: String) = Releases.fileNames(version, UpdatePackage.abi()).first()

        /**
         * An APK that the release gate made from this very build and put on the device: `newer.apk` with a higher
         * version code, and `other-signer.apk`, the same with another key.
         */
        fun prepared(name: String) = File("/data/local/tmp/tanuki-update-test", name).also {
            check(it.isFile) { "$name is missing. scripts/release_gate.py puts it on the device." }
        }

        fun versionOf(context: Context, apk: File) = name(Releases.installedMinute(checkNotNull(UpdatePackage.read(context, apk)).versionCode))

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) digest.update(buffer, 0, input.read(buffer).also { if (it < 0) return@use })
            }
            return digest.digest().toHex()
        }

        /** What is in the folder for downloaded updates. */
        fun leftovers(context: Context) = File(context.cacheDir, "update").listFiles().orEmpty().map { it.name }
    }
}
