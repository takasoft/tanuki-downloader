package io.takasoft.tanukidownloader

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

data class UiState(
    val url: String = "",
    val kind: MediaKind = MediaKind.VIDEO,
    val videoQuality: VideoQuality = VideoQuality.AUTO,
    val title: String = "",
    /** The link box's optional artist and album tags for the next single video. */
    val artist: String = "",
    val album: String = "",
    val folders: SaveFolders = SaveFolders(),
    val overwrite: Boolean = false,
    val error: String? = null,
    /** yt-dlp's own error line behind [error], shown on request for troubleshooting. */
    val errorDetail: String? = null,
    /** Result of the last multi-link batch, including every skipped link and why. */
    val notice: String? = null,
    val loadingPlaylist: Boolean = false,
    /** The open playlist page. */
    val playlist: PlaylistSelection? = null,
    /** The single video a pasted or shared link points to, shown before anything downloads. */
    val preview: LinkPreview? = null,
    /** In the order they were added, which is also the order they start. The screen shows newest first. */
    val downloads: List<DownloadItem> = emptyList(),
    val parallelDownloads: Int = DownloadViewModel.DEFAULT_PARALLEL,
    /** Whether a single video shared from another app opens a preview. Off: it starts downloading at once. */
    val previewShared: Boolean = DownloadViewModel.DEFAULT_PREVIEW_SHARED,
    /** Whether a single video pasted into the link box opens a preview. Off: it starts downloading at once. */
    val previewPasted: Boolean = DownloadViewModel.DEFAULT_PREVIEW_PASTED,
    /** Whether a single video picked with "Use this link" in the app's search opens a preview. Off: it starts at once. */
    val previewSearch: Boolean = DownloadViewModel.DEFAULT_PREVIEW_SEARCH,
    /** Where the link in the box came from. Its download keeps this, with or without a preview. */
    val linkSource: LinkSource = LinkSource.PASTED,
    /** A link that just joined the queue, until the screen has shown it. */
    val queueEvent: QueueEvent? = null,
)

/**
 * Where a queue entry came from, which the queue shows. Each kind of link has its own preview setting.
 * [CONVERTED] is a song made from a saved video, without downloading. Saved by name in the history.
 */
enum class LinkSource { SHARED, PASTED, SEARCH, CONVERTED }

/**
 * Tells the screen which queue entry a link led to. [alreadyQueued] means the same video was already
 * waiting or downloading in that format, so [itemId] is that earlier entry and nothing new was added.
 */
data class QueueEvent(val itemId: String, val source: LinkSource, val alreadyQueued: Boolean = false)

data class DownloadItem(
    val id: String,
    val url: String,
    val kind: MediaKind,
    val itemCount: Int,
    val videoQuality: VideoQuality = VideoQuality.AUTO,
    val phase: Phase = Phase.Queued,
    val progress: Float = -1f,
    val status: String = "Queued",
    val error: String? = null,
    val errorDetail: String? = null,
    /** The step that was running when the download failed, when it is known. */
    val errorStep: FailedStep? = null,
    val saved: MediaStoreSaver.Saved? = null,
    val savedCount: Int = 0,
    val skippedCount: Int = 0,
    val failedCount: Int = 0,
    /** The custom title of a single video, or the playlist's title. Shown until a file is saved. */
    val title: String? = null,
    /** What was asked for, so a failed, cancelled, or interrupted item can be retried. */
    val request: DownloadRequest? = null,
    /** The saved file was not found when the app started, for example after a restore on a new phone. */
    val fileMissing: Boolean = false,
    /** Epoch milliseconds. */
    val createdAt: Long = 0,
    val finishedAt: Long? = null,
    /** Null for entries saved by the first release, which didn't keep it. */
    val source: LinkSource? = null,
    /** The title and channel of a single video, as the preview or the download itself reported them. */
    val pageTitle: String? = null,
    val channel: String? = null,
    /** A single video's reported length, or the total length of a playlist's saved files. */
    val durationMs: Long? = null,
    /** The total size of a playlist's saved files. A single video's size is in [saved]. */
    val sizeBytes: Long? = null,
    /**
     * The saved file of a playlist's first video, looked up again at each start, or the video that a song
     * is being made from. It is not saved.
     */
    val coverFile: Uri? = null,
) {
    val finished: Boolean get() = phase == Phase.Done || phase == Phase.Failed || phase == Phase.Cancelled ||
        phase == Phase.Interrupted
    val canCancel: Boolean get() = !finished && phase != Phase.Saving && phase != Phase.Cancelling
    /** Waiting items leave the queue at once; finished ones are dismissed from the list. */
    val canRemove: Boolean get() = finished || phase == Phase.Queued
    val canRetry: Boolean get() = request != null &&
        (phase == Phase.Failed || phase == Phase.Cancelled || phase == Phase.Interrupted)
    /** Whether this is a finished video, or a playlist with at least one, that can also be saved as audio. */
    val canConvert: Boolean get() = kind == MediaKind.VIDEO && finished && request != null &&
        if (itemCount > 1) savedCount + skippedCount > 0 else saved != null && !fileMissing
    /** The file whose own picture stands for this entry, if it is still on the phone. */
    val thumbnailFile: Uri? get() = if (itemCount > 1) coverFile else saved?.uri?.takeUnless { fileMissing } ?: coverFile
    /** The video whose YouTube picture is used without a file: a playlist's first one. */
    val thumbnailVideoId: String? get() = runCatching { LinkParser.videoId(request?.sources?.firstOrNull()?.url ?: url) }.getOrNull()
}

/** [Interrupted] items were waiting or running when the app last closed. They are never restarted by themselves. */
enum class Phase { Queued, Preparing, Downloading, Processing, Saving, Cancelling, Done, Failed, Cancelled, Interrupted }

private sealed interface ItemResult {
    data class Saved(val file: MediaStoreSaver.Saved) : ItemResult
    data class Existing(val file: MediaStoreSaver.Saved) : ItemResult
    data object InProgress : ItemResult
}

/**
 * One video to download. [title], [artist], and [album] are the user's own values for the file's tags,
 * or null to keep what yt-dlp finds. [position] is the video's 1-based place in its playlist.
 */
data class DownloadSource(
    val url: String,
    val title: String?,
    val artist: String? = null,
    val album: String? = null,
    val position: Int? = null,
)

data class DownloadOptions(
    val kind: MediaKind,
    val quality: VideoQuality,
    val overwrite: Boolean,
    val relativePath: String,
    /** Set for items of a playlist download. It goes into each file's grouping tag, never the album. */
    val playlistTitle: String? = null,
)

/** The videos of one queue item and how to save them. */
data class DownloadRequest(val sources: List<DownloadSource>, val options: DownloadOptions)

/**
 * The queue survives rotation, but Android may stop the app in the background. The queue and its
 * history are saved in [DownloadHistory.FILE_NAME], so finished items stay listed after restarts,
 * updates, and restores, and work that was cut off comes back as interrupted.
 *
 * An open playlist page is kept in [handle] instead, because it only matters until the user is done with
 * it. Android brings it back after stopping the app in the background, but not after the user closes it.
 */
