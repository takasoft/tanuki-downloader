package io.takasoft.tanukidownloader

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

private const val TAG = "TanukiDownloader"

/** Why a check or an update stopped. The texts for them are in `UpdatePage.kt`. */
internal enum class UpdateProblem {
    /** No answer from GitHub, or the connection broke. */
    OFFLINE,
    /** GitHub's hourly limit for requests without a login, which counts for everyone behind the same IP address. */
    LIMIT,
    /** GitHub answered with an error, or with something that isn't a list of releases. */
    SERVER,
    /** The version or its file is not on GitHub any more. */
    WITHDRAWN,
    /** GitHub sent the app to an address that isn't GitHub's. */
    WRONG_HOST,
    /** The file is not the one GitHub listed. */
    DAMAGED,
    /** The file is another app, another version, or signed by someone else. */
    NOT_THIS_APP,
    NO_SPACE,
    /** The user said no in Android's own question, or it was closed. The checked file is kept. */
    DECLINED,
    /** Android refused it for a reason of its own. */
    ANDROID,
}

/** [until] is when GitHub's limit ends, in epoch milliseconds. [detail] is Android's own message. */
internal class UpdateException(val problem: UpdateProblem, message: String, val until: Long? = null, val detail: String? = null) :
    IOException(message)

/**
 * Everything the updater asks GitHub. The addresses are fixed to this repository and never come from an answer.
 * Redirects are followed by hand, because GitHub keeps release files on another host.
 */
internal object UpdateServer {
    private const val REPOSITORY = "takasoft/tanuki-downloader"
    private const val MAX_LIST_BYTES = 2 * 1024 * 1024
    private const val MAX_REDIRECTS = 5

    /** The newest 30 releases. No API version is asked for, so the app goes on working when GitHub drops an old one. */
    suspend fun releases(): String = answering {
        val base = TestHooks.updateServer ?: "https://api.github.com"
        val connection = connect(URL("$base/repos/$REPOSITORY/releases?per_page=30"))
        try {
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            when (val status = connection.responseCode) {
                200 -> {}
                403, 429 -> throw UpdateException(UpdateProblem.LIMIT, "GitHub's limit", until = limitEnd(connection))
                else -> throw UpdateException(UpdateProblem.SERVER, "GitHub answered $status")
            }
            val body = connection.inputStream.use { it.readUpTo(MAX_LIST_BYTES + 1) }
            if (body.size > MAX_LIST_BYTES) throw UpdateException(UpdateProblem.SERVER, "GitHub's answer is too long")
            body.decodeToString()
        } finally {
            connection.disconnect()
        }
    }

    private fun limitEnd(connection: HttpURLConnection): Long? {
        val pause = connection.getHeaderField("retry-after")?.toLongOrNull()
        if (pause != null) return System.currentTimeMillis() + pause * 1000
        return connection.getHeaderField("x-ratelimit-reset")?.toLongOrNull()?.times(1000)
    }

