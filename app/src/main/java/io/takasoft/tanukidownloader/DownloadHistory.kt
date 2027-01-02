package io.takasoft.tanukidownloader

import android.net.Uri
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * One download queue entry as saved in `files/download-history.json`. It mirrors [DownloadItem]
 * without live progress, and keeps the saved file as plain strings, so JVM tests can use it.
 */
internal data class DownloadRecord(
    val id: String,
    val url: String,
    val kind: MediaKind,
    val videoQuality: VideoQuality,
    val itemCount: Int,
    val title: String?,
    val request: DownloadRequest?,
    val phase: Phase,
    val note: Note?,
    val problem: Problem?,
    val errorDetail: String?,
    val file: SavedFileRecord?,
    val fileMissing: Boolean,
    val savedCount: Int,
    val skippedCount: Int,
    val failedCount: Int,
    /** Epoch milliseconds when the item was queued, and when it finished, failed, or stopped. */
    val createdAt: Long,
    val finishedAt: Long?,
    val errorStep: FailedStep? = null,
    // Added after the first release. Entries saved before that don't have them.
    val source: LinkSource? = null,
    val pageTitle: String? = null,
    val channel: String? = null,
    val durationMs: Long? = null,
    val sizeBytes: Long? = null,
    val onWifi: Boolean = false,
    val doneSources: Set<Int> = emptySet(),
    val namedCount: Int = 0,
    val unnamedCount: Int = 0,
    val folderProblem: FolderProblem? = null,
)

/** The fields of [MediaStoreSaver.Saved], with the content URI as a string. */
internal data class SavedFileRecord(
    val uri: String,
    val displayName: String,
    val mimeType: String,
    val location: String,
    val kind: MediaKind,
    val title: String?,
    val artist: String?,
    val album: String?,
    val resolution: String?,
    val durationMs: Long? = null,
    val sizeBytes: Long? = null,
    val own: Boolean = true,
)

/**
 * The download history format and the rules for bringing it back after the app restarts.
 *
 * The file is one JSON object, `{"version": 1, "items": [...]}`, oldest item first. Newer app
 * versions may add fields, which older versions ignore. A change that older versions can't read
 * safely must raise [VERSION].
 *
 * It holds no sentences, so an entry follows the app's language. [OldHistory] reads the ones from older versions.
 */
internal object DownloadHistory {
    const val VERSION = 1
    const val FILE_NAME = "download-history.json"

    /** Phases of work that only exists while the app runs. They are never restored as running. */
    private val ACTIVE = setOf(Phase.Queued, Phase.Preparing, Phase.Downloading, Phase.Processing, Phase.Saving,
        Phase.Cancelling)

    fun encode(records: List<DownloadRecord>): String = JSONObject()
        .put("version", VERSION)
        .put("items", JSONArray().apply { records.forEach { put(it.toJson()) } })
        .toString()

    /** Reads a history file. Throws [JSONException] when the text is not a history this app understands. */
    fun decode(text: String): List<DownloadRecord> {
        val json = JSONObject(text)
        val version = json.optInt("version", 0)
        // Later formats only add fields, so they are read as far as this version understands them.
        if (version < 1) throw JSONException("Unsupported download history version $version")
        val items = json.optJSONArray("items") ?: return emptyList()
        // A single bad entry is dropped rather than losing the whole history.
        return (0 until items.length()).mapNotNull { index ->
            items.optJSONObject(index)?.let { item -> runCatching { item.toRecord() }.getOrNull() }
        }
    }

