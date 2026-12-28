package io.takasoft.tanukidownloader

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private const val TAG = "TanukiDownloader"

class MainActivity : ComponentActivity() {
    private val vm: DownloadViewModel by viewModels()
    private val sharedLinkCount = MutableStateFlow(0)
    private var updatingYtDlp by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    val state by vm.state.collectAsStateWithLifecycle()
                    val downloadScroll = rememberLazyListState()
                    LaunchedEffect(Unit) {
                        // YouTube changes often and older yt-dlp versions stop working, so the app checks
                        // daily by itself. Android can start the first check at once and expects a quick
                        // answer from the main thread, so this waits until the first screen is drawn.
                        repeat(2) { withFrameNanos {} }
                        YtDlpUpdateWorker.schedule(applicationContext)
                    }
                    LaunchedEffect(Unit) {
                        var seen = 0
                        sharedLinkCount.collect {
                            if (it != seen) {
                                seen = it
                                downloadScroll.scrollToItem(0)
                            }
                        }
                    }
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        AppBar(
                            state.folders, onFoldersSaved = vm::setFolders,
                            parallelDownloads = state.parallelDownloads,
                            onParallelDownloads = vm::setParallelDownloads,
                            previewShared = state.previewShared,
                            onPreviewShared = vm::setPreviewShared,
                            previewPasted = state.previewPasted,
                            onPreviewPasted = vm::setPreviewPasted,
                            previewSearch = state.previewSearch,
                            onPreviewSearch = vm::setPreviewSearch,
                        )
                        Box(Modifier.weight(1f)) {
                            DownloaderScreen(
                                state = state,
                                live = { vm.state.value },
                                scroll = downloadScroll,
                                onUrlChange = vm::editUrl,
                                onSearch = ::searchYouTube,
                                onKind = vm::setKind,
                                onVideoQuality = vm::setVideoQuality,
                                onTitle = vm::setTitle,
                                onArtist = vm::setArtist,
                                onAlbum = vm::setAlbum,
                                onDownload = vm::start,
                                onCancelDownload = vm::cancel,
                                onRemoveDownload = vm::remove,
                                onCancelPreview = vm::cancelPreview,
                                onClearFinished = vm::clearFinished,
                                onPlay = ::playSaved,
                                onShare = ::shareSaved,
                                onOverwrite = vm::setOverwrite,
                                onPlaylistToggle = vm::togglePlaylistEntry,
                                onPlaylistToggleAll = vm::toggleAllPlaylistEntries,
                                onPlaylistTags = vm::setPlaylistTags,
                                onPlaylistDismiss = vm::dismissPlaylist,
                                onPlaylistDownload = vm::downloadPlaylistSelection,
                                onRetryDownload = vm::retry,
                                onDownloadPreview = vm::downloadPreview,
                                onDismissLinkPreview = vm::dismissLinkPreview,
                                errorReport = vm::errorReport,
                                onDismissStarted = vm::dismissStarted,
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    @Composable
    private fun AppBar(
        folders: SaveFolders,
        onFoldersSaved: (SaveFolders) -> Unit,
        parallelDownloads: Int,
        onParallelDownloads: (Int) -> Unit,
        previewShared: Boolean,
        onPreviewShared: (Boolean) -> Unit,
        previewPasted: Boolean,
        onPreviewPasted: (Boolean) -> Unit,
        previewSearch: Boolean,
        onPreviewSearch: (Boolean) -> Unit,
    ) {
        var showMenu by remember { mutableStateOf(false) }
        var showFolders by rememberSaveable { mutableStateOf(false) }
        var showParallel by rememberSaveable { mutableStateOf(false) }
        var showPreviews by rememberSaveable { mutableStateOf(false) }
        if (showPreviews) {
            LinkPreviewsDialog(previewShared, onPreviewShared, previewPasted, onPreviewPasted,
                previewSearch, onPreviewSearch, onDismiss = { showPreviews = false })
        }
        if (showFolders) {
            SaveFoldersDialog(folders, onDismiss = { showFolders = false }, onSave = {
                onFoldersSaved(it)
                showFolders = false
            })
        }
        if (showParallel) {
            ParallelDownloadsDialog(parallelDownloads, onDismiss = { showParallel = false }, onSelect = onParallelDownloads)
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.app_name), modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.headlineSmall)
            Box {
                IconButton(onClick = { showMenu = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.app_menu))
                }
                DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    DropdownMenuItem(text = { Text("Save folders") }, onClick = {
                        showMenu = false
                        showFolders = true
                    })
                    DropdownMenuItem(text = { Text("Parallel downloads: $parallelDownloads") }, onClick = {
                        showMenu = false
                        showParallel = true
                    })
                    DropdownMenuItem(text = { Text("Link previews") }, onClick = {
                        showMenu = false
                        showPreviews = true
                    }, modifier = Modifier.testTag("linkPreviewsMenu"))
                    DropdownMenuItem(
                        text = { Text(if (updatingYtDlp) "Updating yt-dlp…" else "Update yt-dlp now") },
                        enabled = !updatingYtDlp,
                        onClick = {
                            showMenu = false
                            updateYtDlp()
                        },
                    )
                    Text(stringResource(R.string.app_version, BuildConfig.VERSION_NAME),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }

    /** The same check the daily background job makes, run now. */
    private fun updateYtDlp() {
        if (updatingYtDlp) return
        updatingYtDlp = true
        lifecycleScope.launch {
            try {
                val status = YtDlpRuntime.update(applicationContext)
                val version = YtDlpRuntime.updatedVersion(applicationContext)
                toast(when (status) {
                    YoutubeDL.UpdateStatus.DONE -> "yt-dlp updated" + (version?.let { " to $it" } ?: "")
                    else -> "yt-dlp is up to date" + (version?.let { " ($it)" } ?: "")
                })
            } catch (e: YoutubeDLException) {
                Log.w(TAG, "manual yt-dlp update failed", e)
                toast("Could not update yt-dlp. Check your connection and try again.")
            } finally {
                updatingYtDlp = false
            }
        }
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null || !SharedIntents.shouldHandle(intent.flags, intent.getBooleanExtra(SharedIntents.HANDLED, false))) return
        // Mark it, so the same intent delivered again (for example from recents) never starts a second download.
        intent.putExtra(SharedIntents.HANDLED, true)
        setIntent(intent)
        when (intent.action) {
            Intent.ACTION_SEND -> if (intent.type == "text/plain") {
                vm.receiveShared(intent.getStringExtra(Intent.EXTRA_TEXT))
                sharedLinkCount.value++
            }
            YouTubeSearch.ACTION_USE_LINK -> {
                val page = intent.data?.takeIf { it.scheme == "https" || it.scheme == "http" }
                when (val link = LinkParser.parse(page?.toString())) {
                    is LinkResult.Valid -> {
                        // Picked inside the app's own search, so it follows the search-links setting.
                        vm.useLink(link.url)
                        sharedLinkCount.value++
                    }
                    is LinkResult.Invalid -> toast("Open a YouTube video or playlist before using its link")
                }
            }
        }
    }

    private fun searchYouTube(query: String) {
        try {
            YouTubeSearch.launch(this, query)
        } catch (_: ActivityNotFoundException) {
            toast("No browser is available to search YouTube")
        }
    }

    /**
     * Plays a finished download in another app. With several players installed, Android asks which one
     * to use and can remember the answer. A chooser would ask every time.
     */
    private fun playSaved(saved: MediaStoreSaver.Saved) {
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(SharedMediaProvider.uriFor(this, saved), saved.mimeType)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(view)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "no app can open ${saved.mimeType}", e)
            toast("No app on this phone can open this file")
        } catch (e: SecurityException) {
            Log.w(TAG, "could not open ${saved.uri}", e)
            toast("Android did not allow this file to open")
        }
    }

    private fun shareSaved(saved: MediaStoreSaver.Saved) {
        shareFile(SharedMediaProvider.uriFor(this, saved), saved.mimeType, saved.displayName)
    }

    private fun shareFile(uri: Uri, mimeType: String, name: String) {
        val send = Intent(Intent.ACTION_SEND).setType(mimeType)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_TITLE, name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(name, uri)
        startActivity(Intent.createChooser(send, name))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
// BringIntoViewRequester is stable in later Compose releases and unchanged in use.
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DownloaderScreen(
    state: UiState,
    /** The ViewModel's current state, read synchronously. [state] is collected and can lag a frame. */
    live: () -> UiState,
    scroll: LazyListState,
    /** Keyboard edits. `composing` is true while the keyboard is still converting part of the text. */
    onUrlChange: (text: String, composing: Boolean) -> Unit,
    onSearch: (String) -> Unit,
    onKind: (MediaKind) -> Unit,
    onVideoQuality: (VideoQuality) -> Unit,
    onTitle: (String) -> Unit,
    onArtist: (String) -> Unit = {},
    onAlbum: (String) -> Unit = {},
    onDownload: () -> Unit,
    onCancelDownload: (String) -> Unit,
    onRemoveDownload: (String) -> Unit,
    onCancelPreview: () -> Unit,
    onClearFinished: () -> Unit,
    onPlay: (MediaStoreSaver.Saved) -> Unit,
    onShare: (MediaStoreSaver.Saved) -> Unit,
    onOverwrite: (Boolean) -> Unit,
    onPlaylistToggle: (Int) -> Unit,
    onPlaylistToggleAll: () -> Unit,
    onPlaylistTags: (index: Int, title: String, artist: String, album: String) -> Unit,
    onPlaylistDismiss: () -> Unit,
    onPlaylistDownload: () -> Unit,
    onRetryDownload: (String) -> Unit = {},
    onDownloadPreview: () -> Unit = {},
    onDismissLinkPreview: () -> Unit = {},
    errorReport: ErrorReporter = { message, detail, link, format, step, failedAt ->
        ErrorMessages.report(message, detail, link, format, step, BuildConfig.VERSION_NAME, null, failedAt)
    },
    onDismissStarted: () -> Unit = {},
) {
    val linkField = rememberSyncedFieldValue(state.url) { live().url }
    val url = linkField.value.text
    val isBatch = remember(url) { DownloadBatch.isBatch(url) }
    val isPlaylist = remember(url) {
        !isBatch && (LinkParser.parse(url) as? LinkResult.Valid)?.isPlaylist == true
    }
    val action = remember(url) { LinkInput.action(url) }
    val primary = {
        if (action == LinkInput.Action.SEARCH) onSearch(url.trim()) else if (action == LinkInput.Action.DOWNLOAD) onDownload()
    }
    // Keeps the link box and its button on screen together when the keyboard opens.
    val linkArea = remember { BringIntoViewRequester() }
    var linkFocused by remember { mutableStateOf(false) }
    val keyboardHeight = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(linkFocused, keyboardHeight) { if (linkFocused) linkArea.bringIntoView() }

    LazyColumn(
        Modifier.fillMaxSize(),
        state = scroll,
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.bringIntoViewRequester(linkArea), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = linkField.value,
                        onValueChange = { next ->
                            if (next.composition == null && LinkInput.pressedEnter(linkField.value.text, next.text)) {
                                primary()
                            } else {
                                linkField.edit(next, { live().url }) { onUrlChange(it.text, it.composition != null) }
                            }
                        },
                        label = { Text("Paste a link or type words to search") },
                        placeholder = { Text("https://youtu.be/… or song name") },
                        // There is no Paste button. The keyboard's clipboard suggestion and the box's own
                        // long-press Paste both arrive as one edit, which opens the link's preview or,
                        // with the "Pasted or typed" preview setting off, starts the download.
                        supportingText = { Text(LinkInput.hint(state.previewPasted)) },
                        maxLines = 5,
                        // The action must not change with the text. A changed action restarts the
                        // keyboard's input session, which makes Japanese and similar keyboards commit the
                        // letter being converted, so "yo" became "y" and "o" instead of "よ".
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { primary() }),
                        modifier = Modifier.fillMaxWidth().testTag("url")
                            .onFocusChanged { linkFocused = it.isFocused },
                    )
                    if (state.loadingPlaylist) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Loading playlist…")
                        TextButton(onClick = onCancelPreview) { Text("Cancel") }
                    } else if (state.preview == null) {
                        Button(onClick = primary, enabled = action != LinkInput.Action.NONE,
                            modifier = Modifier.fillMaxWidth().testTag("primaryAction")) {
                            Text(when {
                                action == LinkInput.Action.SEARCH -> "Search YouTube"
                                isBatch -> "Download all in order"
                                isPlaylist -> "Review playlist"
                                state.previewPasted -> "Preview"
                                else -> "Download"
                            })
                        }
                    }
                }
                state.preview?.let { preview ->
                    val queued = state.downloads.any {
                        !it.finished && it.kind == state.kind && it.itemCount == 1 &&
                            LinkParser.videoId(it.url) == preview.videoId
                    }
                    LinkPreviewCard(preview, state.kind, queued) { message, detail ->
                        errorReport(message, detail, preview.url, formatName(state.kind, state.videoQuality),
                            FailedStep.INFO, null)
                    }
                }
                state.started?.let { started ->
                    state.downloads.firstOrNull { it.id == started.id }?.let { item ->
                        StartedDownloadCard(started, item, onCancel = { onCancelDownload(item.id) },
                            onRemove = { onRemoveDownload(item.id) }, onDismiss = onDismissStarted, errorReport = errorReport)
                    }
                }
                state.notice?.let { notice ->
                    Card(
                        Modifier.testTag("batchNotice"),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    ) {
                        Text(notice, modifier = Modifier.padding(16.dp),
                            color = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
                state.error?.let { error ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        ErrorText(error, state.errorDetail, MaterialTheme.colorScheme.onErrorContainer,
                            Modifier.padding(16.dp).testTag("error"),
                            report = { errorReport(error, state.errorDetail, state.url.ifBlank { null }, null, null, null) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = state.kind == MediaKind.VIDEO, onClick = { onKind(MediaKind.VIDEO) },
                        label = { Text("Video (MP4)") },
                    )
                    FilterChip(
                        selected = state.kind == MediaKind.AUDIO, onClick = { onKind(MediaKind.AUDIO) },
                        label = { Text("Audio (M4A)") },
                    )
                }
                if (state.kind == MediaKind.VIDEO) {
                    VideoQualityPicker(state.videoQuality, onVideoQuality)
                }
                if (!isPlaylist && !isBatch && action == LinkInput.Action.DOWNLOAD) {
                    val titleField = rememberSyncedFieldValue(state.title) { live().title }
                    OutlinedTextField(
                        titleField.value,
                        onValueChange = { next -> titleField.edit(next, { live().title }) { onTitle(it.text) } },
                        label = { Text("Custom title (optional)") },
                        singleLine = true, modifier = Modifier.fillMaxWidth().testTag("customTitle"),
                    )
                    val artistField = rememberSyncedFieldValue(state.artist) { live().artist }
                    val albumField = rememberSyncedFieldValue(state.album) { live().album }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            artistField.value,
                            onValueChange = { next -> artistField.edit(next, { live().artist }) { onArtist(it.text) } },
                            label = { Text("Artist (optional)") },
                            singleLine = true, modifier = Modifier.weight(1f).testTag("customArtist"),
                        )
                        OutlinedTextField(
                            albumField.value,
                            onValueChange = { next -> albumField.edit(next, { live().album }) { onAlbum(it.text) } },
                            label = { Text("Album (optional)") },
                            singleLine = true, modifier = Modifier.weight(1f).testTag("customAlbum"),
                        )
                    }
                }
                val location = state.folders.relativePath(state.kind)
                Text("Save to: $location", style = MaterialTheme.typography.bodySmall)
                Row(
                    Modifier.toggleable(state.overwrite, role = Role.Checkbox, onValueChange = onOverwrite)
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = state.overwrite, onCheckedChange = null)
                    Text("Overwrite existing files")
                }
                if (state.preview != null) {
                    LinkPreviewActions(state.kind, onDownloadPreview, onDismissLinkPreview)
                }
            }
        }

        if (state.downloads.isNotEmpty()) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Download queue", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    if (state.downloads.any { it.finished }) {
                        TextButton(onClick = onClearFinished) { Text("Clear finished") }
                    }
                }
            }
            // Newest first on screen. The queue itself still starts jobs in the order they were added.
            items(state.downloads.asReversed(), key = { it.id }) { item ->
                DownloadCard(item, onCancel = { onCancelDownload(item.id) }, onRemove = { onRemoveDownload(item.id) },
                    onRetry = { onRetryDownload(item.id) }, onPlay, onShare, errorReport)
            }
        }
    }

    state.playlist?.let { playlist ->
        PlaylistDialog(playlist, onPlaylistToggle, onPlaylistToggleAll, onPlaylistTags,
            onPlaylistDismiss, onPlaylistDownload)
    }
}

