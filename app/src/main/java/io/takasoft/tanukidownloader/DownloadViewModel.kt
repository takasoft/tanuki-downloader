package io.takasoft.tanukidownloader

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.IOException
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
    /** What the settings say about the chosen folders. */
    val folderNotes: Map<MediaKind, FolderNote> = emptyMap(),
    val overwrite: Boolean = false,
    val error: Message? = null,
    /** yt-dlp's own error line behind [error], shown on request for troubleshooting. */
    val errorDetail: String? = null,
    /** Result of the last multi-link batch, including every skipped link and why. */
    val notice: BatchResult? = null,
    val loadingPlaylist: Boolean = false,
    /** The open playlist page. */
    val playlist: PlaylistSelection? = null,
    /** The single video a pasted or shared link points to, shown before anything downloads. */
    val preview: LinkPreview? = null,
    /** In the order they were added, which is also the order they start. The screen shows newest first. */
    val downloads: List<DownloadItem> = emptyList(),
    val parallelDownloads: Int = DownloadViewModel.DEFAULT_PARALLEL,
    /** Whether a single video shared from another app opens a preview. Off: [queueLinks] says what it does. */
    val previewShared: Boolean = DownloadViewModel.DEFAULT_PREVIEW_SHARED,
    /** Whether a single video pasted into the link box opens a preview. Off: [queueLinks] says what it does. */
    val previewPasted: Boolean = DownloadViewModel.DEFAULT_PREVIEW_PASTED,
    /** Whether a single video picked with "Use this link" in the app's search opens a preview. Off: [queueLinks] says what it does. */
    val previewSearch: Boolean = DownloadViewModel.DEFAULT_PREVIEW_SEARCH,
    /** What links do that open no preview: only wait in the queue, or start downloading at once. A tapped button does what it says. */
    val queueLinks: Boolean = DownloadViewModel.DEFAULT_QUEUE_LINKS,
    /** Whether waiting downloads start when the phone is on Wi-Fi. */
    val startOnWifi: Boolean = DownloadViewModel.DEFAULT_START_ON_WIFI,
    /** What the phone is connected to, so a waiting download can say why it doesn't start. */
    val connection: Connection = Connection(),
    /** Where the link in the box came from. Its download keeps this, with or without a preview. */
    val linkSource: LinkSource = LinkSource.PASTED,
    /** A link that just joined the queue, until the screen has shown it. */
    val queueEvent: QueueEvent? = null,
    /** Whether the settings page is open. It covers everything else, also a playlist's page. */
    val settingsOpen: Boolean = false,
    /** What "Update yt-dlp now" is doing or did, until the settings page is closed. */
    val ytDlpUpdate: YtDlpUpdate? = null,
    /** The page about the app's versions that is open. It covers everything else, also the settings. */
    val versionPage: VersionPage? = null,
)

/** [UPDATE] offers a new version, [NEWS] shows once what an update brought, and [HISTORY] has the notes of recent versions. */
enum class VersionPage { UPDATE, NEWS, HISTORY }

enum class YtDlpUpdate { RUNNING, UPDATED, UP_TO_DATE, FAILED }

/**
 * Where a queue entry came from, which the queue shows. Each kind of link has its own preview setting.
 * [CONVERTED] is a song made from a saved video, without downloading. Saved by name in the history.
 */
enum class LinkSource { SHARED, PASTED, SEARCH, CONVERTED }

/**
 * Tells the screen which queue entry a link led to. [alreadyQueued] means the same video was already
 * waiting or downloading in that format, so [itemId] is that earlier entry and nothing new was added.
 */
data class QueueEvent(val itemId: String, val source: LinkSource, val alreadyQueued: Boolean = false, val change: QueueChange = QueueChange.QUEUED)

/** What a [QueueEvent] did: queued a download, only added it, or started one that was waiting. */
enum class QueueChange { QUEUED, ADDED, STARTED }