    /**
     * What an item looks like when the app starts again. Queued or running work stopped with the app, so it
     * comes back as interrupted, ready to retry, and never restarts by itself. The exception is work that Wi-Fi
     * had started, which goes back to waiting for Wi-Fi. Waiting items stay as they were.
     */
    fun restored(record: DownloadRecord): DownloadRecord = when {
        record.phase == Phase.Waiting && record.request == null -> record.copy(phase = Phase.Interrupted)
        record.phase in ACTIVE && record.phase != Phase.Cancelling && record.onWifi && record.request != null ->
            record.copy(phase = Phase.Waiting, onWifi = false, failedCount = 0)
        record.phase == Phase.Cancelling -> record.copy(phase = Phase.Cancelled, finishedAt = record.finishedAt ?: record.createdAt)
        record.phase in ACTIVE -> record.copy(phase = Phase.Interrupted)
        else -> record
    }

    /** Keeps work that is still waiting or running. Everything else, including interrupted items, is history. */
    fun clearFinished(items: List<DownloadItem>): List<DownloadItem> = items.filterNot { it.finished }

    /**
     * True when two queue lists would be saved the same way. Progress and what a running entry says
     * change many times a second and are not saved, so they don't cause writes. Unchanged items
     * are the same objects, so this is cheap even for a long history.
     */
    fun samePersisted(a: List<DownloadItem>, b: List<DownloadItem>): Boolean =
        a.size == b.size && a.indices.all { a[it] === b[it] || persisted(a[it]) == persisted(b[it]) }

    private fun persisted(item: DownloadItem) =
        item.copy(progress = -1f, coverFile = null, pictureUrl = null, transfer = null, running = 0, note = item.note.takeIf { item.phase !in ACTIVE })

    private fun DownloadRecord.toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("url", url)
        .put("kind", kind.name)
        .put("videoQuality", videoQuality.name)
        .put("itemCount", itemCount)
        .putOpt("title", title)
        .putOpt("request", request?.toJson())
        .put("phase", phase.name)
        .putOpt("note", note?.name?.takeIf { phase !in ACTIVE })
        .putOpt("problem", problem?.name)
        .putOpt("errorDetail", errorDetail)
        .putOpt("errorStep", errorStep?.name)
        .putOpt("file", file?.toJson())
        .put("fileMissing", fileMissing)
        .put("savedCount", savedCount)
        .put("skippedCount", skippedCount)
        .put("failedCount", failedCount)
        .put("createdAt", createdAt)
        .putOpt("finishedAt", finishedAt)
        .putOpt("source", source?.name)
        .putOpt("pageTitle", pageTitle)
        .putOpt("channel", channel)
        .putOpt("durationMs", durationMs)
        .putOpt("sizeBytes", sizeBytes)
        .putOpt("onWifi", true.takeIf { onWifi })
        .putOpt("doneSources", doneSources.takeIf { it.isNotEmpty() }?.let { JSONArray(it.sorted()) })
        .putOpt("namedCount", namedCount.takeIf { it > 0 })
        .putOpt("unnamedCount", unnamedCount.takeIf { it > 0 })
        .putOpt("folderProblem", folderProblem?.name)