class DownloadViewModel @JvmOverloads constructor(app: Application, handle: SavedStateHandle = SavedStateHandle()) :
    AndroidViewModel(app) {
    private val preferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(UiState(
        kind = preferences.getString(PREFERRED_KIND, null)?.let { saved ->
            MediaKind.entries.firstOrNull { it.name == saved }
        } ?: MediaKind.VIDEO,
        videoQuality = preferences.getString(PREFERRED_VIDEO_QUALITY, null)?.let { saved ->
            VideoQuality.entries.firstOrNull { it.name == saved }
        } ?: VideoQuality.AUTO,
        folders = SaveFolders.fromPreferences(
            preferences.getString(AUDIO_FOLDER, null),
            preferences.getString(VIDEO_FOLDER, null),
            preferences.getString(VIDEO_ROOT, null),
        ),
        parallelDownloads = preferences.getInt(PARALLEL_DOWNLOADS, DEFAULT_PARALLEL).coerceIn(PARALLEL_RANGE),
        previewShared = preferences.getBoolean(PREVIEW_SHARED, DEFAULT_PREVIEW_SHARED),
        previewPasted = preferences.getBoolean(PREVIEW_PASTED, DEFAULT_PREVIEW_PASTED),
        previewSearch = preferences.getBoolean(PREVIEW_SEARCH, DEFAULT_PREVIEW_SEARCH),
    ))
    val state = _state.asStateFlow()
    private val queue = DownloadQueue(viewModelScope, _state.value.parallelDownloads)
    /** Conversions need no network, so they never wait for a download or take its slot. One at a time keeps the phone cool. */
    private val conversions = DownloadQueue(viewModelScope, 1)
    /** One lock per saved video, so a playlist tag is never written into a video while it is being converted. */
    private val videoLocks = mutableMapOf<Uri, Mutex>()
    private val store = MediaStoreSaver(app)
    private val inFlight = mutableSetOf<Pair<String, MediaKind>>()
    private var previewJob: Job? = null
    private var linkPreviewJob: Job? = null
    private val history = DownloadHistoryStore(File(app.filesDir, DownloadHistory.FILE_NAME))

    /** Completes once the saved history is in [state], which tests use to wait for it. */
    internal val historyLoaded = CompletableDeferred<Unit>()
    /** Completes once restored items' files have been looked up and marked when missing. */
    internal val savedFilesChecked = CompletableDeferred<Unit>()

    init {
        handle.get<Bundle>(PLAYLIST_PAGE)?.getByteArray(PLAYLIST_PAGE)?.let(SavedPlaylistPage::decode)?.let { page ->
            _state.update { it.copy(url = page.url, linkSource = page.source, overwrite = page.overwrite, playlist = page.playlist) }
        }
        handle.setSavedStateProvider(PLAYLIST_PAGE) {
            val state = _state.value
            Bundle().apply {
                state.playlist?.let { putByteArray(PLAYLIST_PAGE, SavedPlaylistPage(state.url, state.linkSource, state.overwrite, it).encode()) }
            }
        }
        // A download can finish while the page is open, so its saved marks follow the queue.
        viewModelScope.launch {
            _state.map { state -> if (state.playlist == null) null else state.downloads.map { it.saved?.uri to it.savedCount } }
                .distinctUntilChanged().collectLatest { files ->
                    if (files == null) return@collectLatest
                    val saved = savedVideos()
                    _state.update { it.copy(playlist = it.playlist?.withSaved(saved)) }
                }
        }
        // The app may have been stopped while it was writing a playlist tag into a saved file.
        viewModelScope.launch(Dispatchers.IO) { SavedFileRewriter(app).recover() }
        // A download that was running when the app was killed left its working folder behind. At the
        // first start in a process no download can be using one yet.
        if (leftoversChecked.compareAndSet(false, true)) {
            val leftovers = listOf("downloads", "tags").flatMap { File(app.cacheDir, it).listFiles().orEmpty().toList() }
            val started = System.currentTimeMillis() / 1000
            viewModelScope.launch(Dispatchers.IO) {
                leftovers.forEach { it.deleteRecursively() }
                try {
                    store.removeUnfinished(before = started)
                } catch (e: RuntimeException) {
                    // For example while shared storage isn't mounted. The next start tries again.
                    Log.w(TAG, "could not remove unfinished files", e)
                }
            }
        }
        viewModelScope.launch {
            val restored = withContext(Dispatchers.IO) { history.read() }.map { it.toItem() }
            // A link shared at launch may already be queued. History is older, so it goes first.
            _state.update { it.copy(downloads = restored + it.downloads) }
            // One writer saves every change in order. Parallel downloads only change the state, and
            // conflation skips states that were replaced before they could be written.
            launch(Dispatchers.IO) {
                _state.map { it.downloads }.distinctUntilChanged(DownloadHistory::samePersisted).conflate()
                    .collect { items ->
                        try {
                            history.write(items.map { it.toRecord() })
                        } catch (e: IOException) {
                            Log.w(TAG, "could not save the download history", e)
                        }
                    }
            }
            historyLoaded.complete(Unit)
            checkSavedFiles(restored)
            savedFilesChecked.complete(Unit)
        }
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
        val playlists = restored.filter { it.itemCount > 1 && it.savedCount + it.skippedCount > 0 }.associateBy { it.id }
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
        _state.update { state ->
            state.copy(downloads = state.downloads.map { item ->
                if (item.id in playlists) return@map withPlaylistFiles(item, byVideo[item.kind].orEmpty())
                val saved = item.saved ?: return@map item
                if (saved !in found) return@map item
                val current = found[saved]
                if (current == null) item.copy(fileMissing = true) else item.copy(saved = current, fileMissing = false)
            })
        }
    }

    /** A restored playlist with its first video's file, and with its totals when the history has none. */
    private fun withPlaylistFiles(item: DownloadItem, files: Map<String, MediaStoreSaver.Saved>): DownloadItem {
        val saved = item.request?.sources.orEmpty().map { source -> LinkParser.videoId(source.url)?.let(files::get) }
        val cover = item.copy(coverFile = item.coverFile ?: saved.firstOrNull()?.uri)
        if (item.durationMs != null || item.sizeBytes != null) return cover
        return saved.filterNotNull().fold(cover, ::withFile)
    }

    /** Adds one saved file to a playlist's total length and size. */
    private fun withFile(item: DownloadItem, file: MediaStoreSaver.Saved) = item.copy(
        durationMs = listOfNotNull(item.durationMs, file.durationMs).takeIf { it.isNotEmpty() }?.sum(),
        sizeBytes = listOfNotNull(item.sizeBytes, file.sizeBytes).takeIf { it.isNotEmpty() }?.sum())

    fun setUrl(url: String) {
        val current = _state.value
        if (url == current.url) return
        cancelPreview()
        // Small edits that still point to the same video, such as an added space, keep its preview open.
        val keep = current.preview?.takeIf { it.videoId == singleVideoId(url) }
        if (keep == null) linkPreviewJob?.cancel()
        // Editing around a shared link, or removing one of several, doesn't make it a pasted one.
        val links = LinkParser.links(url)
        val sameLinks = links.isNotEmpty() && LinkParser.links(current.url).containsAll(links)
        _state.update {
            it.copy(url = url, linkSource = if (keep != null || sameLinks) it.linkSource else LinkSource.PASTED,
                title = "", artist = "", album = "", error = null, errorDetail = null, notice = null, playlist = null,
                overwrite = false, preview = keep)
        }
    }

    private fun singleVideoId(text: String): String? {
        if (DownloadBatch.isBatch(text)) return null
        val link = LinkParser.parse(text) as? LinkResult.Valid ?: return null
        return if (link.isPlaylist) null else LinkParser.videoId(link.url)
    }

    /**
     * Keyboard edits. A whole link pasted at once is handled right away like the main button: a video
     * opens its preview, or downloads when the "Pasted or typed" preview setting is off, and a playlist opens its
     * review. Typing never does anything by itself, and neither does text the keyboard is still
     * [composing], such as romaji on its way to kana.
     */
    fun editUrl(text: String, composing: Boolean = false) {
        val before = _state.value.url
        setUrl(text)
        if (!composing && LinkInput.pastedLink(before, text)) start()
    }

    /**
     * A link picked with "Use this link" in the app's own YouTube search tab. It follows its own
     * preview setting and otherwise behaves like a share: a video downloads at once, or opens its
     * preview when the setting is on, and a playlist or Mix always opens its review.
     */
    fun useLink(url: String) = openExternal(url, LinkSource.SEARCH, _state.value.previewSearch)

    fun setParallelDownloads(count: Int) {
        val value = count.coerceIn(PARALLEL_RANGE)
        preferences.edit().putInt(PARALLEL_DOWNLOADS, value).apply()
        queue.slots = value
        _state.update { it.copy(parallelDownloads = value) }
    }

    fun setPreviewShared(enabled: Boolean) {
        preferences.edit().putBoolean(PREVIEW_SHARED, enabled).apply()
        _state.update { it.copy(previewShared = enabled) }
    }

    fun setPreviewPasted(enabled: Boolean) {
        preferences.edit().putBoolean(PREVIEW_PASTED, enabled).apply()
        _state.update { it.copy(previewPasted = enabled) }
    }

    fun setPreviewSearch(enabled: Boolean) {
        preferences.edit().putBoolean(PREVIEW_SEARCH, enabled).apply()
        _state.update { it.copy(previewSearch = enabled) }
    }

    /** The screen has shown [event], so it isn't shown again. */
    fun queueEventShown(event: QueueEvent) = _state.update { if (it.queueEvent == event) it.copy(queueEvent = null) else it }

    fun setKind(kind: MediaKind) {
        preferences.edit().putString(PREFERRED_KIND, kind.name).apply()
        _state.update { it.copy(kind = kind) }
    }

    fun setVideoQuality(quality: VideoQuality) {
        preferences.edit().putString(PREFERRED_VIDEO_QUALITY, quality.name).apply()
        _state.update { it.copy(videoQuality = quality) }
    }

    fun setOverwrite(overwrite: Boolean) = _state.update { it.copy(overwrite = overwrite) }

    fun setTitle(title: String) = _state.update { it.copy(title = title, error = null) }

    fun setArtist(artist: String) = _state.update { it.copy(artist = artist) }

    fun setAlbum(album: String) = _state.update { it.copy(album = album) }

    fun setFolders(folders: SaveFolders) {
        require(folders.valid)
        saveFolders(preferences, folders)
        _state.update { it.copy(folders = folders) }
    }

    /**
     * Text shared from another app, such as a browser page or the YouTube app's Share button. One
     * video starts downloading at once, or opens its preview when the "Shared from other apps" preview setting is on. One
     * playlist or Mix always opens its review, because a Mix can go on without end. Several links
     * only fill the box, so the user can check them before "Download all in order".
     */
    fun receiveShared(text: String?) {
        if (text.isNullOrBlank()) return
        val links = LinkParser.links(text)
        if (links.size > 1) {
            // Keep every link, one per line, so the batch plan can explain rejected ones on Download.
            setUrl(links.joinToString("\n"))
            _state.update { it.copy(linkSource = LinkSource.SHARED) }
            return
        }
        when (val result = LinkParser.parse(text)) {
            is LinkResult.Valid -> openExternal(result.url, LinkSource.SHARED, _state.value.previewShared)
            is LinkResult.Invalid -> {
                setUrl(LinkParser.clean(text).trim())
                _state.update { it.copy(error = "Tanuki Downloader can't open that page. ${result.reason}") }
            }
        }
    }

    /**
     * The main button and the keyboard's Go key, and a pasted link. One video opens its preview, or
     * downloads at once when the "Pasted or typed" preview setting is off. A playlist opens its review, and several
     * links queue in order. A video whose preview is open waits for its Download button.
     */
    fun start() = openLink(preview = _state.value.previewPasted)

    /**
     * A single link from outside the link box: a share, or "Use this link" in the app's search. With
     * [preview] off, a video downloads at once and a playlist or Mix still opens its review. With it on,
     * the link goes into the box and opens its preview.
     */
    private fun openExternal(url: String, source: LinkSource, preview: Boolean) {
        val playlist = (LinkParser.parse(url) as? LinkResult.Valid)?.isPlaylist == true
        if (!playlist && !preview) {
            downloadDirect(url, source)
        } else {
            setUrl(url)
            _state.update { it.copy(linkSource = source) }
            openLink(preview = true)
        }
    }

    private fun openLink(preview: Boolean) {
        val current = _state.value
        if (DownloadBatch.isBatch(current.url)) {
            startBatch(current)
            return
        }
        when (val link = LinkParser.parse(current.url)) {
            is LinkResult.Invalid -> _state.update { it.copy(error = link.reason) }
            is LinkResult.Valid -> when {
                // A second paste of the same playlist must not reload a review that is already open.
                link.isPlaylist -> if (current.playlist == null) loadPlaylist(link.url)
                preview -> openPreview(link.url)
                else -> downloadFromBox(link.url)
            }
        }
    }

    /** Shows [url]'s preview. Opening the one that is already showing, for example by sharing it again, does nothing. */
    private fun openPreview(url: String) {
        val id = LinkParser.videoId(url) ?: return
        if (_state.value.preview?.videoId == id) return
        linkPreviewJob?.cancel()
        val base = TestHooks.previewBase
        _state.update {
            it.copy(error = null, errorDetail = null, notice = null,
                preview = LinkPreview(url, id, thumbnailUrl = LinkPreviews.thumbnailUrl(id, base)))
        }
        linkPreviewJob = viewModelScope.launch {
            launch {
                val saved = withContext(Dispatchers.IO) {
                    MediaKind.entries.filter { store.findSaved(it, id).isNotEmpty() }.toSet()
                }
                updatePreview(id) { it.copy(savedKinds = saved) }
            }
            launch {
                // The quick first look. Without an answer, yt-dlp still fills everything in.
                fetchOembed(url, base)?.let { details -> updatePreview(id) { LinkPreviews.merge(it, details, preferNew = false) } }
            }
            try {
                val target = TestHooks.videoSource?.invoke(url) ?: url
                val request = YoutubeDLRequest(target).apply {
                    addOption("--dump-single-json")
                    addOption("--skip-download")
                    addOption("--no-playlist")
                }
                val json = YtDlpRuntime.use(getApplication(), "preview") { it.execute(request).out }
                val details = withContext(Dispatchers.Default) { LinkPreviews.fromYtDlp(json) }
                updatePreview(id) { LinkPreviews.merge(it, details, preferNew = true).copy(loadingDetails = false) }
            } catch (e: YoutubeDLException) {
                coroutineContext.ensureActive()
                Log.w(TAG, "could not load video details", e)
                val failure = ErrorMessages.describe(e.message, FailedStep.INFO, ErrorMessages.UNKNOWN_PREVIEW)
                previewFailed(id, failure.message, failure.detail)
            } catch (e: JSONException) {
                coroutineContext.ensureActive()
                Log.w(TAG, "could not read video details", e)
                previewFailed(id, "Could not read the video details.",
                    ErrorMessages.detail(e.message, errorType = e.javaClass.simpleName))
            }
        }
    }

    private fun updatePreview(id: String, change: (LinkPreview) -> LinkPreview) = _state.update { state ->
        val preview = state.preview?.takeIf { it.videoId == id } ?: return@update state
        state.copy(preview = change(preview))
    }

    private fun previewFailed(id: String, message: String, detail: String?) =
        updatePreview(id) { it.copy(loadingDetails = false, error = message, errorDetail = detail) }

    /** The preview's Download button. It works while details are still loading and after they failed. */
    fun downloadPreview() {
        val preview = _state.value.preview ?: return
        downloadFromBox(preview.url, preview)
    }

    /**
     * Queues the box's video with the box's title, overwrite choice, and the saved format, quality, and
     * folder, then clears the box. A video already waiting or downloading in that format is not added
     * again. An open [preview] already knows the title, channel, and length.
     */
    private fun downloadFromBox(url: String, preview: LinkPreview? = null) {
        val current = _state.value
        val queued = waitingItem(current, url)
        val title = current.title.trim().ifEmpty { null }
        val error = title?.let(DownloadNames::titleError)
        when {
            queued != null -> {
                linkPreviewJob?.cancel()
                _state.update {
                    it.copy(url = "", linkSource = LinkSource.PASTED, title = "", artist = "", album = "", error = null, preview = null,
                        notice = null, queueEvent = QueueEvent(queued.id, current.linkSource, alreadyQueued = true))
                }
            }
            error != null -> _state.update { it.copy(error = error) }
            else -> enqueue(url, listOf(DownloadSource(url, title, current.artist.trim().ifEmpty { null },
                current.album.trim().ifEmpty { null })), options(current),
                PreviewDetails(preview?.title, preview?.channel, durationSeconds = preview?.durationSeconds))
        }
    }

    /**
     * A shared or search-picked video whose preview setting is off. It is queued at once, without
     * waiting for any details, with the saved format, quality, and folder. Overwrite and the box's custom
     * title belong to whatever link is in the box, so they are never used here, and the box and any open
     * preview are left as they are.
     */
    private fun downloadDirect(url: String, source: LinkSource) {
        val current = _state.value
        waitingItem(current, url)?.let { queued ->
            _state.update { it.copy(queueEvent = QueueEvent(queued.id, source, alreadyQueued = true)) }
            return
        }
        val options = DownloadOptions(current.kind, current.videoQuality, overwrite = false,
            relativePath = current.folders.relativePath(current.kind))
        val id = enqueueItem(url, listOf(DownloadSource(url, null)), options, source)
        _state.update { it.copy(queueEvent = QueueEvent(id, source)) }
    }

    /** The single-video item for [url]'s video that is waiting or downloading in the current format, if any. */
    private fun waitingItem(current: UiState, url: String): DownloadItem? {
        val id = LinkParser.videoId(url) ?: return null
        return current.downloads.lastOrNull {
            !it.finished && it.kind == current.kind && it.itemCount == 1 && LinkParser.videoId(it.url) == id
        }
    }

    /** The preview's Cancel button. Nothing was queued, so it only closes the preview and clears the box. */
    fun dismissLinkPreview() {
        linkPreviewJob?.cancel()
        _state.update {
            it.copy(url = "", linkSource = LinkSource.PASTED, title = "", artist = "", album = "", error = null, errorDetail = null,
                preview = null, overwrite = false)
        }
    }

    private fun updatePlaylist(change: (PlaylistSelection, MediaKind) -> PlaylistSelection) =
        _state.update { state -> state.copy(playlist = state.playlist?.let { change(it, state.kind) }) }

    fun togglePlaylistEntry(index: Int) = updatePlaylist { playlist, kind -> playlist.toggle(index, kind) }

    fun toggleShownPlaylistEntries() = updatePlaylist { playlist, kind -> playlist.toggleShown(kind) }

    fun selectNewPlaylistEntries() = updatePlaylist { playlist, _ -> playlist.newOnly() }

    fun setPlaylistQuery(query: String) = updatePlaylist { playlist, _ -> playlist.copy(query = query) }

    /** This app's saved files by format and video. An unreadable media store only means that nothing is marked as saved. */
    private suspend fun savedVideos(): Map<MediaKind, Map<String, MediaStoreSaver.Saved>> = withContext(Dispatchers.IO) {
        try {
            MediaKind.entries.associateWith(store::byVideoId)
        } catch (e: IOException) {
            Log.w(TAG, "could not look up saved songs", e)
            emptyMap()
        } catch (e: SecurityException) {
            Log.w(TAG, "could not look up saved songs", e)
            emptyMap()
        }
    }

    private fun PlaylistSelection.withSaved(files: Map<MediaKind, Map<String, MediaStoreSaver.Saved>>): PlaylistSelection {
        val listed = entries.mapNotNull { it.videoId }.toSet()
        val own = files.mapValues { (_, byVideo) -> byVideo.filterKeys { it in listed } }
        // Cover art is the video's thumbnail. A video's own picture is any frame, so a song comes first.
        val pictures = own[MediaKind.VIDEO].orEmpty() + own[MediaKind.AUDIO].orEmpty()
        return copy(savedIds = own.mapValues { it.value.keys }, pictures = pictures.mapValues { it.value.uri })
    }

    /**
     * Sets one playlist item's title, artist, and album. A blank field keeps what yt-dlp finds, and so
     * does an unchanged title, so editing only the artist still lets "Artist - Title" names be split.
     */
    fun setPlaylistTags(index: Int, title: String, artist: String, album: String) = _state.update { state ->
        val playlist = state.playlist ?: return@update state
        state.copy(playlist = playlist.copy(entries = playlist.entries.mapIndexed { i, entry ->
            if (i == index) {
                entry.copy(customTitle = title.trim().takeIf { it.isNotEmpty() && it != entry.title },
                    customArtist = artist.trim().ifEmpty { null },
                    customAlbum = album.trim().ifEmpty { null })
            } else entry
        }))
    }

    fun dismissPlaylist() = _state.update { it.copy(playlist = null) }

    fun downloadPlaylistSelection() {
        val current = _state.value
        val playlist = current.playlist ?: return
        val sources = playlist.selectedIndexed(current.kind).mapNotNull { (index, entry) ->
            entry.url?.let { DownloadSource(it, entry.customTitle, entry.customArtist, entry.customAlbum, index + 1) }
        }
        if (sources.isNotEmpty()) {
            enqueue(current.url, sources, options(current).copy(playlistTitle = playlist.title))
        }
    }

    fun cancelPreview() {
        previewJob?.cancel()
        _state.update { it.copy(loadingPlaylist = false) }
    }

    fun cancel(id: String) {
        val item = _state.value.downloads.firstOrNull { it.id == id } ?: return
        if (!item.canCancel) return
        updateDownload(id) { it.copy(phase = Phase.Cancelling, progress = -1f, status = "Cancelling…") }
        queueOf(item).cancel(id)
    }

    private fun queueOf(item: DownloadItem) = if (item.source == LinkSource.CONVERTED) conversions else queue

    /** Removes a waiting or finished item. Running items must be cancelled first. */
    fun remove(id: String) {
        val item = _state.value.downloads.firstOrNull { it.id == id } ?: return
        if (!item.canRemove) return
        if (!item.finished) queueOf(item).cancel(id)
        _state.update { state -> state.copy(downloads = state.downloads.filterNot { it.id == id }) }
    }

    fun clearFinished() = _state.update { it.copy(downloads = DownloadHistory.clearFinished(it.downloads)) }

    /** Queues a failed, cancelled, or interrupted item again as a new item, with the same videos and settings. A conversion converts again. */
    fun retry(id: String) {
        val item = _state.value.downloads.firstOrNull { it.id == id } ?: return
        val request = item.request?.takeIf { item.canRetry } ?: return
        _state.update { state -> state.copy(downloads = state.downloads.filterNot { it.id == id }) }
        enqueueItem(item.url, request.sources, request.options, item.source, if (item.itemCount > 1) PreviewDetails()
            else PreviewDetails(item.pageTitle, item.channel, durationSeconds = item.durationMs?.div(1000)))
    }

    /**
     * Saves a finished video as a song too, as its own queue entry. A playlist entry does this for each of
     * its videos. The videos are only read, never changed.
     *
     * A song that is already saved is kept, as for downloads. "Overwrite existing files" belongs to the
     * link in the box, so it only counts here while the box is empty, and is used up like a download does.
     */
    fun convertToAudio(id: String) {
        val current = _state.value
        val video = current.downloads.firstOrNull { it.id == id }?.takeIf { it.canConvert } ?: return
        val request = video.request ?: return
        val videoId = LinkParser.videoId(video.url).takeIf { video.itemCount == 1 }
        val running = current.downloads.lastOrNull {
            !it.finished && it.kind == MediaKind.AUDIO && it.itemCount == video.itemCount &&
                if (videoId != null) LinkParser.videoId(it.url) == videoId
                else it.source == LinkSource.CONVERTED && it.url == video.url
        }
        if (running != null) {
            _state.update { it.copy(queueEvent = QueueEvent(running.id, LinkSource.CONVERTED, alreadyQueued = true)) }
            return
        }
        val overwrite = current.overwrite && current.url.isBlank()
        val options = DownloadOptions(MediaKind.AUDIO, VideoQuality.AUTO, overwrite,
            current.folders.relativePath(MediaKind.AUDIO), request.options.playlistTitle)
        val details = if (video.itemCount > 1) PreviewDetails() else PreviewDetails(EntryDetails.title(video),
            EntryDetails.artist(video), durationSeconds = (video.saved?.durationMs ?: video.durationMs)?.div(1000))
        val queued = enqueueItem(video.url, request.sources, options, LinkSource.CONVERTED, details, video.thumbnailFile)
        _state.update {
            it.copy(overwrite = it.overwrite && !overwrite, queueEvent = QueueEvent(queued, LinkSource.CONVERTED))
        }
    }

    private fun startBatch(current: UiState) {
        val waiting = current.downloads.filter { !it.finished && it.kind == current.kind && it.itemCount == 1 }
            .mapNotNull { LinkParser.videoId(it.url) }.toSet()
        val plan = DownloadBatch.plan(current.url, waiting)
        if (plan.urls.isEmpty()) {
            _state.update { it.copy(error = plan.summary, notice = null) }
            return
        }
        val options = options(current)
        // The custom title applies to one video only, so a batch keeps each video's own title.
        plan.urls.forEach { url -> enqueueItem(url, listOf(DownloadSource(url, null)), options, current.linkSource) }
        _state.update {
            it.copy(url = "", linkSource = LinkSource.PASTED, error = null, notice = plan.summary, title = "", artist = "", album = "", playlist = null, overwrite = false)
        }
    }

    private fun loadPlaylist(url: String) {
        if (_state.value.loadingPlaylist) return
        _state.update { it.copy(loadingPlaylist = true, error = null, errorDetail = null, playlist = null) }
        previewJob = viewModelScope.launch {
            try {
                val loader = PlaylistLoader { target, limit ->
                    TestHooks.playlistJson?.let { return@PlaylistLoader it(target, limit) }
                    val request = YoutubeDLRequest(target).apply {
                        addOption("--flat-playlist")
                        addOption("--dump-single-json")
                        addOption("--skip-download")
                        if (limit != null) addOption("--playlist-end", limit.toString())
                    }
                    YtDlpRuntime.use(getApplication(), "playlist") { it.execute(request).out }
                }
                val selection = coroutineScope {
                    // Looked up meanwhile, so the page doesn't wait for it and opens with its marks in place.
                    val saved = async { savedVideos() }
                    withContext(Dispatchers.Default) { loader.load(url).withSaved(saved.await()) }
                }
                _state.update {
                    if (selection.entries.all { entry -> entry.url == null }) {
                        it.copy(loadingPlaylist = false, error = "No downloadable items were found in this playlist.")
                    } else {
                        it.copy(loadingPlaylist = false, playlist = selection)
                    }
                }
            } catch (e: YoutubeDLException) {
                coroutineContext.ensureActive()
                Log.w(TAG, "could not load playlist", e)
                val failure = ErrorMessages.describe(e.message, FailedStep.INFO, ErrorMessages.UNKNOWN_PLAYLIST)
                playlistFailed(failure.message, failure.detail)
            } catch (e: PlaylistUnavailableException) {
                coroutineContext.ensureActive()
                Log.w(TAG, "playlist had no usable items", e)
                playlistFailed(e.message.orEmpty(), null)
            } catch (e: JSONException) {
                coroutineContext.ensureActive()
                Log.w(TAG, "could not read playlist metadata", e)
                playlistFailed("Could not read this playlist.",
                    ErrorMessages.detail(e.message, errorType = e.javaClass.simpleName))
            }
        }
    }

    private fun playlistFailed(message: String, detail: String?) =
        _state.update { it.copy(loadingPlaylist = false, error = message, errorDetail = detail) }

    private fun options(settings: UiState) = DownloadOptions(settings.kind, settings.videoQuality, settings.overwrite,
        settings.folders.relativePath(settings.kind))

    /** Queues the box's job and clears the link box so the next paste starts fresh. */
    private fun enqueue(url: String, sources: List<DownloadSource>, options: DownloadOptions,
                        details: PreviewDetails = PreviewDetails()) {
        val source = _state.value.linkSource
        val id = enqueueItem(url, sources, options, source, details)
        linkPreviewJob?.cancel()
        _state.update {
            it.copy(url = "", linkSource = LinkSource.PASTED, queueEvent = QueueEvent(id, source), error = null, errorDetail = null, notice = null, title = "", artist = "", album = "", playlist = null,
                overwrite = false, preview = null)
        }
    }

    /**
     * [details] is what is already known about a single video, so its entry has a name while it waits, and
     * [picture] is a saved file to show for it until then.
     */
    private fun enqueueItem(url: String, sources: List<DownloadSource>, options: DownloadOptions, source: LinkSource?,
                            details: PreviewDetails = PreviewDetails(), picture: Uri? = null): String {
        val item = DownloadItem(UUID.randomUUID().toString(), url, options.kind, sources.size, options.quality,
            title = if (sources.size == 1) sources.single().title else options.playlistTitle,
            request = DownloadRequest(sources, options), createdAt = System.currentTimeMillis(), source = source,
            pageTitle = details.title, channel = details.channel, durationMs = details.durationSeconds?.times(1000),
            coverFile = picture)
        val converting = source == LinkSource.CONVERTED
        _state.update { it.copy(downloads = it.downloads + item) }
        queueOf(item).enqueue(item.id, onCancelled = {
            updateDownload(item.id) {
                it.copy(phase = Phase.Cancelled, progress = -1f,
                    status = if (it.savedCount == 0) "Cancelled" else "Cancelled. Saved ${it.savedCount} of ${sources.size}.")
            }
        }) {
            try {
                when {
                    sources.size > 1 -> savePlaylist(item.id, sources, options, converting)
                    converting -> convertSingle(item.id, sources.single(), options)
                    else -> downloadSingle(item.id, sources.single(), options)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MediaStoreSaver.ReplacementCleanupException) {
                Log.w(TAG, "could not remove previous download", e)
                updateDownload(item.id) {
                    it.copy(phase = Phase.Failed, progress = -1f, saved = e.saved, status = "Saved the new copy.",
                        error = "An old copy could not be removed.")
                }
            } catch (e: Exception) {
                Log.w(TAG, "download failed", e)
                val failure = describeFailure(e)
                updateDownload(item.id) {
                    it.copy(phase = Phase.Failed, progress = -1f, error = failure.message,
                        errorDetail = failure.detail, errorStep = failure.step,
                        status = if (it.savedCount == 0) "Failed" else "Saved ${it.savedCount} of ${sources.size}.")
                }
            }
        }
        return item.id
    }

    private suspend fun downloadSingle(id: String, source: DownloadSource, options: DownloadOptions) {
        val result = queue.withSlot {
            updateDownload(id) { it.copy(phase = Phase.Preparing, progress = -1f, status = "Starting…") }
            downloadOnce(source, options, onProgress = { progress, eta, line -> onProgress(id, progress, eta, line) },
                onDetails = { details ->
                    updateDownload(id) {
                        it.copy(pageTitle = details.title ?: it.pageTitle, channel = details.channel ?: it.channel,
                            durationMs = details.durationSeconds?.times(1000) ?: it.durationMs)
                    }
                },
                onSaving = { onSaving(id) })
        }
        singleDone(id, result, "Already downloaded")
    }

    private suspend fun convertSingle(id: String, source: DownloadSource, options: DownloadOptions) {
        val result = conversions.withSlot {
            updateDownload(id) { it.copy(phase = Phase.Preparing, progress = -1f, status = "Starting…") }
            convertOnce(source, options, onProgress = { progress ->
                updateDownload(id) {
                    if (it.phase == Phase.Cancelling || it.finished) it
                    else it.copy(phase = Phase.Processing, progress = progress, status = "Converting… ${progress.toInt()}%")
                }
            }, onSaving = { onSaving(id) })
        }
        singleDone(id, result, "Already saved as audio")
    }

    private fun onSaving(id: String) =
        updateDownload(id) { it.copy(phase = Phase.Saving, progress = -1f, status = "Saving to your phone…") }

    private fun singleDone(id: String, result: ItemResult, existing: String) {
        updateDownload(id) {
            it.copy(phase = Phase.Done, progress = 100f, status = when (result) {
                is ItemResult.Saved -> SAVED_TO + result.file.location
                is ItemResult.Existing -> existing
                ItemResult.InProgress -> "Already downloading"
            }, saved = when (result) {
                is ItemResult.Saved -> result.file
                is ItemResult.Existing -> result.file
                ItemResult.InProgress -> null
            })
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
    private suspend fun savePlaylist(id: String, sources: List<DownloadSource>, options: DownloadOptions, converting: Boolean) {
        val total = sources.size
        val lane = if (converting) conversions else queue
        val action = if (converting) "Converting" else "Downloading"
        // Percent done for each running video, keyed by playlist position. Progress arrives on yt-dlp's thread.
        val running = ConcurrentHashMap<Int, Float>()
        var firstFailure: Exception? = null
        var blocked = false
        fun refresh() = updateDownload(id) { item ->
            if (item.phase == Phase.Cancelling || item.finished) return@updateDownload item
            val done = item.savedCount + item.skippedCount + item.failedCount
            if (running.isEmpty() && done == 0) return@updateDownload item
            val fraction = (done + running.values.sumOf { it.coerceIn(0f, 100f).toDouble() } / 100) / total
            val active = if (running.size > 1) " ${running.size} at once" else ""
            item.copy(phase = Phase.Downloading, progress = (fraction * 100).toFloat(),
                status = "$action$active · $done of $total done")
        }
        coroutineScope {
                sources.forEachIndexed { index, source ->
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
                                    else downloadOnce(source, options, onProgress = { progress, _, _ -> onProgress(progress) })
                                val file = when (result) {
                                    is ItemResult.Saved -> result.file
                                    is ItemResult.Existing -> result.file
                                    ItemResult.InProgress -> null
                                }
                                updateDownload(id) {
                                    val counted = if (result is ItemResult.Saved) it.copy(savedCount = it.savedCount + 1)
                                        else it.copy(skippedCount = it.skippedCount + 1)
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
                                if (!onlyThisOne) throw e
                                Log.w(TAG, "playlist item ${index + 1} failed", e)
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
        Log.i(TAG, "playlist of $total finished")
        updateDownload(id) {
            val skipped = if (it.skippedCount > 0) " Skipped ${it.skippedCount} already saved or downloading." else ""
            val failed = if (it.failedCount > 0) " ${it.failedCount} failed." else ""
            val failure = firstFailure?.let(::describeFailure)
            it.copy(phase = if (it.savedCount + it.skippedCount == 0) Phase.Failed else Phase.Done,
                progress = 100f, status = "Saved ${it.savedCount} of $total.$skipped$failed",
                error = failure?.message, errorDetail = failure?.detail, errorStep = failure?.step)
        }
    }

    /** The message, details, and step for a failed download. */
    private fun describeFailure(e: Exception): ErrorMessages.Failure {
        if (e is DownloadStepFailure) {
            val cause = e.cause
            return ErrorMessages.describe(cause?.message, e.step, output = e.output,
                errorType = cause?.javaClass?.simpleName)
        }
        if (e is ConversionFailure) return ErrorMessages.Failure(e.message, e.detail ?: e.message, e.step)
        return ErrorMessages.describe(e.message, null, errorType = e.javaClass.simpleName)
    }

    /**
     * The text for Copy error details. The yt-dlp version is read when asked, so building it never
     * slows down the download itself.
     */
    suspend fun errorReport(message: String, detail: String?, link: String?, format: String?, step: FailedStep?,
                            failedAt: Long?): String {
        val app = getApplication<Application>()
        val version = try {
            // The version is a saved preference, so it needs no runtime lock or first-run setup, either
            // of which could hold Copy for many seconds. Leave it out if it isn't ready quickly.
            readWithin(500) { YoutubeDL.getInstance().versionName(app) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "could not read the yt-dlp version", e)
            null
        }
        return ErrorMessages.report(message, detail, link, format, step, BuildConfig.VERSION_NAME, version, failedAt)
    }

    private suspend fun downloadOnce(
        source: DownloadSource,
        options: DownloadOptions,
        onProgress: (Float, Long, String) -> Unit,
        onDetails: (PreviewDetails) -> Unit = {},
        onSaving: () -> Unit = {},
    ): ItemResult {
        val videoId = checkNotNull(LinkParser.videoId(source.url)) { "No video ID for queued item" }
        val key = videoId to options.kind
        // Main-thread only. Parallel jobs never download or replace the same video and format at once.
        if (!inFlight.add(key)) return ItemResult.InProgress
        try {
            val existing = withContext(Dispatchers.IO) { store.findSaved(options.kind, videoId) }
            if (!options.overwrite && existing.isNotEmpty()) {
                val file = existing.first()
                membership(source, options)?.let { playlist ->
                    videoLocks.getOrPut(file.uri) { Mutex() }.withLock { addPlaylistTo(file, playlist) }
                }
                return ItemResult.Existing(file)
            }
            return ItemResult.Saved(downloadItem(source, existing, options, onProgress, onDetails, onSaving))
        } finally {
            inFlight.remove(key)
        }
    }

    /**
     * Makes a song from [source]'s saved video. Files on the phone are all it needs, so it doesn't use
     * yt-dlp and works offline. It counts as downloading the video's audio, so both never run at once.
     */
    private suspend fun convertOnce(source: DownloadSource, options: DownloadOptions, onProgress: (Float) -> Unit,
                                    onSaving: () -> Unit = {}): ItemResult {
        val videoId = checkNotNull(LinkParser.videoId(source.url)) { "No video ID for queued item" }
        val key = videoId to MediaKind.AUDIO
        if (!inFlight.add(key)) return ItemResult.InProgress
        try {
            return convertVideo(videoId, source, options, onProgress, onSaving)
        } finally {
            inFlight.remove(key)
        }
    }

    private suspend fun convertVideo(videoId: String, source: DownloadSource, options: DownloadOptions,
                                     onProgress: (Float) -> Unit, onSaving: () -> Unit): ItemResult {
        val app = getApplication<Application>()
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
                return ItemResult.Saved(withContext(Dispatchers.IO) {
                    store.save(song, MediaKind.AUDIO, existing, options.relativePath, source.title)
                })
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
        val file = _state.value.downloads.lastOrNull {
            it.kind == MediaKind.VIDEO && it.itemCount == 1 && it.saved != null && LinkParser.videoId(it.url) == videoId
        }?.saved ?: return ConversionFailure(ConversionFailure.GONE)
        val notAllowed = withContext(Dispatchers.IO) {
            try {
                getApplication<Application>().contentResolver.openFileDescriptor(file.uri, "r")?.close()
                false
            } catch (e: SecurityException) {
                true
            } catch (e: IOException) {
                false
            }
        }
        return ConversionFailure(if (notAllowed) ConversionFailure.NOT_ALLOWED else ConversionFailure.GONE)
    }

    /**
     * Gives a converted [song] the tags and cover art that an audio download would have. Without a
     * connection, a picture from the video is the cover.
     */
    private fun tagSong(song: File, video: MediaStoreSaver.Saved, facts: AudioConverter.Facts, source: DownloadSource,
                        replace: List<MediaStoreSaver.Saved>, options: DownloadOptions, work: File) {
        val app = getApplication<Application>()
        val tagger = TagWriter(app)
        val previous = replace.map { tagger.savedGrouping(it.uri, "m4a", work) }
        val grouping = PlaylistGrouping.combined(
            previous + facts.tags["grouping"] + PlaylistGrouping.tagFor(membership(source, options)))
        // A short limit, because the picture isn't worth a long wait here when the video has one too.
        val cover = fetchCover(source.url, work, connectMs = 3_000, readMs = 5_000) ?: AudioConverter(app).frame(video, work)
        tagger.tagDownload(song, SongNames.edits(facts.tags, video.displayName, source, grouping), cover, work)
    }

    private suspend fun downloadItem(
        source: DownloadSource,
        replace: List<MediaStoreSaver.Saved>,
        options: DownloadOptions,
        onProgress: (Float, Long, String) -> Unit,
        onDetails: (PreviewDetails) -> Unit,
        onSaving: () -> Unit,
    ): MediaStoreSaver.Saved {
        // A private working folder per video keeps parallel downloads and their FFmpeg steps apart.
        val workDir = File(getApplication<Application>().cacheDir, "downloads/${UUID.randomUUID()}")
        val log = OutputLog()
        try {
            val output = YtDlpRuntime.use(getApplication(), "download") { runtime ->
                YtDlpRuntime.initFfmpeg(getApplication())
                workDir.mkdirs()
                val target = TestHooks.videoSource?.invoke(source.url) ?: source.url
                // The ending keeps it from being taken for the download itself.
                val details = File(workDir, "details.tmp")
                val request = YoutubeDLRequest(target).apply {
                    YtDlpOptions.build(options.kind, workDir, options.quality).forEach { (name, value) ->
                        if (value == null) addOption(name) else addOption(name, value)
                    }
                    addCommands(YtDlpOptions.detailsTo(details))
                }
                var detailsRead = false
                try {
                    runtime.execute(request, workDir.name) { progress, eta, line ->
                        log.add(line)
                        // yt-dlp writes the file whole before it starts to download.
                        if (!detailsRead && progress >= 0f) {
                            detailsRead = true
                            readDetails(details)?.let(onDetails)
                        }
                        onProgress(progress, eta, line)
                    }
                } catch (e: YoutubeDLException) {
                    throw DownloadStepFailure(log.step, log.lines(), e)
                } catch (e: YoutubeDL.CanceledException) {
                    throw DownloadStepFailure(log.step, log.lines(), e)
                }
                val picked = OutputFiles.pickResult(workDir) ?: throw DownloadStepFailure(log.step, log.lines(),
                    YoutubeDLException("yt-dlp finished but produced no file"))
                onProgress(-1f, 0, "[Metadata] Adding tags")
                addTags(picked, source, replace, options, workDir)
                picked
            }
            onSaving()
            try {
                // MediaStore adds a " (1)" style suffix if two saves pick the same name at once.
                return withContext(Dispatchers.IO) {
                    store.save(output, options.kind, replace, options.relativePath, source.title)
                }
            } catch (e: MediaStoreSaver.ReplacementCleanupException) {
                throw e
            } catch (e: IOException) {
                throw DownloadStepFailure(FailedStep.SAVE, emptyList(), e)
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { workDir.deleteRecursively() }
            Log.i(TAG, "work folder removed: ${workDir.name}")
        }
    }

    /** What yt-dlp wrote about the video, or null. It only fills in the queue entry, so nothing depends on it. */
    private fun readDetails(file: File): PreviewDetails? = try {
        file.takeIf { it.isFile }?.readText()?.lineSequence()?.firstOrNull()?.let(LinkPreviews::fromYtDlp)
    } catch (e: IOException) {
        Log.w(TAG, "could not read the video's details", e)
        null
    } catch (e: JSONException) {
        Log.w(TAG, "could not read the video's details", e)
        null
    }

    /**
     * Writes the user's title, artist, and album, the playlist grouping tag, and, for audio, the
     * thumbnail as cover art. A copy being replaced keeps its playlists. Each part is optional, so a
     * missing thumbnail or a failed tag step still saves the download.
     */
    private fun addTags(file: File, source: DownloadSource, replace: List<MediaStoreSaver.Saved>,
                        options: DownloadOptions, work: File) {
        val app = getApplication<Application>()
        val tagger = TagWriter(app)
        val previous = replace.map { tagger.savedGrouping(it.uri, file.extension, work) }
        val grouping = PlaylistGrouping.combined(previous + PlaylistGrouping.tagFor(membership(source, options)))
        val edits = TagEdits(source.title, source.artist, source.album, grouping)
        val cover = if (options.kind == MediaKind.AUDIO) fetchCover(source.url, work) else null
        tagger.tagDownload(file, edits, cover, work)
    }

    /** The video's thumbnail as a file for cover art, or null when it can't be loaded. */
    private fun fetchCover(url: String, work: File, connectMs: Int = 10_000, readMs: Int = 15_000): File? {
        val videoId = LinkParser.videoId(url) ?: return null
        return try {
            val bytes = RemoteThumbnails.fetch(LinkPreviews.thumbnailUrl(videoId, TestHooks.previewBase), connectMs, readMs)
                ?: return null
            File(work, "cover.jpg").apply { writeBytes(bytes) }
        } catch (e: SocketTimeoutException) {
            Log.w(TAG, "no cover art: ${e.message}")
            null
        } catch (e: InterruptedIOException) {
            // Cancel arrived while the image was loading. It must stop the download, not just the cover.
            throw InterruptedException(e.message)
        } catch (e: IOException) {
            Log.w(TAG, "no cover art: ${e.message}")
            null
        }
    }

    private fun membership(source: DownloadSource, options: DownloadOptions): PlaylistMembership? {
        val name = options.playlistTitle ?: return null
        val position = source.position ?: return null
        return PlaylistMembership(name, position)
    }

    /** Adds a playlist to the grouping tag of a file that was already saved. Failures only log. */
    private suspend fun addPlaylistTo(file: MediaStoreSaver.Saved, membership: PlaylistMembership) {
        val app = getApplication<Application>()
        val work = File(app.cacheDir, "tags/${UUID.randomUUID()}")
        try {
            val result = YtDlpRuntime.use(app, "tags") {
                YtDlpRuntime.initFfmpeg(app)
                work.mkdirs()
                TagWriter(app).addPlaylist(file, membership, work)
            }
            Log.i(TAG, "playlist tag for an existing file: $result")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "could not add the playlist to an existing file", e)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { work.deleteRecursively() }
        }
    }

    private fun onProgress(id: String, progress: Float, etaSeconds: Long, line: String) {
        val processing = line.startsWith("[Merger]") || line.startsWith("[ExtractAudio]") ||
            line.startsWith("[Metadata]") || line.startsWith("[FixupM4a]")
        updateDownload(id) {
            when {
                it.phase == Phase.Cancelling || it.finished -> it
                processing -> it.copy(phase = Phase.Processing, progress = -1f, status = "Processing…")
                progress >= 0f -> it.copy(
                    phase = Phase.Downloading,
                    progress = progress,
                    status = "Downloading ${"%.1f".format(progress)}%" + totalSize(line) +
                        if (etaSeconds > 0) " · ${formatEta(etaSeconds)} left" else "",
                )
                else -> it
            }
        }
    }

    /** ` of 5.2 MB`, when yt-dlp reports how large the file is. */
    private fun totalSize(line: String): String {
        val (bytes, estimate) = EntryDetails.totalSize(line) ?: return ""
        return " of ${if (estimate) "about " else ""}${Formatter.formatShortFileSize(getApplication(), bytes)}"
    }

    private fun updateDownload(id: String, change: (DownloadItem) -> DownloadItem) {
        _state.update { state ->
            state.copy(downloads = state.downloads.map { item ->
                if (item.id != id) return@map item
                val next = change(item)
                if (next.finished && !item.finished) next.copy(finishedAt = System.currentTimeMillis()) else next
            })
        }
    }

    companion object {
        private const val TAG = "TanukiDownloader"
        private const val PLAYLIST_PAGE = "playlist_page"
        private val leftoversChecked = AtomicBoolean()
        /** How a saved single video's status starts. */
        internal const val SAVED_TO = "Saved to "
        /** The settings file. Its name is listed in the backup rules, so keep it. */
        internal const val PREFS = "download_settings"
        private const val PREFERRED_KIND = "preferred_media_kind"
        private const val PREFERRED_VIDEO_QUALITY = "preferred_video_quality"
        private const val AUDIO_FOLDER = "audio_folder"
        private const val VIDEO_FOLDER = "video_folder"
        private const val VIDEO_ROOT = "video_root"
        private const val PARALLEL_DOWNLOADS = "parallel_downloads"
        const val PREVIEW_SHARED = "preview_shared_links"
        const val PREVIEW_PASTED = "preview_pasted_links"
        const val PREVIEW_SEARCH = "preview_search_links"

        /** A share from a browser is quickest when it downloads at once, so it skips the preview by default. */
        const val DEFAULT_PREVIEW_SHARED = false
        const val DEFAULT_PREVIEW_PASTED = true
        /** "Use this link" comes after the user watched the video's page, so it skips the preview by default. */
        const val DEFAULT_PREVIEW_SEARCH = false
        /** A modest default. Many parallel requests make YouTube throttling and bot checks more likely. */
        const val DEFAULT_PARALLEL = 3
        val PARALLEL_RANGE = 1..4

        private fun saveFolders(preferences: android.content.SharedPreferences, folders: SaveFolders) {
            preferences.edit().putString(AUDIO_FOLDER, folders.audio).putString(VIDEO_FOLDER, folders.video)
                .putString(VIDEO_ROOT, folders.videoRoot.name).apply()
        }

        fun formatEta(seconds: Long): String =
            if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds % 3600 / 60, seconds % 60)
            else "%d:%02d".format(seconds / 60, seconds % 60)
    }
}