@Composable
private fun VideoQualityPicker(quality: VideoQuality, onSelect: (VideoQuality) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) { Text("Video quality: ${quality.label}") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            VideoQuality.entries.forEach { option ->
                DropdownMenuItem(text = { Text(option.label) }, onClick = {
                    onSelect(option)
                    expanded = false
                })
            }
        }
    }
}

/** How a download's format is shown in its card and in error reports. */
internal fun formatName(kind: MediaKind, quality: VideoQuality) =
    if (kind == MediaKind.VIDEO) "Video · ${quality.label}" else "Audio"

/** Builds the Copy error details text: message, details, link, format, step, and when it failed. */
internal typealias ErrorReporter =
    suspend (String, String?, String?, String?, FailedStep?, Long?) -> String

/**
 * The download a shared or pasted link started without a preview. It sits under the link box, so the
 * user sees right away what started and in which format, with Cancel (or Remove while it waits) at hand.
 */
@Composable
private fun StartedDownloadCard(
    started: StartedDownload,
    item: DownloadItem,
    onCancel: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
    errorReport: ErrorReporter,
) {
    val format = if (item.kind == MediaKind.VIDEO) "Video (MP4) · ${item.videoQuality.label}" else "Audio (M4A)"
    val heading = when {
        started.alreadyQueued -> "That video is already in the queue"
        else -> when (started.source) {
            LinkSource.SHARED -> "Shared link started downloading"
            LinkSource.PASTED -> "Pasted link started downloading"
            LinkSource.SEARCH -> "Link from search started downloading"
        }
    }
    Card(
        Modifier.fillMaxWidth().testTag("startedDownload"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(heading, style = MaterialTheme.typography.titleSmall)
            Text(item.saved?.displayName ?: item.title ?: item.url, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(format, modifier = Modifier.testTag("startedFormat"))
            Text(item.status, style = MaterialTheme.typography.bodySmall)
            // A direct share or "Use this link" that fails explains itself here too, not only in the queue.
            item.error?.let { error ->
                ErrorText(error, item.errorDetail, MaterialTheme.colorScheme.error, report = {
                    errorReport(error, item.errorDetail, item.url, formatName(item.kind, item.videoQuality),
                        item.errorStep, item.finishedAt)
                })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (item.phase == Phase.Queued) {
                    OutlinedButton(onClick = onRemove) { Text("Remove") }
                } else if (item.canCancel) {
                    OutlinedButton(onClick = onCancel) { Text("Cancel") }
                }
                TextButton(onClick = onDismiss) { Text("Hide") }
            }
        }
    }
}

@Composable
private fun DownloadCard(
    item: DownloadItem,
    onCancel: () -> Unit,
    onRemove: () -> Unit,
    onRetry: () -> Unit,
    onPlay: (MediaStoreSaver.Saved) -> Unit,
    onShare: (MediaStoreSaver.Saved) -> Unit,
    errorReport: ErrorReporter,
) {
    val format = formatName(item.kind, item.videoQuality)
    val kind = if (item.itemCount == 1) format else "$format playlist · ${item.itemCount} items"
    // Finished items show when they ended, which matters once the history spans days.
    val time = item.finishedAt.takeIf { item.finished }?.let {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it))
    }
    Card(Modifier.fillMaxWidth().testTag("download-${item.id}")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(item.saved?.displayName ?: item.title ?: item.url, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(if (time == null) kind else "$kind · $time", style = MaterialTheme.typography.bodySmall)
            if (!item.finished && item.phase != Phase.Queued) {
                if (item.progress >= 0f) {
                    LinearProgressIndicator(progress = { item.progress / 100f }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            Text(item.status)
            item.error?.let { error ->
                ErrorText(error, item.errorDetail, MaterialTheme.colorScheme.error, report = {
                    errorReport(error, item.errorDetail, item.url, kind, item.errorStep, item.finishedAt)
                })
            }
            if (item.phase == Phase.Queued) {
                OutlinedButton(onClick = onRemove) { Text("Remove") }
            } else if (item.canCancel) {
                OutlinedButton(onClick = onCancel) { Text("Cancel") }
            }
            item.saved?.let { file ->
                if (item.fileMissing) {
                    Text("File missing", color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                    return@let
                }
                if (file.kind == MediaKind.VIDEO) {
                    Text(
                        file.resolution?.let { "Saved resolution: $it" } ?: "Saved resolution unavailable",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onPlay(file) }) { Text(stringResource(R.string.play)) }
                    OutlinedButton(onClick = { onShare(file) }) { Text("Share") }
                }
            }
            if (item.finished) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (item.canRetry) OutlinedButton(onClick = onRetry) { Text("Retry") }
                    TextButton(onClick = onRemove) { Text("Remove") }
                }
            }
        }
    }
}