    private fun JSONObject.toRecord(): DownloadRecord {
        val kind = enumValue<MediaKind>(getString("kind")) ?: throw JSONException("Unknown kind")
        // Versions up to 2026.12.31-1333 saved sentences.
        val oldError = text("error")
        val known = enumValue<Problem>(text("problem")) ?: oldError?.let(OldHistory::problem)
        return DownloadRecord(
            id = getString("id"),
            url = getString("url"),
            kind = kind,
            videoQuality = enumValue<VideoQuality>(optString("videoQuality")) ?: VideoQuality.AUTO,
            // None when a playlist's name was only added to songs that were saved already.
            itemCount = optInt("itemCount", 1).coerceAtLeast(0),
            title = text("title"),
            request = optJSONObject("request")?.let { runCatching { it.toRequest(kind) }.getOrNull() },
            // A phase from a newer version is shown as interrupted, which is always safe to retry or remove.
            phase = enumValue<Phase>(optString("phase")) ?: Phase.Interrupted,
            note = enumValue<Note>(text("note")) ?: OldHistory.note(optString("status")),
            // One that this version doesn't know still shows as a failure, and an old sentence is kept as its details.
            problem = known ?: Problem.UNKNOWN.takeIf { oldError != null || has("problem") },
            errorDetail = text("errorDetail")?.takeIf { it != oldError } ?: oldError.takeIf { known == null },
            file = optJSONObject("file")?.let { runCatching { it.toFile() }.getOrNull() },
            fileMissing = optBoolean("fileMissing"),
            savedCount = optInt("savedCount"),
            skippedCount = optInt("skippedCount"),
            failedCount = optInt("failedCount"),
            createdAt = optLong("createdAt"),
            finishedAt = number("finishedAt"),
            errorStep = enumValue<FailedStep>(text("errorStep")),
            source = enumValue<LinkSource>(text("source")),
            pageTitle = text("pageTitle"),
            channel = text("channel"),
            durationMs = number("durationMs"),
            sizeBytes = number("sizeBytes"),
            onWifi = optBoolean("onWifi"),
            doneSources = optJSONArray("doneSources")?.let { list -> (0 until list.length()).map(list::getInt).toSet() }.orEmpty(),
            namedCount = optInt("namedCount"),
            unnamedCount = optInt("unnamedCount"),
            folderProblem = enumValue<FolderProblem>(text("folderProblem")),
        )
    }

    private fun DownloadRequest.toJson(): JSONObject = JSONObject()
        .put("sources", sources.toJson())
        .putOpt("named", named.takeIf { it.isNotEmpty() }?.toJson())
        .put("videoQuality", options.quality.name)
        .put("overwrite", options.overwrite)
        .put("relativePath", options.folder.location)
        .putOpt("tree", options.folder.tree)
        .putOpt("playlistTitle", options.playlistTitle)

    private fun List<DownloadSource>.toJson() = JSONArray().also { list ->
        forEach {
            list.put(JSONObject().put("url", it.url).putOpt("title", it.title).putOpt("artist", it.artist)
                .putOpt("album", it.album).putOpt("position", it.position))
        }
    }

    private fun JSONArray.toSources() = (0 until length()).map { index ->
        val source = getJSONObject(index)
        DownloadSource(source.getString("url"), source.text("title"), source.text("artist"), source.text("album"),
            source.optInt("position", 0).takeIf { it > 0 })
    }

    private fun JSONObject.toRequest(kind: MediaKind): DownloadRequest {
        val sources = getJSONArray("sources").toSources()
        val named = optJSONArray("named")?.toSources().orEmpty()
        if (sources.isEmpty() && named.isEmpty()) throw JSONException("No sources")
        return DownloadRequest(sources, DownloadOptions(
            kind = kind,
            quality = enumValue<VideoQuality>(optString("videoQuality")) ?: VideoQuality.AUTO,
            overwrite = optBoolean("overwrite"),
            folder = SaveFolder(getString("relativePath"), text("tree")),
            playlistTitle = text("playlistTitle"),
        ), named)
    }

    private fun SavedFileRecord.toJson(): JSONObject = JSONObject()
        .put("uri", uri)
        .put("displayName", displayName)
        .put("mimeType", mimeType)
        .put("location", location)
        .put("kind", kind.name)
        .putOpt("title", title)
        .putOpt("artist", artist)
        .putOpt("album", album)
        .putOpt("resolution", resolution)
        .putOpt("durationMs", durationMs)
        .putOpt("sizeBytes", sizeBytes)
        .putOpt("own", false.takeIf { !own })

    private fun JSONObject.toFile(): SavedFileRecord =
        SavedFileRecord(
            uri = getString("uri"),
            displayName = getString("displayName"),
            mimeType = getString("mimeType"),
            location = getString("location"),
            kind = enumValue<MediaKind>(getString("kind")) ?: throw JSONException("Unknown kind"),
            title = text("title"),
            artist = text("artist"),
            album = text("album"),
            resolution = text("resolution"),
            durationMs = number("durationMs"),
            sizeBytes = number("sizeBytes"),
            own = optBoolean("own", true),
        )