data class DownloadItem(
    val id: String,
    val url: String,
    val kind: MediaKind,
    val itemCount: Int,
    val videoQuality: VideoQuality = VideoQuality.AUTO,
    val phase: Phase = Phase.Queued,
    val progress: Float = -1f,
    /** What the entry says beyond its phase. */
    val note: Note? = null,
    /** While a single video downloads. It is not saved. */
    val transfer: Transfer? = null,
    /** How many of a playlist's videos download right now. It is not saved. */
    val running: Int = 0,
    val problem: Problem? = null,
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
    /** Where another site has the video's picture. It is not saved, because such addresses can be private. */
    val pictureUrl: String? = null,
    /** Wi-Fi started this download, so it only goes on while there is Wi-Fi. */
    val onWifi: Boolean = false,
    /** The indexes of a playlist's videos that are done, so an item that went back to waiting skips them. */
    val doneSources: Set<Int> = emptySet(),
    /** How many of [DownloadRequest.named] have the playlist's name now, and how many couldn't get it. */
    val namedCount: Int = 0,
    val unnamedCount: Int = 0,
    /** Why the file, or some of a playlist's, went to the default folder instead of the chosen one. */
    val folderProblem: FolderProblem? = null,
) {
    val finished: Boolean get() = phase == Phase.Done || phase == Phase.Failed || phase == Phase.Cancelled ||
        phase == Phase.Interrupted
    val canCancel: Boolean get() = !finished && phase != Phase.Saving && phase != Phase.Cancelling && phase != Phase.Waiting
    /** Queued and waiting items leave the queue at once; finished ones are dismissed from the list. */
    val canRemove: Boolean get() = finished || phase == Phase.Queued || phase == Phase.Waiting
    /** Whether Wi-Fi started this item and it isn't done. */
    val runsOnWifi: Boolean get() = onWifi && !finished && phase != Phase.Waiting
    val canRetry: Boolean get() = request != null &&
        (phase == Phase.Failed || phase == Phase.Cancelled || phase == Phase.Interrupted)
    /** Whether this is a finished video, or a playlist with at least one, that can also be saved as audio. */
    val canConvert: Boolean get() = kind == MediaKind.VIDEO && finished && request != null &&
        if (itemCount > 1) savedCount + skippedCount > 0 else saved != null && !fileMissing
    /** The file whose own picture stands for this entry, if it is still on the phone. */
    val thumbnailFile: Uri? get() = if (itemCount > 1) coverFile else saved?.uri?.takeUnless { fileMissing } ?: coverFile
    /** What is shown without a file: the ID of a YouTube video, for a playlist its first one, or [pictureUrl]. */
    val webPicture: String? get() =
        LinkParser.videoId(request?.let { it.sources + it.named }?.firstOrNull()?.url ?: url) ?: pictureUrl
}

/**
 * [Waiting] items were added without starting. They wait for Start or for Wi-Fi, also after a restart. [Queued] ones
 * start by themselves as soon as other downloads are done. [Interrupted] items were queued or running when the app
 * last closed, and are never restarted by themselves.
 */
enum class Phase { Waiting, Queued, Preparing, Downloading, Processing, Saving, Cancelling, Done, Failed, Cancelled, Interrupted }

/**
 * What an entry says beyond its phase and counts. [EntryDetails.status] makes the sentence. The history keeps the
 * names, so don't rename one.
 */
enum class Note {
    /** The songs that were saved already get the playlist's name. Only while the entry runs. */
    NAMING,
    /** The file was there already. */
    EXISTING,
    /** Another entry was downloading the same video. */
    DUPLICATE,
    /** Every video of a playlist was tried, and the counts say how that went. */
    COUNTED,
    /** The new file is saved, but an old one is still there too. */
    REPLACED,
}

/** How a single download goes. [bytes] is the whole size, if known, and [estimated] when yt-dlp only guesses it. */
data class Transfer(val bytes: Long?, val estimated: Boolean, val secondsLeft: Long, /** Only without a known size. */ val received: Long? = null) {
    companion object {
        /** From a progress [line] of yt-dlp. */
        fun of(line: String, secondsLeft: Long): Transfer {
            val size = EntryDetails.totalSize(line)
            return Transfer(size?.first, size?.second == true, secondsLeft, EntryDetails.receivedSize(line))
        }
    }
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
    val folder: SaveFolder,
    /** Set for items of a playlist download. It goes into each file's grouping tag, never the album. */
    val playlistTitle: String? = null,
)

/**
 * The videos of one queue item and how to save them. [named] are a playlist's other videos, which are saved
 * already. They only get the playlist's name, and [sources] is empty when there is nothing else to do.
 */
data class DownloadRequest(val sources: List<DownloadSource>, val options: DownloadOptions, val named: List<DownloadSource> = emptyList())

/**
 * What the screen shows and what the user chooses on it. The downloads themselves are in [Downloads], which this
 * passes on as part of [state].
 *
 * An open playlist or settings page is kept in [handle] instead, because it only matters until the user is done with
 * it. Android brings it back after stopping the app in the background, but not after the user closes it.
 */
