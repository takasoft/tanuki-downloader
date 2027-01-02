package io.takasoft.tanukidownloader

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings as SettingsIcon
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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

private const val TAG = "TanukiDownloader"

class MainActivity : ComponentActivity() {
    private val vm: DownloadViewModel by viewModels()
    private val sharedLinkCount = MutableStateFlow(0)
    /** Counts taps on the progress notification. */
    private val queueRequests = MutableStateFlow(0)
    private val askForNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    // One for each kind, so the answer finds its way also when Android stopped the app behind the picker.
    private val pickMusicFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let { tree -> vm.chooseFolder(MediaKind.AUDIO, tree) } }
    private val pickVideoFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let { tree -> vm.chooseFolder(MediaKind.VIDEO, tree) } }
    private val updates by lazy { Updates.get(this) }
    private val androidScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { updates.screenClosed() }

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
                    LaunchedEffect(Unit) {
                        var seen = 0
                        queueRequests.collect {
                            if (it != seen) {
                                seen = it
                                // The saved queue is still being read when the tap also started the app.
                                val newest = vm.state.first { state -> state.downloads.isNotEmpty() }.downloads
                                downloadScroll.showEntry(newest, (newest.lastOrNull { item -> !item.finished } ?: newest.last()).id)
                            }
                        }
                    }
                    // On Wi-Fi an added download starts at once, and shows its progress in a notification as well.
                    val usesWifi = state.startOnWifi && state.downloads.any { it.phase == Phase.Waiting || it.runsOnWifi }
                    LaunchedEffect(usesWifi) { if (usesWifi) askForNotifications() }
                    LaunchedEffect(state.queueEvent) {
                        val event = state.queueEvent ?: return@LaunchedEffect
                        when {
                            event.alreadyQueued -> toast(getString(R.string.already_queued))
                            event.change == QueueChange.ADDED -> toast(getString(R.string.added_to_queue))
                            event.change == QueueChange.STARTED -> toast(getString(R.string.waiting_started))
                        }
                        // A pasted link was entered at the link box, so the screen stays there for the next one.
                        if (event.source != LinkSource.PASTED) downloadScroll.showEntry(state.downloads, event.itemId)
                        vm.queueEventShown(event)
                    }
                    val update by updates.state.collectAsStateWithLifecycle()
                    LaunchedEffect(update.screen) { update.screen?.let { openAndroidScreen(it) } }
                    // Also when the notes only arrive after the start.
                    LaunchedEffect(update.news, update.releases) {
                        if (update.news && update.newsNotes.isNotEmpty() && vm.showNews()) updates.newsShown()
                    }
                    val playlist = state.playlist
                    // Keeps the main screen's own state, such as opened entries, while a page covers it.
                    val screens = rememberSaveableStateHolder()
                    LaunchedEffect(state.settingsOpen) {
                        if (!state.settingsOpen) {
                            screens.removeState("settings")
                            updates.forgetCheck()
                        }
                    }
                    val versionPage = state.versionPage
                    if (versionPage != null) {
                        AppVersionPage(
                            page = versionPage,
                            state = update,
                            onUpdate = updates::update,
                            onSkip = {
                                updates.skip(it)
                                vm.closeVersionPage()
                            },
                            onCancel = updates::cancel,
                            onCheck = { updates.checkNow() },
                            onAttend = updates::attend,
                            onLink = ::openLink,
                            onClose = vm::closeVersionPage,
                        )
                    } else if (state.settingsOpen) screens.SaveableStateProvider("settings") {
                        SettingsPage(
                            state = state,
                            onChooseFolder = ::pickFolder,
                            onDefaultFolder = vm::useDefaultFolder,
                            onPreviewShared = vm::setPreviewShared,
                            onPreviewPasted = vm::setPreviewPasted,
                            onPreviewSearch = vm::setPreviewSearch,
                            onQueueLinks = vm::setQueueLinks,
                            onStartOnWifi = vm::setStartOnWifi,
                            onParallelDownloads = vm::setParallelDownloads,
                            onUpdateYtDlp = vm::updateYtDlp,
                            update = update,
                            onCheckForUpdates = { updates.checkNow(onFound = vm::showUpdate) },
                            onCheckDaily = updates::setDaily,
                            onTestVersions = updates::setTests,
                            onVersionPage = vm::openVersionPage,
                            onLanguage = if (Build.VERSION.SDK_INT >= 33) ::openLanguages else null,
                            onClose = vm::closeSettings,
                        )
                    } else if (playlist != null) {
                        PlaylistPage(
                            playlist = playlist,
                            kind = state.kind,
                            quality = state.videoQuality,
                            liveQuery = { vm.state.value.playlist?.query.orEmpty() },
                            onQuery = vm::setPlaylistQuery,
                            onToggle = vm::togglePlaylistEntry,
                            onToggleShown = vm::toggleShownPlaylistEntries,
                            onNewOnly = vm::selectNewPlaylistEntries,
                            onTags = vm::setPlaylistTags,
                            onKind = vm::setKind,
                            onQuality = vm::setVideoQuality,
                            onClose = vm::dismissPlaylist,
                            onDownload = { vm.downloadPlaylistSelection() },
                            onAddToQueue = { vm.downloadPlaylistSelection(wait = true) },
                        )
                    } else screens.SaveableStateProvider("main") {
                        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                            AppBar(onSettings = vm::openSettings)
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
                                    onAddToQueue = vm::addToQueue,
                                    onStartWaiting = vm::startWaiting,
                                    onStartAll = vm::startAllWaiting,
                                    onCancelDownload = vm::cancel,
                                    onRemoveDownload = vm::remove,
                                    onCancelPreview = vm::cancelPreview,
                                    onClearFinished = vm::clearFinished,
                                    onPlay = ::playSaved,
                                    onShare = ::shareSaved,
                                    onOverwrite = vm::setOverwrite,
                                    onRetryDownload = vm::retry,
                                    onConvert = vm::convertToAudio,
                                    onDownloadPreview = vm::downloadPreview,
                                    onDismissLinkPreview = vm::dismissLinkPreview,
                                    onThumbnailFailed = vm::thumbnailFailed,
                                    errorReport = vm::errorReport,
                                    banner = update.banner?.let { release ->
                                        {
                                            UpdateBanner(update, release, onOpen = { vm.openVersionPage(VersionPage.UPDATE) }, onUpdate = {
                                                vm.openVersionPage(VersionPage.UPDATE)
                                                updates.update(release)
                                            }, onSkip = { updates.skip(release) })
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Downloads.get(this).wifi.visible = true
        vm.checkFolders()
        updates.opened()
    }

    override fun onStop() {
        Downloads.get(this).wifi.visible = false
        if (!isChangingConfigurations) vm.screenClosed()
        super.onStop()
    }

    /**
     * Asks for the progress notification once, when the first download waits for Wi-Fi or starts on it. Everything
     * works without it too, so a refusal is final here. Android's own settings can still turn it on.
     */
    private fun askForNotifications() {
        val asked = getSharedPreferences("notifications", MODE_PRIVATE)
        if (Build.VERSION.SDK_INT < 33 || asked.getBoolean(ASKED, false) ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        asked.edit().putBoolean(ASKED, true).apply()
        askForNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Opens the settings or the question that an update needs from Android, once the app is in front. */
    private suspend fun openAndroidScreen(screen: Intent) = lifecycle.withResumed {
        updates.screenOpened()
        try {
            androidScreen.launch(screen)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Android has no screen for $screen", e)
            updates.screenClosed()
        }
    }

    private fun pickFolder(kind: MediaKind) {
        try {
            (if (kind == MediaKind.AUDIO) pickMusicFolder else pickVideoFolder).launch(ChosenFolders.pickerStart(vm.state.value.folders.of(kind), kind))
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Android has no folder picker", e)
            toast(getString(R.string.no_folder_picker))
        }
    }

    @RequiresApi(33)
    private fun openLanguages() {
        try {
            startActivity(Intent(Settings.ACTION_APP_LOCALE_SETTINGS, Uri.fromParts("package", packageName, null)))
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Android has no language page", e)
            toast(getString(R.string.no_language_page))
        }
    }

    private fun openLink(address: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "no app can open a link", e)
            toast(getString(R.string.no_browser))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    @Composable
    private fun AppBar(onSettings: () -> Unit) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppTitle(Modifier.weight(1f))
            IconButton(onClick = onSettings) {
                Icon(Icons.Default.SettingsIcon, contentDescription = stringResource(R.string.settings))
            }
        }
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null || !SharedIntents.shouldHandle(intent.flags, intent.getBooleanExtra(SharedIntents.HANDLED, false))) return
        // Mark it, so the same intent delivered again (for example from recents) never starts a second download.
        intent.putExtra(SharedIntents.HANDLED, true)
        setIntent(intent)
        when (intent.action) {
            SHOW_QUEUE -> {
                vm.closePages()
                queueRequests.value++
            }
            Intent.ACTION_SEND -> if (intent.type == "text/plain") {
                vm.receiveShared(intent.getStringExtra(Intent.EXTRA_TEXT))
                showLinkBox()
            }
            YouTubeSearch.ACTION_USE_LINK -> {
                val page = intent.data?.takeIf { it.scheme == "https" || it.scheme == "http" }
                // The search is YouTube's, so any other page there, such as its cookie notice, isn't a pick.
                when (val link = page?.toString().takeIf { it != null && LinkParser.site(it) == null }.let(LinkParser::parse)) {
                    is LinkResult.Valid -> {
                        // Picked inside the app's own search, so it follows the search-links setting.
                        vm.useLink(link.url)
                        showLinkBox()
                    }
                    is LinkResult.Invalid -> toast(getString(R.string.open_video_first))
                }
            }
        }
    }

    /** Scrolls up to the preview, review, or message for a link from outside, unless it went straight to the queue. */
    private fun showLinkBox() {
        if (vm.state.value.queueEvent == null) sharedLinkCount.value++
    }

    private fun searchYouTube(query: String) {
        try {
            YouTubeSearch.launch(this, query)
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.no_search_browser))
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
            toast(getString(R.string.no_player))
        } catch (e: SecurityException) {
            Log.w(TAG, "could not open ${saved.uri}", e)
            toast(getString(R.string.open_refused))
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

    companion object {
        /** Opens the app at the download queue. */
        const val SHOW_QUEUE = "io.takasoft.tanukidownloader.SHOW_QUEUE"
        private const val ASKED = "asked"
    }
}
// BringIntoViewRequester is stable in later Compose releases and unchanged in use.
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun DownloaderScreen(
    state: UiState,
    /** The ViewModel's current state, read synchronously. [state] is collected and can lag a frame. */
    live: () -> UiState,
    scroll: LazyListState,
    /** Keyboard edits. `composing` is true while the keyboard is still converting part of the text. */
    onUrlChange: (text: String, composing: Boolean, before: LinkInput.Before) -> Unit,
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
    onRetryDownload: (String) -> Unit = {},
    onAddToQueue: () -> Unit = {},
    onStartWaiting: (String) -> Unit = {},
    onStartAll: () -> Unit = {},
    onConvert: (String) -> Unit = {},
    onDownloadPreview: () -> Unit = {},
    onDismissLinkPreview: () -> Unit = {},
    onThumbnailFailed: (url: String) -> Unit = {},
    errorReport: ErrorReporter = { message, detail, link, format, step, failedAt ->
        ErrorMessages.report(message, detail, link, format, step, BuildConfig.VERSION_NAME, null, failedAt)
    },
    /** News about an update of the app, above everything else. */
    banner: (@Composable () -> Unit)? = null,
) {
    val english = rememberEnglish()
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
        banner?.let { item(key = "update") { it() } }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.bringIntoViewRequester(linkArea), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = linkField.value,
                        onValueChange = { next ->
                            if (next.composition == null && LinkInput.pressedEnter(linkField.value.text, next.text)) {
                                primary()
                            } else {
                                val before = linkField.value.let { LinkInput.Before(it.selection.min, it.selection.max, it.composition != null) }
                                linkField.edit(next, { live().url }) { onUrlChange(it.text, it.composition != null, before) }
                            }
                        },
                        label = { Text(stringResource(R.string.link_box)) },
                        placeholder = { Text(stringResource(R.string.link_box_example)) },
                        // There is no Paste button. The keyboard's clipboard suggestion and the box's own
                        // long-press Paste both arrive as one edit, which opens the link's preview or,
                        // with the "Pasted or typed" preview setting off, goes straight to the queue.
                        supportingText = { Text(stringResource(LinkInput.hint(state.previewPasted, state.queueLinks))) },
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
                        Text(stringResource(R.string.loading_playlist))
                        TextButton(onClick = onCancelPreview) { Text(stringResource(R.string.cancel)) }
                    } else if (state.preview == null) {
                        Button(onClick = primary, enabled = action != LinkInput.Action.NONE,
                            modifier = Modifier.fillMaxWidth().testTag("primaryAction")) {
                            Text(stringResource(when {
                                action == LinkInput.Action.SEARCH -> R.string.search_youtube
                                isBatch -> R.string.download_in_order
                                isPlaylist -> R.string.review_playlist
                                state.previewPasted -> R.string.preview
                                else -> R.string.download
                            }))
                        }
                        // Only where the button above downloads. A preview and a playlist's page have their own.
                        if (action == LinkInput.Action.DOWNLOAD && (isBatch || !isPlaylist && !state.previewPasted)) {
                            OutlinedButton(onClick = onAddToQueue, modifier = Modifier.fillMaxWidth().testTag("addToQueue")) {
                                Text(stringResource(R.string.add_to_queue))
                            }
                        }
                    }
                }
                state.preview?.let { preview ->
                    val queued = state.downloads.any {
                        !it.finished && it.kind == state.kind && it.itemCount == 1 &&
                            LinkParser.itemId(it.url) == preview.videoId
                    }
                    LinkPreviewCard(preview, state.kind, queued, onThumbnailFailed) { problem, detail ->
                        errorReport(english.text(problem), detail, preview.url, reportFormat(state.kind, state.videoQuality),
                            FailedStep.INFO, null)
                    }
                }
                state.notice?.let { notice ->
                    Card(
                        Modifier.testTag("batchNotice"),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    ) {
                        Text(rememberWords().text(notice), modifier = Modifier.padding(16.dp),
                            color = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
                state.error?.let { error ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        ErrorText(error, state.errorDetail, MaterialTheme.colorScheme.onErrorContainer,
                            Modifier.padding(16.dp).testTag("error"),
                            report = { errorReport(english.text(error), state.errorDetail, state.url.ifBlank { null }, null, null, null) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = state.kind == MediaKind.VIDEO, onClick = { onKind(MediaKind.VIDEO) },
                        label = { Text(stringResource(R.string.format_video_plain)) },
                    )
                    FilterChip(
                        selected = state.kind == MediaKind.AUDIO, onClick = { onKind(MediaKind.AUDIO) },
                        label = { Text(stringResource(R.string.format_audio)) },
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
                        label = { Text(stringResource(R.string.custom_title)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth().testTag("customTitle"),
                    )
                    val artistField = rememberSyncedFieldValue(state.artist) { live().artist }
                    val albumField = rememberSyncedFieldValue(state.album) { live().album }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            artistField.value,
                            onValueChange = { next -> artistField.edit(next, { live().artist }) { onArtist(it.text) } },
                            label = { Text(stringResource(R.string.artist_optional)) },
                            singleLine = true, modifier = Modifier.weight(1f).testTag("customArtist"),
                        )
                        OutlinedTextField(
                            albumField.value,
                            onValueChange = { next -> albumField.edit(next, { live().album }) { onAlbum(it.text) } },
                            label = { Text(stringResource(R.string.album_optional)) },
                            singleLine = true, modifier = Modifier.weight(1f).testTag("customAlbum"),
                        )
                    }
                }
                val folder = if (state.folderNotes[state.kind] == FolderNote.GONE) SaveFolders.default(state.kind) else state.folders.of(state.kind)
                Text(stringResource(R.string.save_to, rememberWords().folder(folder.location)), style = MaterialTheme.typography.bodySmall)
                Row(
                    Modifier.toggleable(state.overwrite, role = Role.Checkbox, onValueChange = onOverwrite)
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = state.overwrite, onCheckedChange = null)
                    Text(stringResource(R.string.overwrite))
                }
                if (state.preview != null) {
                    LinkPreviewActions(state.kind, onDownloadPreview, onAddToQueue, onDismissLinkPreview)
                }
            }
        }

        if (state.downloads.isNotEmpty()) {
            item {
                // The buttons move below the heading when the text is large.
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.download_queue), modifier = Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.titleLarge)
                    FlowRow {
                        if (state.downloads.any { it.phase == Phase.Waiting }) {
                            TextButton(onClick = onStartAll) { Text(stringResource(R.string.start_all)) }
                        }
                        if (state.downloads.any { it.finished }) {
                            TextButton(onClick = onClearFinished) { Text(stringResource(R.string.clear_finished)) }
                        }
                    }
                }
            }
            // Newest first on screen. The queue itself still starts jobs in the order they were added.
            items(state.downloads.asReversed(), key = { it.id }) { item ->
                DownloadEntry(item, onCancel = { onCancelDownload(item.id) }, onRemove = { onRemoveDownload(item.id) },
                    onRetry = { onRetryDownload(item.id) }, onConvert = { onConvert(item.id) }, onPlay, onShare, errorReport,
                    startOnWifi = state.startOnWifi, connection = state.connection, onStart = { onStartWaiting(item.id) })
            }
        }
    }
}

@Composable
private fun VideoQualityPicker(quality: VideoQuality, onSelect: (VideoQuality) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val words = rememberWords()
    Box {
        OutlinedButton(onClick = { expanded = true }) { Text(stringResource(R.string.video_quality, words.quality(quality))) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            VideoQuality.entries.forEach { option ->
                DropdownMenuItem(text = { Text(words.quality(option)) }, onClick = {
                    onSelect(option)
                    expanded = false
                })
            }
        }
    }
}

/** A download's format in error reports, which are in English. */
internal fun reportFormat(kind: MediaKind, quality: VideoQuality) =
    if (kind == MediaKind.VIDEO) "Video · ${quality.label}" else "Audio"

/** Builds the Copy error details text: the message in English, details, link, format, step, and when it failed. */
internal typealias ErrorReporter =
    suspend (String, String?, String?, String?, FailedStep?, Long?) -> String