    /** An optional string. org.json's optString turns a missing value into "" and null into "null". */
    private fun JSONObject.text(name: String): String? = if (has(name) && !isNull(name)) getString(name) else null

    private fun JSONObject.number(name: String): Long? = if (has(name) && !isNull(name)) getLong(name) else null

    private inline fun <reified T : Enum<T>> enumValue(name: String?): T? =
        enumValues<T>().firstOrNull { it.name == name }
}

/**
 * Reads and writes the history file. Each write goes to a temporary file that is flushed to disk
 * and then renamed over the old one, so a crash or a killed process leaves either the old or the
 * new history, never half of one. Callers write from one coroutine at a time.
 */
internal class DownloadHistoryStore(private val file: File) {
    /**
     * Saved records as they should appear after a restart. A missing file is an empty history.
     * A file that can't be read is moved aside to `<name>.bad` rather than overwritten later.
     */
    fun read(): List<DownloadRecord> {
        if (!file.isFile) return emptyList()
        return try {
            DownloadHistory.decode(file.readText()).map(DownloadHistory::restored)
        } catch (e: JSONException) {
            setAside()
            emptyList()
        } catch (e: IOException) {
            setAside()
            emptyList()
        }
    }

    @Throws(IOException::class)
    fun write(records: List<DownloadRecord>) {
        file.parentFile?.let { if (!it.isDirectory && !it.mkdirs()) throw IOException("Could not create $it") }
        val temporary = File(file.path + ".tmp")
        FileOutputStream(temporary).use { out ->
            out.write(DownloadHistory.encode(records).toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        try {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            temporary.delete()
            throw e
        }
    }

    private fun setAside() {
        val bad = File(file.path + ".bad")
        bad.delete()
        file.renameTo(bad)
    }
}

internal fun DownloadItem.toRecord() = DownloadRecord(
    id = id, url = url, kind = kind, videoQuality = videoQuality, itemCount = itemCount, title = title,
    request = request, phase = phase, note = note, problem = problem, errorDetail = errorDetail,
    file = saved?.let {
        SavedFileRecord(it.uri.toString(), it.displayName, it.mimeType, it.location, it.kind, it.title, it.artist,
            it.album, it.resolution, it.durationMs, it.sizeBytes, it.own)
    },
    fileMissing = fileMissing, savedCount = savedCount, skippedCount = skippedCount, failedCount = failedCount,
    createdAt = createdAt, finishedAt = finishedAt, errorStep = errorStep, source = source, pageTitle = pageTitle,
    channel = channel, durationMs = durationMs, sizeBytes = sizeBytes, onWifi = onWifi,
    doneSources = doneSources, namedCount = namedCount, unnamedCount = unnamedCount, folderProblem = folderProblem,
)

internal fun DownloadRecord.toItem() = DownloadItem(
    id = id, url = url, kind = kind, itemCount = itemCount, videoQuality = videoQuality, phase = phase,
    note = note, problem = problem, errorDetail = errorDetail, errorStep = errorStep,
    saved = file?.let {
        MediaStoreSaver.Saved(Uri.parse(it.uri), it.displayName, it.mimeType, it.location, it.kind, it.title,
            it.artist, it.album, it.resolution, it.durationMs, it.sizeBytes, it.own)
    },
    savedCount = savedCount, skippedCount = skippedCount, failedCount = failedCount, title = title,
    request = request, fileMissing = fileMissing, createdAt = createdAt, finishedAt = finishedAt, source = source,
    pageTitle = pageTitle, channel = channel, durationMs = durationMs, sizeBytes = sizeBytes, onWifi = onWifi,
    doneSources = doneSources, namedCount = namedCount, unnamedCount = unnamedCount, folderProblem = folderProblem,
)
