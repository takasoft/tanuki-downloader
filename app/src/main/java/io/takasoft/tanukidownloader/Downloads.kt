package io.takasoft.tanukidownloader

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

private sealed interface ItemResult {
    data class Saved(val file: MediaStoreSaver.Saved, val problem: FolderProblem? = null) : ItemResult
    data class Existing(val file: MediaStoreSaver.Saved) : ItemResult
    data object InProgress : ItemResult
}

/**
 * The download queue, from adding an item to saving its file. There is one for the whole app, so the screen and
 * the downloads that Wi-Fi starts in the background share it. That way an item never runs twice, and only one
 * writer saves the queue. It keeps running while the screen is closed, until Android stops the app.
 *
 * The queue and its history are saved in [DownloadHistory.FILE_NAME], so finished and waiting items stay
 * listed after restarts, updates, and restores, and work that was cut off comes back as interrupted.
 *
 * Call it from the main thread. Progress comes from other threads, which only change [items].
 */
internal class Downloads private constructor(private val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preferences = app.getSharedPreferences(DownloadViewModel.PREFS, Context.MODE_PRIVATE)
    private val _items = MutableStateFlow(emptyList<DownloadItem>())
    /** In the order they were added, which is also the order they start. */
    val items = _items.asStateFlow()
    /** Called right after each change of [items], on the thread that made it. */
    val watchers = CopyOnWriteArraySet<() -> Unit>()
    private val queue = DownloadQueue(scope, DownloadViewModel.parallelDownloads(preferences))
    /** Conversions need no network, so they never wait for a download or take its slot. One at a time keeps the phone cool. */
    private val conversions = DownloadQueue(scope, 1)
    /** One lock per saved video, so a playlist tag is never written into a video while it is being converted. */
    private val videoLocks = mutableMapOf<Uri, Mutex>()
    private val store = SavedFiles(app)
    /** Videos that one item is working on, by format: true while the file is made, false while it only gets a playlist's name. */
    private val inFlight = MutableStateFlow(emptyMap<Pair<String, MediaKind>, Boolean>())
    /** Held while a saved song gets a playlist's name, so a long list of them leaves the phone some room. */
    private val naming = Mutex()
    /** Items that are being stopped to wait for Wi-Fi again, unlike cancelled ones. */
    private val pausing = mutableSetOf<String>()
    /** Installing an update ends the app, so nothing may start meanwhile. */
    private val paused = MutableStateFlow(false)
    /** What the user wanted to start in the meantime. After an update it is still there, waiting. */
    private val startLater = mutableSetOf<String>()
    private val history = DownloadHistoryStore(File(app.filesDir, DownloadHistory.FILE_NAME))
    /** The chosen folders that could be used when the saved files were last looked up. */
    private var folders = emptySet<Uri>()
    /** The items as last written to [history]. */
    private val written = MutableStateFlow(emptyList<DownloadItem>())

    /** Completes once the saved history is in [items]. */
    val historyLoaded = CompletableDeferred<Unit>()
    /** Completes once restored items' files have been looked up and marked when missing. */
    val savedFilesChecked = CompletableDeferred<Unit>()

    init {
        // The app may have been stopped while it was writing a playlist tag into a saved file.
        scope.launch(Dispatchers.IO) { SavedFileRewriter(app).recover() }
        // A download that was running when the app was killed left its working folder behind. At the
        // first start in a process no download can be using one yet.
        val first = leftoversChecked.compareAndSet(false, true)
        val leftovers = if (first) listOf("downloads", "tags").flatMap { File(app.cacheDir, it).listFiles().orEmpty().toList() } else emptyList()
        val started = System.currentTimeMillis() / 1000
        scope.launch {
            val restored = withContext(Dispatchers.IO) { history.read() }.map { it.toItem() }
            // A link shared at launch may already be queued. History is older, so it goes first.
            change { restored + it }
            written.value = restored
            if (first) launch(Dispatchers.IO) {
                // A waiting item continues with what it had already downloaded.
                val waiting = restored.filter { it.phase == Phase.Waiting }.map { it.id }
                leftovers.filterNot { folder -> waiting.any(folder.name::startsWith) }.forEach { it.deleteRecursively() }
                try {
                    store.removeUnfinished(before = started)
                } catch (e: RuntimeException) {
                    // For example while shared storage isn't mounted. The next start tries again.
                    Log.w(TAG, "could not remove unfinished files", e)
                }
            }
            // One writer saves every change in order. Parallel downloads only change the state, and
            // conflation skips states that were replaced before they could be written.
            launch(Dispatchers.IO) {
                items.distinctUntilChanged(DownloadHistory::samePersisted).conflate()
                    .collect { items ->
                        try {
                            history.write(items.map { it.toRecord() })
                        } catch (e: IOException) {
                            Log.w(TAG, "could not save the download history", e)
                        }
                        written.value = items
                    }
            }
            historyLoaded.complete(Unit)
            folders = withContext(Dispatchers.IO) { ChosenFolders(app).available() }
            checkSavedFiles(restored)
            savedFilesChecked.complete(Unit)
        }
    }

    /** Starts waiting items when the phone is on Wi-Fi. */
    val wifi = WifiStart(app, this, scope)

    /** Returns once the queue as it is now is on disk. Android can stop the app right after background work ends. */
    suspend fun awaitWritten() {
        written.first { DownloadHistory.samePersisted(it, items.value) }
    }

    fun launch(block: suspend () -> Unit) = scope.launch { block() }

    private fun change(change: (List<DownloadItem>) -> List<DownloadItem>) {
        _items.update(change)
        watchers.forEach { it() }
    }

    private fun item(id: String) = items.value.firstOrNull { it.id == id }

    fun setParallelDownloads(count: Int) {
        queue.slots = count
    }

    /**
     * Finds restored items' files again. After a restore on another phone or a reinstall, a file can
     * have a new MediaStore URI, or be gone. Items keep their place either way, marked when missing.
     *
     * This also fills in the length and size of items saved by the first release, which didn't keep
     * them. MediaStore knows both, so no file is opened.
     */
    private suspend fun checkSavedFiles(restored: List<DownloadItem>) {
        val files = restored.mapNotNull { it.saved }
        val playlists = restored.filter { it.itemCount > 1 && it.savedCount + it.skippedCount > 0 || it.itemCount == 0 }.associateBy { it.id }
        val playlistKinds = playlists.values.map { it.kind }.distinct()
        if (files.isEmpty() && playlistKinds.isEmpty()) return
        val (found, byVideo) = try {
            withContext(Dispatchers.IO) { store.locate(files) to playlistKinds.associateWith(store::byVideoId) }
        } catch (e: IOException) {
            Log.w(TAG, "could not check saved downloads", e)
            return
        } catch (e: SecurityException) {
            Log.w(TAG, "could not check saved downloads", e)
            return
        }
        change { items ->
            items.map { item ->
                if (item.id in playlists) return@map withPlaylistFiles(item, byVideo[item.kind].orEmpty())
                val saved = item.saved ?: return@map item
                if (saved !in found) return@map item
                val current = found[saved]
                if (current == null) item.copy(fileMissing = true) else item.copy(saved = current, fileMissing = false)
            }
        }
    }

    /**
     * Looks for the saved files again when a chosen folder came or went, for example with its SD card, or was chosen
     * again after a reinstall.
     */
    fun checkFolders() = scope.launch {
        savedFilesChecked.await()
        val now = withContext(Dispatchers.IO) { ChosenFolders(app).available() }
        if (now == folders) return@launch
        folders = now
        withContext(Dispatchers.IO) {
            ChosenFolders(app).removeUnfinished()
            // A tag change may have been cut off when the card was taken out.
            SavedFileRewriter(app).recover()
        }
        checkSavedFiles(items.value.filter { it.finished })
    }

    /** A restored playlist with its first video's file, and with its totals when the history has none. */
    private fun withPlaylistFiles(item: DownloadItem, files: Map<String, MediaStoreSaver.Saved>): DownloadItem {
        fun files(sources: List<DownloadSource>?) = sources.orEmpty().map { source -> LinkParser.videoId(source.url)?.let(files::get) }
        if (item.itemCount == 0) return item.copy(coverFile = item.coverFile ?: files(item.request?.named).firstNotNullOfOrNull { it?.uri })
        val saved = files(item.request?.sources)
        val cover = item.copy(coverFile = item.coverFile ?: saved.firstOrNull()?.uri)
        if (item.durationMs != null || item.sizeBytes != null) return cover
        return saved.filterNotNull().fold(cover, ::withFile)
    }

    /** Adds one saved file to a playlist's total length and size. */
    private fun withFile(item: DownloadItem, file: MediaStoreSaver.Saved) = item.copy(
        durationMs = listOfNotNull(item.durationMs, file.durationMs).takeIf { it.isNotEmpty() }?.sum(),
        sizeBytes = listOfNotNull(item.sizeBytes, file.sizeBytes).takeIf { it.isNotEmpty() }?.sum())

    fun cancel(id: String) {
        val item = item(id) ?: return
        if (!item.canCancel) return
        pausing.remove(id)
        updateDownload(id) { it.copy(phase = Phase.Cancelling, progress = -1f, note = null) }
        queueOf(item).cancel(id)
    }

    private fun queueOf(item: DownloadItem) = if (item.source == LinkSource.CONVERTED) conversions else queue

    /** Removes a waiting or finished item. Running items must be cancelled first. */
    fun remove(id: String) {
        val item = item(id) ?: return
        if (!item.canRemove) return
        if (item.phase == Phase.Queued) queueOf(item).cancel(id)
        change { items -> items.filterNot { it.id == id } }
        if (item.phase == Phase.Waiting) scope.launch(Dispatchers.IO) {
            File(app.cacheDir, "downloads").listFiles().orEmpty().filter { it.name.startsWith(id) }.forEach { it.deleteRecursively() }
        }
    }

    fun clearFinished() = change(DownloadHistory::clearFinished)

    // ---- waiting items

    /** Starts a waiting item now, on any network. */
    fun start(id: String) = begin(onWifi = false) { it.id == id }

    /** Starts every waiting item now, on any network, in the order they were added. */
    fun startAll() = begin(onWifi = false) { true }

    /** Starts every waiting item if [connection] allows it. They stop again when Wi-Fi is lost. */
    fun startOnWifi(connection: Connection) {
        if (connection.ready) begin(onWifi = true) { true }
    }

    private fun begin(onWifi: Boolean, which: (DownloadItem) -> Boolean) {
        if (onWifi && paused.value) return
        val ids = items.value.filter { it.phase == Phase.Waiting && which(it) }.map { it.id }.toSet()
        change { items ->
            items.map {
                if (it.id in ids) it.copy(phase = Phase.Queued, onWifi = onWifi) else it
            }
        }
        items.value.filter { it.id in ids }.forEach(::run)
    }

    /** Stops what Wi-Fi started and puts it back to waiting. A file that is being saved needs no network and is finished. */
    fun pauseWifiRun() {
        for (item in items.value) {
            if (item.runsOnWifi && item.canCancel) {
                pausing += item.id
                queue.cancel(item.id)
            }
        }
    }

    /** The notification's Cancel button. */
    fun cancelWifiRun() = items.value.filter { it.runsOnWifi }.forEach { cancel(it.id) }

    private fun backToWaiting(id: String) = updateDownload(id) {
        // Failed playlist items are tried again too, so their count starts over.
        it.copy(phase = Phase.Waiting, progress = -1f, note = null, onWifi = false, failedCount = 0)
    }

    /** Whether [id] can't go on because Wi-Fi started it and is gone. Its error is then only a consequence. */
    private fun lostWifi(id: String) = item(id)?.let { it.runsOnWifi && it.phase != Phase.Cancelling } == true && wifi.refresh().lost

    // ---- while Android installs an update

    /** Whether something would be cut off if the app ended now. Waiting items wouldn't. */
    val busy: Boolean get() = items.value.any { !it.finished && it.phase != Phase.Waiting }

    /** Keeps every item from starting until [resume]. Returns false, and changes nothing, while something runs. */
    fun pause(): Boolean {
        if (!busy) paused.value = true
        return paused.value
    }

    fun resume() {
        paused.value = false
        val ids = startLater.toSet().also { startLater.clear() }
        begin(onWifi = false) { it.id in ids }
    }

    suspend fun awaitResumed() {
        paused.first { !it }
    }

    // ---- running items

    /** Queues a failed, cancelled, or interrupted item again as a new item, with the same videos and settings. A conversion converts again. */
    fun retry(id: String) {
        val item = item(id) ?: return
        val request = item.request?.takeIf { item.canRetry } ?: return
        change { items -> items.filterNot { it.id == id } }
        add(item.url, request.sources, request.options, item.source, if (item.itemCount > 1) PreviewDetails()
            else PreviewDetails(item.pageTitle, item.channel, item.pictureUrl, durationSeconds = item.durationMs?.div(1000)), named = request.named)
    }

    /**
     * Adds an item and starts it, or with [wait] leaves it to [wifi] or the user. [details] is what is already known about a
     * single video, so its entry has a name while it waits, and [picture] is a saved file to show for it until then.
     * [named] are saved videos that only get the playlist's name, see [DownloadRequest].
     */
    fun add(url: String, sources: List<DownloadSource>, options: DownloadOptions, source: LinkSource?,
            details: PreviewDetails = PreviewDetails(), picture: Uri? = null, wait: Boolean = false,
            named: List<DownloadSource> = emptyList()): String {
        val item = DownloadItem(UUID.randomUUID().toString(), url, options.kind, sources.size, options.quality,
            title = if (sources.size == 1) sources.single().title else options.playlistTitle,
            request = DownloadRequest(sources, options, named), createdAt = System.currentTimeMillis(), source = source,
            pageTitle = details.title, channel = details.channel, durationMs = details.durationSeconds?.times(1000),
            coverFile = picture, pictureUrl = details.thumbnailUrl)
            .let { if (wait) it.copy(phase = Phase.Waiting) else it }
        change { it + item }
        if (!wait) run(item)
        return item.id
    }

    private fun run(item: DownloadItem) {
        if (paused.value) {
            startLater += item.id
            updateDownload(item.id) { it.copy(phase = Phase.Waiting) }
            return
        }
        val (sources, options, named) = checkNotNull(item.request)
        val converting = item.source == LinkSource.CONVERTED
        pausing.remove(item.id)
        queueOf(item).enqueue(item.id, onCancelled = {
            if (pausing.remove(item.id)) backToWaiting(item.id)
            else updateDownload(item.id) { it.copy(phase = Phase.Cancelled, progress = -1f, note = null) }
        }) {
            try {
                coroutineScope {
                    // Beside the downloads, because it needs no network and takes no download's slot.
                    val names = launch { nameSaved(item.id, named, options) }
                    try {
                        when {
                            sources.isEmpty() -> onlyNamed(item.id, names)
                            sources.size > 1 -> savePlaylist(item.id, sources, options, converting, names)
                            converting -> convertSingle(item.id, sources.single(), options)
                            else -> downloadSingle(item.id, sources.single(), options, names)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The saved songs get the name also when a download fails.
                        finishNames(item.id, names)
                        throw e
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MediaStoreSaver.ReplacementCleanupException) {
                Log.w(TAG, "could not remove previous download", e)
                updateDownload(item.id) {
                    it.copy(phase = Phase.Failed, progress = -1f, saved = e.saved, note = Note.REPLACED, problem = Problem.OLD_COPY,
                        folderProblem = e.problem)
                }
            } catch (e: Exception) {
                Log.w(TAG, "download failed: ${e.forLog()}")
                if (pausing.remove(item.id) || lostWifi(item.id)) {
                    backToWaiting(item.id)
                    return@enqueue
                }
                val failure = describeFailure(e, item.url)
                updateDownload(item.id) {
                    it.copy(phase = Phase.Failed, progress = -1f, note = null, problem = failure.problem,
                        errorDetail = failure.detail, errorStep = failure.step)
                }
            }
        }
    }

    private suspend fun downloadSingle(id: String, source: DownloadSource, options: DownloadOptions, names: Job) {
        val result = queue.withSlot {
            updateDownload(id) { it.copy(phase = Phase.Preparing, progress = -1f) }
            downloadOnce(id, source, options, onProgress = { progress, eta, line -> onProgress(id, progress, eta, line) },
                onDetails = { details ->
                    updateDownload(id) {
                        it.copy(pageTitle = details.title ?: it.pageTitle, channel = details.channel ?: it.channel,
                            durationMs = details.durationSeconds?.times(1000) ?: it.durationMs,
                            pictureUrl = details.thumbnailUrl ?: it.pictureUrl)
                    }
                },
                onSaving = { onSaving(id) })
        }
        finishNames(id, names)
        singleDone(id, result)
    }

    private suspend fun convertSingle(id: String, source: DownloadSource, options: DownloadOptions) {
        val result = conversions.withSlot {
            updateDownload(id) { it.copy(phase = Phase.Preparing, progress = -1f) }
            convertOnce(source, options, onProgress = { progress ->
                updateDownload(id) {
                    if (it.phase == Phase.Cancelling || it.finished) it
                    else it.copy(phase = Phase.Processing, progress = progress)
                }
            }, onSaving = { onSaving(id) })
        }
        singleDone(id, result)
    }

    private fun onSaving(id: String) =
        updateDownload(id) { it.copy(phase = Phase.Saving, progress = -1f) }

    private fun singleDone(id: String, result: ItemResult) {
        updateDownload(id) {
            it.copy(phase = Phase.Done, progress = 100f, note = when (result) {
                is ItemResult.Saved -> null
                is ItemResult.Existing -> Note.EXISTING
                ItemResult.InProgress -> Note.DUPLICATE
            }, saved = when (result) {
                is ItemResult.Saved -> result.file
                is ItemResult.Existing -> result.file
                ItemResult.InProgress -> null
            }, folderProblem = (result as? ItemResult.Saved)?.problem)
        }
    }

    /**
     * Downloads a playlist's videos side by side. Each video takes its own queue slot, in playlist
     * order, so the parallel limit covers playlists and single videos together. A video that fails
     * is counted and the rest continue. A sign-in check stops videos that have not started yet,
     * because it applies to the whole connection.
     *
     * With [converting], it makes songs from the saved videos instead, one after the other.
     */
    private suspend fun savePlaylist(id: String, sources: List<DownloadSource>, options: DownloadOptions, converting: Boolean, names: Job) {
        val total = sources.size
        val lane = if (converting) conversions else queue
        // Percent done for each running video, keyed by playlist position. Progress arrives on yt-dlp's thread.
        val running = ConcurrentHashMap<Int, Float>()
        var firstFailure: Exception? = null
        var blocked = false
        // An item that went back to waiting goes on with the videos that are left.
        val finished = item(id)?.doneSources.orEmpty()
        fun refresh() = updateDownload(id) { item ->
            if (item.phase == Phase.Cancelling || item.phase == Phase.Waiting || item.finished) return@updateDownload item
            val done = item.savedCount + item.skippedCount + item.failedCount
            if (running.isEmpty() && done == 0) return@updateDownload item
            val fraction = (done + running.values.sumOf { it.coerceIn(0f, 100f).toDouble() } / 100) / total
            item.copy(phase = Phase.Downloading, progress = (fraction * 100).toFloat(), running = running.size)
        }
        coroutineScope {
                sources.forEachIndexed { index, source ->
                    if (index in finished) return@forEachIndexed
                    // Undispatched, so each video asks for its slot now, in playlist order.
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        lane.withSlot {
                            if (blocked) return@withSlot
                            running[index] = 0f
                            refresh()
                            try {
                                val onProgress = { progress: Float ->
                                    if (progress >= 0f) {
                                        running[index] = progress
                                        refresh()
                                    }
                                }
                                val result = if (converting) convertOnce(source, options, onProgress)
                                    else downloadOnce(id, source, options, onProgress = { progress, _, _ -> onProgress(progress) })
                                val file = when (result) {
                                    is ItemResult.Saved -> result.file
                                    is ItemResult.Existing -> result.file
                                    ItemResult.InProgress -> null
                                }
                                updateDownload(id) {
                                    val counted = if (result is ItemResult.Saved) it.copy(savedCount = it.savedCount + 1, doneSources = it.doneSources + index,
                                        folderProblem = result.problem ?: it.folderProblem)
                                        else it.copy(skippedCount = it.skippedCount + 1, doneSources = it.doneSources + index)
                                    if (file == null) return@updateDownload counted
                                    withFile(counted, file).copy(coverFile = if (index == 0) file.uri else it.coverFile)
                                }
                                Log.i(TAG, "playlist item ${index + 1} of $total counted")
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                // Only failures of one video skip to the next item. Saving and cancel errors stop the playlist.
                                val onlyThisOne = e is DownloadStepFailure && e.cause is YoutubeDLException ||
                                    e is ConversionFailure && !e.outOfSpace
                                if (!onlyThisOne || lostWifi(id)) throw e
                                Log.w(TAG, "playlist item ${index + 1} failed: ${e.forLog()}")
                                if (firstFailure == null) firstFailure = e
                                updateDownload(id) { it.copy(failedCount = it.failedCount + 1) }
                                // A network-wide sign-in challenge won't be fixed by trying the next item.
                                if (e.message.orEmpty().contains("not a bot", ignoreCase = true)) blocked = true
                            } finally {
                                running.remove(index)
                                refresh()
                            }
                        }
                    }
                }
        }
        finishNames(id, names)
        Log.i(TAG, "playlist of $total finished")
        updateDownload(id) {
            val failure = firstFailure?.let { error -> describeFailure(error, it.url) }
            it.copy(phase = if (it.savedCount + it.skippedCount == 0) Phase.Failed else Phase.Done,
                progress = 100f, note = Note.COUNTED, problem = failure?.problem, errorDetail = failure?.detail, errorStep = failure?.step)
        }
    }

    // ---- a playlist's name for songs that are already saved

    /**
     * Adds the playlist to the tags of [named], one after the other. Nothing is downloaded, and a song that can't
     * be changed is only counted. An item that stopped in between goes on after the songs that it had done.
     */
    private suspend fun nameSaved(id: String, named: List<DownloadSource>, options: DownloadOptions) {
        val done = item(id)?.let { it.namedCount + it.unnamedCount } ?: return
        for (source in named.drop(done)) {
            val added = nameOne(id, source, options)
            updateDownload(id) { if (added) it.copy(namedCount = it.namedCount + 1) else it.copy(unnamedCount = it.unnamedCount + 1) }
        }
    }

    private suspend fun nameOne(id: String, source: DownloadSource, options: DownloadOptions): Boolean {
        val videoId = LinkParser.videoId(source.url) ?: return false
        val playlist = membership(source, options) ?: return false
        val key = videoId to options.kind
        // Another download may be replacing this very file.
        claim(key, making = false)
        try {
            val file = withContext(Dispatchers.IO) { store.findSaved(options.kind, videoId) }.firstOrNull() ?: return false
            updateDownload(id) { if (it.itemCount == 0 && it.coverFile == null) it.copy(coverFile = file.uri) else it }
            return naming.withLock { addPlaylistTo(file, playlist) }
        } catch (e: IOException) {
            Log.w(TAG, "could not look up a saved song", e)
            return false
        } catch (e: SecurityException) {
            Log.w(TAG, "could not look up a saved song", e)
            return false
        } finally {
            inFlight.update { it - key }
        }
    }

    /** Waits for the names after the downloads are done, which is only noticed when there are many. */
    private suspend fun finishNames(id: String, names: Job) {
        if (names.isCompleted) return
        updateDownload(id) {
            if (it.phase == Phase.Cancelling || it.finished) it
            else it.copy(phase = Phase.Processing, progress = -1f, note = Note.NAMING)
        }
        names.join()
    }

    /** An item without anything to download: every song was saved already. */
    private suspend fun onlyNamed(id: String, names: Job) {
        finishNames(id, names)
        updateDownload(id) {
            if (it.namedCount > 0) it.copy(phase = Phase.Done, progress = 100f, note = null)
            else it.copy(phase = Phase.Failed, progress = -1f, note = null, problem = Problem.NAME_NOT_ADDED)
        }
    }

    /** Waits until no other item works on the video [key], and then marks it. Main thread only, like [inFlight]. */
    private suspend fun claim(key: Pair<String, MediaKind>, making: Boolean = true) {
        while (key in inFlight.value) inFlight.first { key !in it }
        inFlight.update { it + (key to making) }
    }

    /** The problem, details, and step for a failed download of [link]. */
    private fun describeFailure(e: Exception, link: String): ErrorMessages.Failure {
        if (e is DownloadStepFailure) {
            if (e.problem != null) return ErrorMessages.Failure(e.problem, null, e.step)
            val cause = e.cause
            return ErrorMessages.describe(cause?.message, e.step, output = e.output,
                errorType = cause?.javaClass?.simpleName, link = link)
        }
        if (e is ConversionFailure) return ErrorMessages.Failure(e.problem, e.detail, e.step)
        return ErrorMessages.describe(e.message, null, errorType = e.javaClass.simpleName)
    }

    private suspend fun downloadOnce(
        id: String,
        source: DownloadSource,
        options: DownloadOptions,
        onProgress: (Float, Long, String) -> Unit,
        onDetails: (PreviewDetails) -> Unit = {},
        onSaving: () -> Unit = {},
    ): ItemResult {
        val videoId = checkNotNull(LinkParser.itemId(source.url)) { "No video ID for queued item" }
        val key = videoId to options.kind
        // Main-thread only. Parallel jobs never download or replace the same video and format at once. A playlist's
        // song waits for the other job, because its file has to get this playlist's name too.
        if (inFlight.value[key] == true && membership(source, options) == null) return ItemResult.InProgress
        claim(key)
        try {
            val existing = withContext(Dispatchers.IO) { store.findSaved(options.kind, videoId) }
            if (!options.overwrite && existing.isNotEmpty()) {
                val file = existing.first()
                membership(source, options)?.let { addPlaylistTo(file, it) }
                return ItemResult.Existing(file)
            }
            return downloadItem(id, source, existing, options, onProgress, onDetails, onSaving).let { ItemResult.Saved(it.file, it.problem) }
        } finally {
            inFlight.update { it - key }
        }
    }

    /**
     * Makes a song from [source]'s saved video. Files on the phone are all it needs, so it doesn't use
     * yt-dlp and works offline. It counts as downloading the video's audio, so both never run at once.
     */
    private suspend fun convertOnce(source: DownloadSource, options: DownloadOptions, onProgress: (Float) -> Unit,
                                    onSaving: () -> Unit = {}): ItemResult {
        val videoId = checkNotNull(LinkParser.itemId(source.url)) { "No video ID for queued item" }
        val key = videoId to MediaKind.AUDIO
        if (inFlight.value[key] == true) return ItemResult.InProgress
        claim(key)
        try {
            return convertVideo(videoId, source, options, onProgress, onSaving)
        } finally {
            inFlight.update { it - key }
        }
    }

    private suspend fun convertVideo(videoId: String, source: DownloadSource, options: DownloadOptions,
                                     onProgress: (Float) -> Unit, onSaving: () -> Unit): ItemResult {
        val workDir = File(app.cacheDir, "downloads/${UUID.randomUUID()}")
        try {
            val (existing, video) = withContext(Dispatchers.IO) {
                store.findSaved(MediaKind.AUDIO, videoId) to store.findSaved(MediaKind.VIDEO, videoId).firstOrNull()
            }
            val keep = existing.firstOrNull().takeUnless { options.overwrite }
            if (video == null) return keep?.let(ItemResult::Existing) ?: throw missingVideo(videoId)
            YtDlpRuntime.prepareFfmpeg(app)
            val converter = AudioConverter(app)
            val lock = videoLocks.getOrPut(video.uri) { Mutex() }
            if (keep != null) {
                // Like a download, a saved song joins the playlists that its video came from.
                val facts = lock.withLock {
                    runInterruptible(Dispatchers.IO) {
                        workDir.mkdirs()
                        try {
                            converter.open(video, workDir) { converter.facts(it, workDir) }
                        } catch (e: IOException) {
                            Log.w(TAG, "could not read the video's playlists", e)
                            null
                        } catch (e: ConversionFailure) {
                            Log.w(TAG, "could not read the video's playlists", e)
                            null
                        }
                    }
                }
                val playlists = PlaylistGrouping.memberships(facts?.tags?.get("grouping")) + listOfNotNull(membership(source, options))
                playlists.distinctBy { PlaylistGrouping.cleanName(it.name) }.forEach { addPlaylistTo(keep, it) }
                return ItemResult.Existing(keep)
            }
            val song = lock.withLock {
                runInterruptible(Dispatchers.IO) {
                    workDir.mkdirs()
                    onProgress(0f)
                    val song = File(workDir, ConvertCommands.songName(video.displayName))
                    val facts = converter.open(video, workDir) { file ->
                        converter.facts(file, workDir).also { converter.extract(file, it, song, workDir, onProgress) }
                    }
                    tagSong(song, video, facts, source, existing, options, workDir)
                    song
                }
            }
            onSaving()
            try {
                return withContext(Dispatchers.IO) { store.save(song, MediaKind.AUDIO, existing, options.folder, source.title) }
                    .let { ItemResult.Saved(it.file, it.problem) }
            } catch (e: MediaStoreSaver.ReplacementCleanupException) {
                throw e
            } catch (e: IOException) {
                throw ConversionFailure.of(e.message, FailedStep.SAVE, app.cacheDir.usableSpace)
            }
        } catch (e: MediaStoreSaver.ReplacementCleanupException) {
            throw e
        } catch (e: IOException) {
            throw ConversionFailure.of(e.message, FailedStep.CONVERT, app.cacheDir.usableSpace)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { workDir.deleteRecursively() }
        }
    }

    /** Why the app can't find the saved video of [videoId]. An entry in the queue may still know where it was. */
    private suspend fun missingVideo(videoId: String): ConversionFailure {
        val file = items.value.lastOrNull {
            it.kind == MediaKind.VIDEO && it.itemCount == 1 && it.saved != null && LinkParser.itemId(it.url) == videoId
        }?.saved ?: return ConversionFailure(Problem.VIDEO_GONE)
        if (!withContext(Dispatchers.IO) { store.folderAvailable(file.uri) }) return ConversionFailure(Problem.VIDEO_FOLDER_GONE)
        val notAllowed = withContext(Dispatchers.IO) {
            try {
                app.contentResolver.openFileDescriptor(file.uri, "r")?.close()
                false
            } catch (e: SecurityException) {
                true
            } catch (e: IOException) {
                false
            } catch (e: RuntimeException) {
                // Android's answer for a file that is gone from a chosen folder.
                false
            }
        }
        return ConversionFailure(if (notAllowed) Problem.VIDEO_NOT_ALLOWED else Problem.VIDEO_GONE)
    }

    /**
     * Gives a converted [song] the tags and cover art that an audio download would have. Without a
     * connection, a picture from the video is the cover.
     */
    private fun tagSong(song: File, video: MediaStoreSaver.Saved, facts: AudioConverter.Facts, source: DownloadSource,
                        replace: List<MediaStoreSaver.Saved>, options: DownloadOptions, work: File) {
        val tagger = TagWriter(app)
        val previous = replace.map { tagger.savedGrouping(it.uri, "m4a", work) }
        val grouping = PlaylistGrouping.combined(
            previous + facts.tags["grouping"] + PlaylistGrouping.tagFor(membership(source, options)))
        // A short limit, because the picture isn't worth a long wait here when the video has one too.
        val cover = fetchCover(source.url, emptyList(), work, connectMs = 3_000, readMs = 5_000) ?: AudioConverter(app).frame(video, work)
        tagger.tagDownload(song, SongNames.edits(facts.tags, video.displayName, source, grouping), cover, work)
    }

    private suspend fun downloadItem(
        id: String,
        source: DownloadSource,
        replace: List<MediaStoreSaver.Saved>,
        options: DownloadOptions,
        onProgress: (Float, Long, String) -> Unit,
        onDetails: (PreviewDetails) -> Unit,
        onSaving: () -> Unit,
    ): SavedFiles.Result {
        // A private working folder per video keeps parallel downloads and their FFmpeg steps apart. Its name
        // stays the same for an item that goes back to waiting, so yt-dlp continues the file it had begun.
        val itemId = LinkParser.itemId(source.url)
        val otherSite = LinkParser.site(source.url) != null
        // From the preview. yt-dlp's own address replaces it in the entry, but that one can fail too.
        val picture = item(id)?.pictureUrl
        val workDir = File(app.cacheDir, "downloads/$id-${itemId?.replace(' ', '-')}")
        val log = OutputLog()
        var saved = false
        try {
            val output = YtDlpRuntime.use(app, "download") { runtime ->
                YtDlpRuntime.initFfmpeg(app)
                workDir.mkdirs()
                val target = TestHooks.videoSource?.invoke(source.url) ?: source.url
                // The ending keeps it from being taken for the download itself.
                val details = File(workDir, "details.tmp")
                val request = YoutubeDLRequest(target).apply {
                    YtDlpOptions.build(options.kind, workDir, options.quality, itemId.takeIf { otherSite }).forEach { (name, value) ->
                        if (value == null) addOption(name) else addOption(name, value)
                    }
                    if (otherSite) addCommands(YtDlpOptions.forOtherSite())
                    addCommands(YtDlpOptions.detailsTo(details, otherSite))
                }
                var known: PreviewDetails? = null
                var detailsRead = false
                val started = SystemClock.elapsedRealtime()
                var stopped: Problem? = null
                // A page can turn out to be a document, or a stream that never ends. Neither is worth waiting for.
                fun stop(problem: Problem) {
                    if (stopped != null) return
                    stopped = problem
                    runtime.destroyProcessById(workDir.name)
                }
                fun failure(e: Exception) = DownloadStepFailure(log.step, log.lines(), e, if (!otherSite) null else stopped ?: log.skipped
                    ?: (known ?: readDetails(details, true))?.extension?.let { OutputFiles.problemWith(it, options.kind) })
                try {
                    runtime.execute(request, workDir.name) { progress, eta, line ->
                        log.add(line)
                        val received = if (otherSite) EntryDetails.receivedSize(line) else null
                        // yt-dlp writes the file whole before it starts to download.
                        if (!detailsRead && (progress >= 0f || received != null)) {
                            detailsRead = true
                            known = readDetails(details, otherSite)?.also(onDetails)
                            known?.extension?.let { OutputFiles.problemWith(it, options.kind) }?.let(::stop)
                        }
                        if (received != null && (received > (TestHooks.maxUnknownBytes ?: MAX_UNKNOWN_BYTES) ||
                                SystemClock.elapsedRealtime() - started > MAX_UNKNOWN_MS)) stop(Problem.LIVE)
                        onProgress(progress, eta, line)
                    }
                } catch (e: YoutubeDLException) {
                    throw failure(e)
                } catch (e: YoutubeDL.CanceledException) {
                    throw failure(e)
                }
                val picked = OutputFiles.pickResult(workDir)?.takeIf { stopped == null }
                    ?: throw failure(YoutubeDLException("yt-dlp finished but produced no file"))
                if (otherSite) OutputFiles.problemWith(picked.extension, options.kind)?.let {
                    throw DownloadStepFailure(log.step, log.lines(), YoutubeDLException("yt-dlp made a .${picked.extension} file"), it)
                }
                onProgress(-1f, 0, "[Metadata] Adding tags")
                addTags(picked, source, listOfNotNull(known?.thumbnailUrl, picture).distinct(), replace, options, workDir)
                picked
            }
            onSaving()
            try {
                // Android adds a " (1)" style suffix if two saves pick the same name at once.
                return withContext(Dispatchers.IO) {
                    store.save(output, options.kind, replace, options.folder, source.title)
                }.also { saved = true }
            } catch (e: MediaStoreSaver.ReplacementCleanupException) {
                throw e
            } catch (e: IOException) {
                throw DownloadStepFailure(FailedStep.SAVE, emptyList(), e)
            }
        } finally {
            if (saved || id !in pausing && !lostWifi(id)) {
                withContext(NonCancellable + Dispatchers.IO) { workDir.deleteRecursively() }
                Log.i(TAG, "work folder removed: ${workDir.name}")
            }
        }
    }

    /** What yt-dlp wrote about the video, or null. It only fills in the queue entry, so nothing depends on it. */
    private fun readDetails(file: File, otherSite: Boolean): PreviewDetails? = try {
        file.takeIf { it.isFile }?.readText()?.lineSequence()?.firstOrNull()
            ?.let { if (otherSite) LinkPreviews.fromSite(it, TestHooks.previewBase) else LinkPreviews.fromYtDlp(it) }
    } catch (e: IOException) {
        Log.w(TAG, "could not read the video's details", e)
        null
    } catch (e: JSONException) {
        Log.w(TAG, "could not read the video's details: ${e.forLog()}")
        null
    }

    /**
     * Writes the user's title, artist, and album, the playlist grouping tag, and, for audio, the
     * thumbnail as cover art. A copy being replaced keeps its playlists. Each part is optional, so a
     * missing thumbnail or a failed tag step still saves the download. [pictures] is where another site may have the thumbnail.
     */
    private fun addTags(file: File, source: DownloadSource, pictures: List<String>, replace: List<MediaStoreSaver.Saved>,
                        options: DownloadOptions, work: File) {
        val tagger = TagWriter(app)
        val previous = replace.map { tagger.savedGrouping(it.uri, file.extension, work) }
        val grouping = PlaylistGrouping.combined(previous + PlaylistGrouping.tagFor(membership(source, options)))
        val edits = TagEdits(source.title, source.artist, source.album, grouping)
        val cover = if (options.kind == MediaKind.AUDIO) fetchCover(source.url, pictures, work) else null
        tagger.tagDownload(file, edits, cover, work)
    }

    /**
     * The video's thumbnail as a file for cover art, or null when it can't be loaded. For another site than YouTube it is the
     * first of [pictures] that works.
     */
    private fun fetchCover(url: String, pictures: List<String>, work: File, connectMs: Int = 10_000, readMs: Int = 15_000): File? {
        val videoId = LinkParser.videoId(url)
        val bytes = if (videoId != null) coverBytes(LinkPreviews.thumbnailUrl(videoId, TestHooks.previewBase), connectMs, readMs)
            else pictures.firstNotNullOfOrNull { address -> coverBytes(address, connectMs, readMs)?.let(RemoteThumbnails::asCover) }
        return try {
            bytes?.let { File(work, "cover.jpg").apply { writeBytes(it) } }
        } catch (e: IOException) {
            Log.w(TAG, "could not write the cover art", e)
            null
        }
    }

    private fun coverBytes(address: String, connectMs: Int, readMs: Int): ByteArray? {
        return try {
            RemoteThumbnails.fetch(address, connectMs, readMs)
        } catch (e: SocketTimeoutException) {
            Log.w(TAG, "no cover art: the server took too long")
            null
        } catch (e: InterruptedIOException) {
            // Cancel arrived while the image was loading. It must stop the download, not just the cover.
            throw InterruptedException(e.message)
        } catch (e: IOException) {
            Log.w(TAG, ErrorMessages.redact("no cover art: ${e.message}"))
            null
        }
    }

    private fun membership(source: DownloadSource, options: DownloadOptions): PlaylistMembership? {
        val name = options.playlistTitle ?: return null
        val position = source.position ?: return null
        return PlaylistMembership(name, position)
    }

    /**
     * Adds a playlist to the grouping tag of a file that was already saved, but not while the file is being
     * converted. Returns whether the playlist is in the tag now. Failures only log.
     */
    private suspend fun addPlaylistTo(file: MediaStoreSaver.Saved, membership: PlaylistMembership): Boolean =
        videoLocks.getOrPut(file.uri) { Mutex() }.withLock {
            val work = File(app.cacheDir, "tags/${UUID.randomUUID()}")
            try {
                val result = YtDlpRuntime.use(app, "tags") {
                    YtDlpRuntime.initFfmpeg(app)
                    work.mkdirs()
                    TagWriter(app).addPlaylist(file, membership, work)
                }
                Log.i(TAG, "playlist tag for an existing file: $result")
                result == TagWriter.Result.UPDATED || result == TagWriter.Result.UNCHANGED
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "could not add the playlist to an existing file", e)
                false
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { work.deleteRecursively() }
            }
        }

    private fun onProgress(id: String, progress: Float, etaSeconds: Long, line: String) {
        val processing = line.startsWith("[Merger]") || line.startsWith("[ExtractAudio]") ||
            line.startsWith("[Metadata]") || line.startsWith("[FixupM4a]")
        updateDownload(id) {
            when {
                it.phase == Phase.Cancelling || it.phase == Phase.Waiting || it.finished -> it
                processing -> it.copy(phase = Phase.Processing, progress = -1f)
                EntryDetails.receivedSize(line) != null -> it.copy(phase = Phase.Downloading, progress = -1f, transfer = Transfer.of(line, etaSeconds))
                progress >= 0f -> it.copy(phase = Phase.Downloading, progress = progress, transfer = Transfer.of(line, etaSeconds))
                else -> it
            }
        }
    }

    private fun updateDownload(id: String, change: (DownloadItem) -> DownloadItem) = change { items ->
        items.map { item ->
            if (item.id != id) return@map item
            val next = change(item)
            if (next.finished && !item.finished) next.copy(finishedAt = System.currentTimeMillis(), onWifi = false) else next
        }
    }

    companion object {
        private const val TAG = "TanukiDownloader"
        /**
         * When a file whose size the server doesn't tell counts as an endless stream, such as a radio station. yt-dlp
         * only recognizes live streams that say so.
         */
        const val MAX_UNKNOWN_BYTES = 2L shl 30
        private const val MAX_UNKNOWN_MS = 3L * 60 * 60 * 1000
        private val leftoversChecked = AtomicBoolean()
        private var instance: Downloads? = null

        /** The app's only queue. Call from the main thread. */
        fun get(context: Context): Downloads =
            instance ?: Downloads(context.applicationContext as Application).also { instance = it }

        /**
         * For device tests, which run many cases in one process: ends the queue like a stop of the app would, so
         * the next [get] reads the saved history again.
         */
        internal suspend fun forget() = withContext(Dispatchers.Main) {
            val old = instance ?: return@withContext
            instance = null
            old.wifi.close()
            old.scope.coroutineContext.job.cancelAndJoin()
        }
    }
}