@Composable
private fun PlaylistDialog(
    playlist: PlaylistSelection,
    onToggle: (Int) -> Unit,
    onToggleAll: () -> Unit,
    onTags: (index: Int, title: String, artist: String, album: String) -> Unit,
    onDismiss: () -> Unit,
    onDownload: () -> Unit,
) {
    var editing by rememberSaveable { mutableStateOf<Int?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose playlist items") },
        text = {
            Column {
                TextButton(onClick = onToggleAll) { Text(if (playlist.allSelected) "Clear all" else "Select all") }
                if (playlist.capped) {
                    Text("This mix keeps going, so only its first ${playlist.entries.size} songs are shown.",
                        style = MaterialTheme.typography.bodySmall)
                }
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    itemsIndexed(playlist.entries) { index, entry ->
                        val checked = index in playlist.selected
                        val available = entry.url != null
                        Row(
                            modifier = Modifier.fillMaxWidth().toggleable(
                                value = checked, enabled = available, role = Role.Checkbox,
                                onValueChange = { onToggle(index) },
                            ).padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null, enabled = available)
                            val label = entry.customTitle ?: entry.title
                            Text(if (available) label else "$label (unavailable)", modifier = Modifier.weight(1f))
                            if (available) {
                                IconButton(onClick = { editing = index }) {
                                    Icon(Icons.Default.Edit, contentDescription = "Edit tags for $label")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDownload, enabled = playlist.selected.isNotEmpty()) {
                Text("Download ${playlist.selected.size}")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
    editing?.let { index ->
        playlist.entries.getOrNull(index)?.let { entry ->
            EditTagsDialog(entry.customTitle ?: entry.title, entry.customArtist.orEmpty(), entry.customAlbum.orEmpty(),
                onDismiss = { editing = null }, onSave = { title, artist, album ->
                    onTags(index, title, artist, album)
                    editing = null
                })
        }
    }
}