class DownloadViewModel @JvmOverloads constructor(app: Application, private val handle: SavedStateHandle = SavedStateHandle()) :
    AndroidViewModel(app) {
    private val preferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val queue = Downloads.get(app)
    private val _state = MutableStateFlow(UiState(
        kind = preferences.getString(PREFERRED_KIND, null)?.let { saved ->
            MediaKind.entries.firstOrNull { it.name == saved }
        } ?: MediaKind.VIDEO,
        videoQuality = preferences.getString(PREFERRED_VIDEO_QUALITY, null)?.let { saved ->
            VideoQuality.entries.firstOrNull { it.name == saved }
        } ?: VideoQuality.AUTO,
        folders = SaveFolders.read { preferences.getString(it, null) },
        downloads = queue.items.value,
        parallelDownloads = parallelDownloads(preferences),
        previewShared = preferences.getBoolean(PREVIEW_SHARED, DEFAULT_PREVIEW_SHARED),
        previewPasted = preferences.getBoolean(PREVIEW_PASTED, DEFAULT_PREVIEW_PASTED),
        previewSearch = preferences.getBoolean(PREVIEW_SEARCH, DEFAULT_PREVIEW_SEARCH),
        queueLinks = preferences.getBoolean(QUEUE_LINKS, DEFAULT_QUEUE_LINKS),
        startOnWifi = queue.wifi.enabled,
        connection = queue.wifi.connection.value,
        settingsOpen = handle[SETTINGS_PAGE] ?: false,
        versionPage = handle.get<String>(VERSION_PAGE)?.let { saved -> VersionPage.entries.firstOrNull { it.name == saved } },
    ))
    val state = _state.asStateFlow()
    private val store = SavedFiles(app)
    private val chosenFolders = ChosenFolders(app)
    private var previewJob: Job? = null
    private var linkPreviewJob: Job? = null
    /** Always takes the newest queue, so changes from several threads can't put an older one back. */
    private val showQueue: () -> Unit = { _state.update { it.copy(downloads = queue.items.value) } }

    /** Completes once the saved history is in [state], which tests use to wait for it. */
    internal val historyLoaded get() = queue.historyLoaded
    /** Completes once restored items' files have been looked up and marked when missing. */
    internal val savedFilesChecked get() = queue.savedFilesChecked

    init {
        queue.watchers += showQueue
        showQueue()
        handle.get<Bundle>(PLAYLIST_PAGE)?.getByteArray(PLAYLIST_PAGE)?.let(SavedPlaylistPage::decode)?.let { page ->
            _state.update { it.copy(url = page.url, linkSource = page.source, overwrite = page.overwrite, playlist = page.playlist) }
        }
        handle.setSavedStateProvider(PLAYLIST_PAGE) {
            val state = _state.value
            Bundle().apply {
                state.playlist?.let { putByteArray(PLAYLIST_PAGE, SavedPlaylistPage(state.url, state.linkSource, state.overwrite, it).encode()) }
            }
        }
        viewModelScope.launch { queue.wifi.connection.collect { connection -> _state.update { it.copy(connection = connection) } } }
        // A download that couldn't use the chosen folder found out that something is wrong with it.
        viewModelScope.launch {
            _state.map { state -> state.downloads.count { it.folderProblem != null } }.distinctUntilChanged().collect { checkFolders() }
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
    }

    override fun onCleared() {
        queue.watchers -= showQueue
    }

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
        return if (link.isPlaylist) null else LinkParser.itemId(link.url)
    }

    /**
     * Keyboard edits. A whole link pasted at once is handled right away: a video opens its preview, or does what
     * the "New links" setting says when the "Pasted or typed" preview setting is off, and so do several links. A
     * playlist opens its review. Typing never does anything by itself, and neither does text the keyboard is still
     * [composing], such as romaji on its way to kana. [before] is the box as the edit found it.
     */
    internal fun editUrl(text: String, composing: Boolean = false, before: LinkInput.Before = LinkInput.Before()) {
        val old = _state.value.url
        setUrl(text)
        if (!composing && LinkInput.pastedLink(old, text, before)) openLink(_state.value.previewPasted, wait = _state.value.queueLinks)
    }

    /**
     * A link picked with "Use this link" in the app's own YouTube search tab. It follows its own
     * preview setting and otherwise behaves like a share: a video downloads or waits in the queue, or opens
     * its preview when the setting is on, and a playlist or Mix always opens its review.
     */
    fun useLink(url: String) {
        closePages()
        openExternal(url, LinkSource.SEARCH, _state.value.previewSearch)
    }

    fun openSettings() {
        handle[SETTINGS_PAGE] = true
        _state.update { it.copy(settingsOpen = true, folderNotes = it.folderNotes.filterValues { note -> note != FolderNote.REFUSED }) }
        checkFolders()
    }

    fun openVersionPage(page: VersionPage) {
        handle[VERSION_PAGE] = page.name
        _state.update { it.copy(versionPage = page) }
    }

    /** A check that the user started in the settings found a version. Nothing opens if they have left the settings since. */
    fun showUpdate() {
        val state = _state.value
        if (state.settingsOpen && state.versionPage == null) openVersionPage(VersionPage.UPDATE)
    }

    fun closeVersionPage() {
        handle[VERSION_PAGE] = null
        _state.update { it.copy(versionPage = null) }
    }

    /** For a link from another app or a tap on the notification, so what it does is on screen. */
    fun closePages() {
        broughtHere = true
        closeVersionPage()
        closeSettings()
    }

    /** Whether something else than the launcher opened the app this time, such as a shared link. */
    private var broughtHere = false

    /** The screen was closed, and not only rebuilt. */
    fun screenClosed() {
        broughtHere = false
    }

    /** Shows what an update brought, unless that would cover something the user is doing. Returns whether it does. */
    fun showNews(): Boolean {
        val state = _state.value
        if (broughtHere || state.versionPage != null || state.settingsOpen || state.playlist != null || state.loadingPlaylist ||
            state.preview != null || state.url.isNotBlank()) return false
        openVersionPage(VersionPage.NEWS)
        return true
    }

    fun closeSettings() {
        handle[SETTINGS_PAGE] = false
        _state.update { it.copy(settingsOpen = false, ytDlpUpdate = it.ytDlpUpdate.takeIf { update -> update == YtDlpUpdate.RUNNING }) }
    }

    /** The same check the daily background job makes, run now. */
    fun updateYtDlp() {
        if (_state.value.ytDlpUpdate == YtDlpUpdate.RUNNING) return
        _state.update { it.copy(ytDlpUpdate = YtDlpUpdate.RUNNING) }
        viewModelScope.launch {
            val result = try {
                if (YtDlpRuntime.update(getApplication()) == YoutubeDL.UpdateStatus.DONE) YtDlpUpdate.UPDATED else YtDlpUpdate.UP_TO_DATE
            } catch (e: YoutubeDLException) {
                Log.w(TAG, "manual yt-dlp update failed", e)
                YtDlpUpdate.FAILED
            }
            _state.update { it.copy(ytDlpUpdate = result) }
        }
    }

    fun setParallelDownloads(count: Int) {
        val value = count.coerceIn(PARALLEL_RANGE)
        preferences.edit().putInt(PARALLEL_DOWNLOADS, value).apply()
        queue.setParallelDownloads(value)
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

    fun setQueueLinks(enabled: Boolean) {
        preferences.edit().putBoolean(QUEUE_LINKS, enabled).apply()
        _state.update { it.copy(queueLinks = enabled) }
    }

    fun setStartOnWifi(enabled: Boolean) {
        queue.wifi.enabled = enabled
        _state.update { it.copy(startOnWifi = enabled) }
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

    fun setOverwrite(overwrite: Boolean) =
        _state.update { it.copy(overwrite = overwrite, playlist = it.playlist?.copy(overwrite = overwrite)) }

    fun setTitle(title: String) = _state.update { it.copy(title = title, error = null) }

    fun setArtist(artist: String) = _state.update { it.copy(artist = artist) }

    fun setAlbum(album: String) = _state.update { it.copy(album = album) }

    /** A folder from Android's picker. It is used from now on, unless the app can't save there. */
    fun chooseFolder(kind: MediaKind, tree: Uri) {
        viewModelScope.launch {
            val folder = withContext(Dispatchers.IO) { chosenFolders.choose(tree, kind) }
            if (folder == null) _state.update { it.copy(folderNotes = it.folderNotes + (kind to FolderNote.REFUSED)) }
            else setFolder(kind, folder)
        }
    }

    fun useDefaultFolder(kind: MediaKind) = setFolder(kind, SaveFolders.default(kind))

    internal fun setFolder(kind: MediaKind, folder: SaveFolder) {
        preferences.edit().apply { SaveFolders.values(kind, folder).forEach { (name, value) -> if (value == null) remove(name) else putString(name, value) } }.apply()
        _state.update { it.copy(folders = it.folders.with(kind, folder), folderNotes = it.folderNotes - kind) }
        checkFolders()
    }

    /** Looks at the chosen folders again. An SD card can come and go at any time, and Android can take the access away. */
    fun checkFolders() {
        viewModelScope.launch {
            val folders = _state.value.folders
            val notes = withContext(Dispatchers.IO) { MediaKind.entries.associateWith { chosenFolders.note(folders.of(it)) } }
            _state.update { state ->
                state.copy(folderNotes = MediaKind.entries.mapNotNull { kind ->
                    // A folder that was chosen meanwhile gets its own look.
                    val note = if (state.folderNotes[kind] == FolderNote.REFUSED || state.folders.of(kind) != folders.of(kind)) state.folderNotes[kind] else notes[kind]
                    note?.let { kind to it }
                }.toMap())
            }
        }
        queue.checkFolders()
    }

    /**
     * Text shared from another app, such as a browser page or the YouTube app's Share button. One
     * video downloads or waits in the queue, as the "New links" setting says, or opens its preview when the
     * "Shared from other apps" preview setting is on. One
     * playlist or Mix always opens its review, because a Mix can go on without end. Several links
     * only fill the box, so the user can check them before "Download all in order".
     */
    fun receiveShared(text: String?) {
        if (text.isNullOrBlank()) return
        closePages()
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
                _state.update { it.copy(error = SharedPageProblem(result.reason)) }
            }
        }
    }

    /**
     * The main button and the keyboard's Go key. One video opens its preview, or
     * downloads at once when the "Pasted or typed" preview setting is off. A playlist opens its review, and several
     * links queue in order. A video whose preview is open waits for its Download button.
     */
    fun start() = openLink(preview = _state.value.previewPasted)

    /**
     * A single link from outside the link box: a share, or "Use this link" in the app's search. With
     * [preview] off, a video goes straight to the queue and a playlist or Mix still opens its review. With it on,
     * the link goes into the box and opens its preview.
     */
    private fun openExternal(url: String, source: LinkSource, preview: Boolean) {
        val playlist = (LinkParser.parse(url) as? LinkResult.Valid)?.isPlaylist == true
        if (!playlist && !preview) {
            queueDirect(url, source)
        } else {
            setUrl(url)
            _state.update { it.copy(linkSource = source) }
            openLink(preview = true)
        }
    }

    /** With [wait], what would start downloading is only added to the queue. */
    private fun openLink(preview: Boolean, wait: Boolean = false) {
        val current = _state.value
        if (DownloadBatch.isBatch(current.url)) {
            startBatch(current, wait)
            return
        }
        when (val link = LinkParser.parse(current.url)) {
            is LinkResult.Invalid -> _state.update { it.copy(error = link.reason) }
            is LinkResult.Valid -> when {
                // A second paste of the same playlist must not reload a review that is already open.
                link.isPlaylist -> if (current.playlist == null) loadPlaylist(link.url)
                preview -> openPreview(link.url)
                else -> downloadFromBox(link.url, wait = wait)
            }
        }
    }

    /** Shows [url]'s preview. Opening the one that is already showing, for example by sharing it again, does nothing. */
    private fun openPreview(url: String) {
        val id = LinkParser.itemId(url) ?: return
        val site = LinkParser.site(url)
        if (_state.value.preview?.videoId == id) return
        linkPreviewJob?.cancel()
        val base = TestHooks.previewBase
        _state.update {
            it.copy(error = null, errorDetail = null, notice = null,
                preview = LinkPreview(url, id, thumbnailUrl = if (site == null) LinkPreviews.thumbnailUrl(id, base) else null, site = site))
        }
        linkPreviewJob = viewModelScope.launch {
            launch {
                val saved = withContext(Dispatchers.IO) {
                    MediaKind.entries.filter { store.findSaved(it, id).isNotEmpty() }.toSet()
                }
                updatePreview(id) { it.copy(savedKinds = saved) }
            }
            launch {
                // The quick first look, where the site has one. yt-dlp fills in whatever is missing.
                fetchOembed(url, base)?.let { details -> updatePreview(id) { LinkPreviews.merge(it, details, preferNew = false) } }
            }
            try {
                val target = TestHooks.videoSource?.invoke(url) ?: url
                val request = YoutubeDLRequest(target).addCommands(YtDlpOptions.details(otherSite = site != null))
                val json = YtDlpRuntime.use(getApplication(), "preview") { it.execute(request).out }
                val details = withContext(Dispatchers.Default) { if (site == null) LinkPreviews.fromYtDlp(json) else LinkPreviews.fromSite(json, base) }
                updatePreview(id) { LinkPreviews.merge(it, details, preferNew = true).copy(loadingDetails = false, error = details.problem) }
            } catch (e: YoutubeDLException) {
                coroutineContext.ensureActive()
                Log.w(TAG, "could not load video details: ${e.forLog()}")
                val failure = ErrorMessages.describe(e.message, FailedStep.INFO, Problem.UNKNOWN_PREVIEW, link = url)
                previewFailed(id, failure.problem, failure.detail)
            } catch (e: JSONException) {
                coroutineContext.ensureActive()
                Log.w(TAG, "could not read video details: ${e.forLog()}")
                previewFailed(id, Problem.DETAILS_UNREADABLE,
                    ErrorMessages.detail(e.message, errorType = e.javaClass.simpleName))
            }
        }
    }

    private fun updatePreview(id: String, change: (LinkPreview) -> LinkPreview) = _state.update { state ->
        val preview = state.preview?.takeIf { it.videoId == id } ?: return@update state
        state.copy(preview = change(preview))
    }

    private fun previewFailed(id: String, problem: Problem, detail: String?) =
        updatePreview(id) { it.copy(loadingDetails = false, error = problem, errorDetail = detail) }

    /** The preview's picture at [url] couldn't be loaded, so another address is tried, and goes along to the queue. */
    fun thumbnailFailed(url: String) = _state.update { it.copy(preview = it.preview?.let { preview -> LinkPreviews.thumbnailFailed(preview, url) }) }

    /** The preview's Download button. It works while details are still loading and after they failed. */
    fun downloadPreview() {
        val preview = _state.value.preview ?: return
        downloadFromBox(preview.url, preview)
    }

    /**
     * "Add to queue", which is next to every Download button. It does the same, except that nothing downloads
     * until the user taps Start or the phone is on Wi-Fi.
     */
    fun addToQueue() {
        val current = _state.value
        val preview = current.preview
        val link = LinkParser.parse(current.url)
        when {
            preview != null -> downloadFromBox(preview.url, preview, wait = true)
            DownloadBatch.isBatch(current.url) -> startBatch(current, wait = true)
            link is LinkResult.Valid && !link.isPlaylist -> downloadFromBox(link.url, wait = true)
        }
    }

    fun startWaiting(id: String) = queue.start(id)

    fun startAllWaiting() = queue.startAll()

    /**
     * Queues the box's video with the box's title, overwrite choice, and the saved format, quality, and
     * folder, then clears the box. A video already waiting or downloading in that format is not added
     * again, but one that only waits is started. An open [preview] already knows the title, channel, and length.
     * With [wait], the video is added without starting.
     */
    private fun downloadFromBox(url: String, preview: LinkPreview? = null, wait: Boolean = false) {
        val current = _state.value
        val queued = queuedItem(current, url)
        val title = current.title.trim().ifEmpty { null }
        val error = title?.let(DownloadNames::titleError)
        when {
            queued != null -> {
                linkPreviewJob?.cancel()
                _state.update {
                    it.copy(url = "", linkSource = LinkSource.PASTED, title = "", artist = "", album = "", error = null, preview = null,
                        notice = null, queueEvent = joinQueued(queued, current.linkSource, wait))
                }
            }
            error != null -> _state.update { it.copy(error = error) }
            else -> enqueue(url, listOf(DownloadSource(url, title, current.artist.trim().ifEmpty { null },
                current.album.trim().ifEmpty { null })), options(current),
                PreviewDetails(preview?.title, preview?.channel, preview?.thumbnailUrl?.takeIf { preview.site != null },
                    preview?.durationSeconds), wait)
        }
    }

    /** What a link does whose video is in the queue already. Downloading one that only waits starts it. */
    private fun joinQueued(item: DownloadItem, source: LinkSource, wait: Boolean = false): QueueEvent {
        if (wait || item.phase != Phase.Waiting) return QueueEvent(item.id, source, alreadyQueued = true)
        queue.start(item.id)
        return QueueEvent(item.id, source, change = QueueChange.STARTED)
    }

    /**
     * A shared or search-picked video whose preview setting is off. It goes into the queue at once, without
     * waiting for any details, with the saved format, quality, and folder. The "New links" setting says whether
     * it starts there, and then a video that already waits starts too. Overwrite and the box's custom
     * title belong to whatever link is in the box, so they are never used here, and the box and any open
     * preview are left as they are.
     */
    private fun queueDirect(url: String, source: LinkSource) {
        val current = _state.value
        queuedItem(current, url)?.let { queued ->
            val event = joinQueued(queued, source, current.queueLinks)
            _state.update { it.copy(queueEvent = event) }
            return
        }
        val options = DownloadOptions(current.kind, current.videoQuality, overwrite = false, folder = current.folders.of(current.kind))
        val id = queue.add(url, listOf(DownloadSource(url, null)), options, source, wait = current.queueLinks)
        val change = if (current.queueLinks) QueueChange.ADDED else QueueChange.QUEUED
        _state.update { it.copy(queueEvent = QueueEvent(id, source, change = change)) }
    }

    /** The single-video item for [url]'s video that is waiting or downloading in the current format, if any. */
    private fun queuedItem(current: UiState, url: String): DownloadItem? {
        val id = LinkParser.itemId(url) ?: return null
        return current.downloads.lastOrNull {
            !it.finished && it.kind == current.kind && it.itemCount == 1 && LinkParser.itemId(it.url) == id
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

    /**
     * The playlist page's Download button, or with [wait] its "Add to queue". The songs that are already saved get
     * the playlist's name when the entry starts. With nothing to download there is nothing to wait for.
     */
    fun downloadPlaylistSelection(wait: Boolean = false) {
        val current = _state.value
        val playlist = current.playlist ?: return
        val sources = playlist.selectedIndexed(current.kind).mapNotNull { (index, entry) ->
            entry.url?.let { DownloadSource(it, entry.customTitle, entry.customArtist, entry.customAlbum, index + 1) }
        }
        val named = playlist.namedIndexed(current.kind).mapNotNull { (index, entry) ->
            entry.url?.let { DownloadSource(it, null, position = index + 1) }
        }
        if (sources.isNotEmpty() || named.isNotEmpty()) {
            enqueue(current.url, sources, options(current).copy(playlistTitle = playlist.title), wait = wait && sources.isNotEmpty(), named = named)
        }
    }

    fun cancelPreview() {
        previewJob?.cancel()
        _state.update { it.copy(loadingPlaylist = false) }
    }

    fun cancel(id: String) = queue.cancel(id)

    fun remove(id: String) = queue.remove(id)

    fun clearFinished() = queue.clearFinished()

    fun retry(id: String) = queue.retry(id)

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
        val videoId = LinkParser.itemId(video.url).takeIf { video.itemCount == 1 }
        val running = current.downloads.lastOrNull {
            // A waiting download doesn't stop a conversion, which needs no network.
            !it.finished && it.phase != Phase.Waiting && it.kind == MediaKind.AUDIO && it.itemCount == video.itemCount &&
                if (videoId != null) LinkParser.itemId(it.url) == videoId
                else it.source == LinkSource.CONVERTED && it.url == video.url
        }
        if (running != null) {
            _state.update { it.copy(queueEvent = QueueEvent(running.id, LinkSource.CONVERTED, alreadyQueued = true)) }
            return
        }
        val overwrite = current.overwrite && current.url.isBlank()
        val options = DownloadOptions(MediaKind.AUDIO, VideoQuality.AUTO, overwrite,
            current.folders.audio, request.options.playlistTitle)
        val details = if (video.itemCount > 1) PreviewDetails() else PreviewDetails(EntryDetails.title(video),
            EntryDetails.artist(video), durationSeconds = (video.saved?.durationMs ?: video.durationMs)?.div(1000))
        val queued = queue.add(video.url, request.sources, options, LinkSource.CONVERTED, details, video.thumbnailFile)
        _state.update {
            it.copy(overwrite = it.overwrite && !overwrite, queueEvent = QueueEvent(queued, LinkSource.CONVERTED))
        }
    }

    private fun startBatch(current: UiState, wait: Boolean = false) {
        val queued = current.downloads.filter { !it.finished && it.kind == current.kind && it.itemCount == 1 }
        fun videos(items: List<DownloadItem>) = items.mapNotNull { LinkParser.itemId(it.url) }.toSet()
        val plan = DownloadBatch.plan(current.url, videos(queued),
            if (wait) emptySet() else videos(queued.filter { it.phase == Phase.Waiting }))
        if (plan.urls.isEmpty() && plan.started.isEmpty()) {
            _state.update { it.copy(error = plan.result(wait), notice = null) }
            return
        }
        val options = options(current)
        // The custom title applies to one video only, so a batch keeps each video's own title.
        queued.filter { it.phase == Phase.Waiting && LinkParser.itemId(it.url) in plan.started }.forEach { queue.start(it.id) }
        plan.urls.forEach { url -> queue.add(url, listOf(DownloadSource(url, null)), options, current.linkSource, wait = wait) }
        _state.update {
            it.copy(url = "", linkSource = LinkSource.PASTED, error = null, notice = plan.result(wait), title = "", artist = "", album = "", playlist = null, overwrite = false)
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
                        it.copy(loadingPlaylist = false, error = Problem.PLAYLIST_EMPTY)
                    } else {
                        it.copy(loadingPlaylist = false, playlist = selection.copy(overwrite = it.overwrite))
                    }
                }
            } catch (e: YoutubeDLException) {
                coroutineContext.ensureActive()
                Log.w(TAG, "could not load playlist", e)
                val failure = ErrorMessages.describe(e.message, FailedStep.INFO, Problem.UNKNOWN_PLAYLIST)
                playlistFailed(failure.problem, failure.detail)
            } catch (e: PlaylistUnavailableException) {
                coroutineContext.ensureActive()
                Log.w(TAG, "playlist had no usable items", e)
                playlistFailed(e.problem, null)
            } catch (e: JSONException) {
                coroutineContext.ensureActive()
                Log.w(TAG, "could not read playlist metadata", e)
                playlistFailed(Problem.PLAYLIST_ANSWER,
                    ErrorMessages.detail(e.message, errorType = e.javaClass.simpleName))
            }
        }
    }

    private fun playlistFailed(problem: Problem, detail: String?) =
        _state.update { it.copy(loadingPlaylist = false, error = problem, errorDetail = detail) }

    private fun options(settings: UiState) = DownloadOptions(settings.kind, settings.videoQuality, settings.overwrite,
        settings.folders.of(settings.kind))

    /** Queues the box's job, or with [wait] only adds it, and clears the link box so the next paste starts fresh. */
    private fun enqueue(url: String, sources: List<DownloadSource>, options: DownloadOptions,
                        details: PreviewDetails = PreviewDetails(), wait: Boolean = false, named: List<DownloadSource> = emptyList()) {
        val source = _state.value.linkSource
        val id = queue.add(url, sources, options, source, details, wait = wait, named = named)
        val event = QueueEvent(id, source, change = if (wait) QueueChange.ADDED else QueueChange.QUEUED)
        linkPreviewJob?.cancel()
        _state.update {
            it.copy(url = "", linkSource = LinkSource.PASTED, queueEvent = event, error = null, errorDetail = null, notice = null, title = "", artist = "", album = "", playlist = null,
                overwrite = false, preview = null)
        }
    }

    /**
     * The text for Copy error details, which is always in English. The yt-dlp version is read when asked, so building it never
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

    companion object {
        private const val TAG = "TanukiDownloader"
        private const val PLAYLIST_PAGE = "playlist_page"
        private const val SETTINGS_PAGE = "settings_page"
        private const val VERSION_PAGE = "version_page"
        /** The settings file. Its name is listed in the backup rules, so keep it. */
        internal const val PREFS = "download_settings"
        private const val PREFERRED_KIND = "preferred_media_kind"
        private const val PREFERRED_VIDEO_QUALITY = "preferred_video_quality"
        private const val PARALLEL_DOWNLOADS = "parallel_downloads"
        const val PREVIEW_SHARED = "preview_shared_links"
        const val PREVIEW_PASTED = "preview_pasted_links"
        const val PREVIEW_SEARCH = "preview_search_links"

        /** A share from a browser is quickest when it downloads at once, so it skips the preview by default. */
        const val DEFAULT_PREVIEW_SHARED = false
        const val DEFAULT_PREVIEW_PASTED = true
        /** "Use this link" comes after the user watched the video's page, so it skips the preview by default. */
        const val DEFAULT_PREVIEW_SEARCH = false
        const val QUEUE_LINKS = "queue_links"
        /** Links started at once before this setting was there, so an update changes nothing. */
        const val DEFAULT_QUEUE_LINKS = false
        const val START_ON_WIFI = "start_on_wifi"
        const val DEFAULT_START_ON_WIFI = true
        /** A modest default. Many parallel requests make YouTube throttling and bot checks more likely. */
        const val DEFAULT_PARALLEL = 3
        val PARALLEL_RANGE = 1..4

        internal fun parallelDownloads(preferences: android.content.SharedPreferences) =
            preferences.getInt(PARALLEL_DOWNLOADS, DEFAULT_PARALLEL).coerceIn(PARALLEL_RANGE)

        fun formatEta(seconds: Long): String =
            if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds % 3600 / 60, seconds % 60)
            else "%d:%02d".format(seconds / 60, seconds % 60)
    }
}