    /** Downloads the APK of [release] to [target] and checks its size and checksum on the way. */
    suspend fun download(release: Release, file: ReleaseFile, target: File, onProgress: (Long) -> Unit) = answering {
        val base = TestHooks.updateServer ?: "https://github.com"
        val connection = follow(URL("$base/$REPOSITORY/releases/download/v${release.version}/${file.name}"))
        try {
            when (val status = connection.responseCode) {
                200 -> {}
                404, 410 -> throw UpdateException(UpdateProblem.WITHDRAWN, "GitHub answered $status")
                else -> throw UpdateException(UpdateProblem.SERVER, "GitHub answered $status")
            }
            if (connection.contentLengthLong > file.size) throw UpdateException(UpdateProblem.DAMAGED, "the file is too large")
            val digest = MessageDigest.getInstance("SHA-256")
            var done = 0L
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (Thread.interrupted()) throw InterruptedException()
                        done += read
                        if (done > file.size) throw UpdateException(UpdateProblem.DAMAGED, "the file is too large")
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        onProgress(done)
                    }
                    output.fd.sync()
                }
            }
            if (done < file.size) throw IOException("the connection ended after $done of ${file.size} bytes")
            if (digest.digest().toHex() != file.sha256) throw UpdateException(UpdateProblem.DAMAGED, "the checksum is wrong")
        } finally {
            connection.disconnect()
        }
    }

    private fun follow(start: URL): HttpURLConnection {
        var address = start
        repeat(MAX_REDIRECTS + 1) {
            if (!isGitHub(address, TestHooks.updateServer)) throw UpdateException(UpdateProblem.WRONG_HOST, "redirected to ${address.host}")
            val connection = connect(address)
            var keep = false
            try {
                if (connection.responseCode !in setOf(301, 302, 303, 307, 308)) {
                    keep = true
                    return connection
                }
                address = URL(address, connection.getHeaderField("Location") ?: throw UpdateException(UpdateProblem.SERVER, "empty redirect"))
            } finally {
                if (!keep) connection.disconnect()
            }
        }
        throw UpdateException(UpdateProblem.SERVER, "too many redirects")
    }

    /**
     * Whether release files may come from [address]: github.com, or the hosts GitHub keeps files on, which have
     * changed before. Device tests use their own server, [testServer], instead.
     */
    fun isGitHub(address: URL, testServer: String? = null): Boolean {
        if (testServer != null) return "${address.protocol}://${address.authority}" == testServer
        return address.protocol == "https" && address.userInfo == null && address.port in setOf(-1, 443) &&
            (address.host.equals("github.com", ignoreCase = true) || address.host.endsWith(".githubusercontent.com", ignoreCase = true))
    }

    private fun connect(address: URL): HttpURLConnection = (address.openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 10_000
        readTimeout = 30_000
        useCaches = false
        setRequestProperty("User-Agent", Http.USER_AGENT)
    }

    /** Runs [request] in the background. Cancelling interrupts it, and a broken connection becomes [UpdateProblem.OFFLINE]. */
    private suspend fun <T> answering(request: () -> T): T = try {
        runInterruptible(Dispatchers.IO, request)
    } catch (e: UpdateException) {
        throw e
    } catch (e: IOException) {
        // An interrupted connection also ends with one of these.
        coroutineContext.ensureActive()
        throw if (isFull(e)) UpdateException(UpdateProblem.NO_SPACE, e.toString()) else UpdateException(UpdateProblem.OFFLINE, e.toString())
    }

    fun isFull(e: IOException) = "ENOSPC" in e.toString() || "ENOSPC" in e.cause?.toString().orEmpty()
}

internal fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

/** What an APK or an installed app says about itself. [signers] are the SHA-256 fingerprints of its signing certificates. */
internal data class PackageFacts(val name: String, val versionCode: Long, val signers: Set<String>)

/** Checks who made this app and a downloaded APK. */
internal object UpdatePackage {
    /**
     * The certificate that every release on GitHub is signed with. It is public, and `apksigner verify --print-certs`
     * shows it for any release. Builds that people make themselves have another one, so Android would refuse our files.
     */
    const val RELEASE_SIGNER = "f0a38de508cfc554870adebb3cbb4372ca75bc7c0b1a0744802ce71bedce6cd1"

    // Android 10 leaves the newer list empty for a file unless the older one is asked for too.
    @Suppress("DEPRECATION")
    private const val SIGNERS = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES

    fun installed(context: Context): PackageFacts = checkNotNull(facts(context.packageManager.getPackageInfo(context.packageName, SIGNERS)))

    /** Null for a file that Android can't read as an app. */
    fun read(context: Context, apk: File): PackageFacts? = facts(context.packageManager.getPackageArchiveInfo(apk.path, SIGNERS))

    private fun facts(info: PackageInfo?): PackageFacts? {
        if (info == null) return null
        @Suppress("DEPRECATION")
        val certificates = info.signingInfo?.apkContentsSigners ?: info.signatures ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
        return PackageFacts(info.packageName, info.longVersionCode, certificates.map { digest.digest(it.toByteArray()).toHex() }.toSet())
    }

    /** Whether this copy of the app came from the project's releases, so that they can update it. */
    fun isRelease(installed: PackageFacts) = installed.signers == setOf(TestHooks.updateSigner ?: RELEASE_SIGNER)

    /** Whether [file] is [release] of the [installed] app, made by the same people, and newer. */
    fun fits(file: PackageFacts?, installed: PackageFacts, release: Release): Boolean =
        file != null && file.name == installed.name && file.signers.isNotEmpty() && file.signers == installed.signers &&
            file.versionCode > installed.versionCode && Releases.installedMinute(file.versionCode) == release.minute

    /** Which of the two APKs this phone runs. */
    fun abi(): String = Build.SUPPORTED_ABIS.firstOrNull { Releases.fileNames("", it).isNotEmpty() }.orEmpty()
}

/**
 * The downloaded update, in a folder of its own that Android may clear. A file only gets its final name after every
 * check, so a half download is never taken for a finished one.
 */
internal class UpdateFiles(private val context: Context) {
    private val folder = File(context.cacheDir, "update")

    /** Deletes everything but the file of [version]. */
    fun clear(except: String? = null) {
        folder.listFiles().orEmpty().filter { it.name != "$except.apk" }.forEach { it.delete() }
    }

    /** The file of [release] if it was downloaded before and still passes every check. */
    suspend fun kept(release: Release, file: ReleaseFile): File? = withContext(Dispatchers.IO) {
        val apk = File(folder, "${release.version}.apk")
        try {
            apk.takeIf { it.length() == file.size && sha256(it) == file.sha256 && fits(it, release) }
        } catch (e: IOException) {
            Log.w(TAG, "could not read the downloaded update", e)
            null
        }
    }

    suspend fun download(release: Release, file: ReleaseFile, onProgress: (Long) -> Unit, onChecking: () -> Unit): File {
        val part = File(folder, "${release.version}.part")
        try {
            withContext(Dispatchers.IO) {
                clear()
                folder.mkdirs()
                if (folder.usableSpace < file.size) throw UpdateException(UpdateProblem.NO_SPACE, "${folder.usableSpace} bytes free")
            }
            UpdateServer.download(release, file, part, onProgress)
            onChecking()
            return withContext(Dispatchers.IO) {
                if (!fits(part, release)) throw UpdateException(UpdateProblem.NOT_THIS_APP, "the file is ${UpdatePackage.read(context, part)}")
                File(folder, "${release.version}.apk").also { if (!part.renameTo(it)) throw IOException("could not rename the update") }
            }
        } finally {
            part.delete()
        }
    }

    private fun fits(apk: File, release: Release) = UpdatePackage.fits(UpdatePackage.read(context, apk), UpdatePackage.installed(context), release)

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }
}

/** The release notes on the phone, so they can be read without a connection. */
internal class SavedReleases(context: Context) {
    private val file = File(context.filesDir, FILE_NAME)

    fun read(): List<Release> = try {
        if (file.isFile) Releases.decode(file.readText()) else emptyList()
    } catch (e: IOException) {
        Log.w(TAG, "could not read the saved release notes", e)
        emptyList()
    } catch (e: JSONException) {
        Log.w(TAG, "could not read the saved release notes", e)
        emptyList()
    }

    fun write(releases: List<Release>) {
        val next = File(file.path + ".new")
        try {
            next.writeText(Releases.encode(releases))
            if (!next.renameTo(file)) Log.w(TAG, "could not replace the saved release notes")
        } catch (e: IOException) {
            Log.w(TAG, "could not save the release notes", e)
            next.delete()
        }
    }

    companion object {
        const val FILE_NAME = "release-notes.json"
    }
}
