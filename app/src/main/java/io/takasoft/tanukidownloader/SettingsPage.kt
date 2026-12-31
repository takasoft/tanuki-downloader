package io.takasoft.tanukidownloader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Keeps folder edits that aren't saved yet while Android rebuilds the screen or stops the app. */
internal val FolderDraftSaver: Saver<SaveFolders?, Any> = listSaver(
    save = { draft -> draft?.let { listOf(it.audio, it.video, it.videoRoot.name) }.orEmpty() },
    restore = { SaveFolders.fromPreferences(it[0], it[1], it[2]) },
)

/**
 * Every setting of the app on one page. Switches and choices are saved at once. The folders are text, so
 * they are only used after Save, and [folderDraft] holds the edits until then.
 *
 * The caller keeps the draft, because a link from another app closes this page to show what the link does.
 * The edits are still here when the user comes back.
 */
@Composable
internal fun SettingsPage(
    state: UiState,
    folderDraft: SaveFolders?,
    onFolderDraft: (SaveFolders?) -> Unit,
    onFolders: (SaveFolders) -> Unit,
    onPreviewShared: (Boolean) -> Unit,
    onPreviewPasted: (Boolean) -> Unit,
    onPreviewSearch: (Boolean) -> Unit,
    onQueueLinks: (Boolean) -> Unit,
    onStartOnWifi: (Boolean) -> Unit,
    onParallelDownloads: (Int) -> Unit,
    onUpdateYtDlp: () -> Unit,
    update: UpdateState,
    onCheckForUpdates: () -> Unit,
    onCheckDaily: (Boolean) -> Unit,
    onTestVersions: (Boolean) -> Unit,
    onVersionPage: (VersionPage) -> Unit,
    /** Opens Android's page with the languages of this app, or null before Android 13, which has none. */
    onLanguage: (() -> Unit)?,
    onClose: () -> Unit,
) {
    var leaving by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val folders = (folderDraft ?: state.folders).trimmed()
    val changed = folders != state.folders
    val saveFolders = {
        focus.clearFocus()
        onFolders(folders)
        onFolderDraft(null)
    }
    val close = {
        onFolderDraft(null)
        onClose()
    }
    val leave = { if (changed) leaving = true else close() }
    BackHandler(onBack = leave)

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(end = 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = leave) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
            }
            Text(stringResource(R.string.settings), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Section(stringResource(R.string.new_links)) {
                Explained(stringResource(R.string.link_previews), stringResource(R.string.link_previews_text), Inset)
                SwitchRow(stringResource(R.string.preview_shared), null, state.previewShared, onPreviewShared)
                SwitchRow(stringResource(R.string.preview_pasted), null, state.previewPasted, onPreviewPasted)
                SwitchRow(stringResource(R.string.preview_search), stringResource(R.string.preview_search_text), state.previewSearch, onPreviewSearch)
                Explained(stringResource(R.string.without_preview), stringResource(R.string.without_preview_text), Inset)
                Column(Modifier.selectableGroup()) {
                    ChoiceRow(stringResource(R.string.download_now), stringResource(R.string.download_now_text), !state.queueLinks) { onQueueLinks(false) }
                    ChoiceRow(stringResource(R.string.add_to_queue), stringResource(
                        if (state.startOnWifi) R.string.queue_links_text else R.string.queue_links_text_no_wifi), state.queueLinks) { onQueueLinks(true) }
                }
            }
            HorizontalDivider()
            Section(stringResource(R.string.download_queue)) {
                SwitchRow(stringResource(R.string.start_on_wifi), stringResource(R.string.start_on_wifi_text), state.startOnWifi, onStartOnWifi)
                Explained(stringResource(R.string.parallel_downloads), stringResource(R.string.parallel_downloads_text), Inset)
                Chips(DownloadViewModel.PARALLEL_RANGE.toList(), state.parallelDownloads, Int::toString, onParallelDownloads)
            }
            HorizontalDivider()
            Section(stringResource(R.string.save_folders)) {
                FolderSettings(state.folders, folderDraft ?: state.folders, changed, valid = folders.valid,
                    onEdit = { onFolderDraft(it.takeIf { it != state.folders }) }, onSave = saveFolders)
            }
            HorizontalDivider()
            if (onLanguage != null) {
                Section(stringResource(R.string.language)) {
                    Text(stringResource(R.string.language_text), Inset, MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = onLanguage, modifier = Modifier.padding(horizontal = 16.dp)) { Text(stringResource(R.string.choose_language)) }
                }
                HorizontalDivider()
            }
            Section(stringResource(R.string.about)) {
                AppVersion(update, onCheckForUpdates, onCheckDaily, onTestVersions, onVersionPage)
                YtDlpVersion(state.ytDlpUpdate, onUpdateYtDlp)
            }
        }
    }

    if (leaving && changed) {
        AlertDialog(
            onDismissRequest = { leaving = false },
            properties = roomyDialog(),
            title = { Text(stringResource(R.string.leave_folders)) },
            text = {
                Text(if (folders.valid) stringResource(R.string.leave_folders_text, folders.relativePath(MediaKind.AUDIO), folders.relativePath(MediaKind.VIDEO))
                    else stringResource(R.string.leave_folders_invalid), Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                if (folders.valid) {
                    TextButton(onClick = {
                        saveFolders()
                        onClose()
                    }) { Text(stringResource(R.string.save)) }
                }
            },
            dismissButton = {
                TextButton(onClick = { leaving = false }) { Text(stringResource(R.string.keep_editing)) }
                TextButton(onClick = close) { Text(stringResource(R.string.dont_save)) }
            },
        )
    }
}

/** The space around everything on the page that isn't a row to tap. */
private val Inset = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { heading() })
        content()
    }
}

/** A setting's name and what it does. */
@Composable
private fun Explained(title: String, text: String?, modifier: Modifier) {
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        text?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun SwitchRow(title: String, text: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Explained(title, text, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
private fun ChoiceRow(title: String, text: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onSelect).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null)
        Explained(title, text, Modifier.weight(1f))
    }
}

/** Short choices next to each other, of which one is on. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Chips(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    FlowRow(Modifier.padding(horizontal = 16.dp).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            // A chip calls itself a checkbox, but only one of these can be on.
            FilterChip(option == selected, onClick = { onSelect(option) }, label = { Text(label(option)) },
                modifier = Modifier.semantics { role = Role.RadioButton })
        }
    }
}

/** [saved] is what downloads use now, and [edited] is what the fields show. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FolderSettings(
    saved: SaveFolders,
    edited: SaveFolders,
    changed: Boolean,
    valid: Boolean,
    onEdit: (SaveFolders) -> Unit,
    onSave: () -> Unit,
) {
    val inset = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Text(stringResource(R.string.save_folders_now, saved.relativePath(MediaKind.AUDIO), saved.relativePath(MediaKind.VIDEO)), modifier = inset)
    Text(stringResource(R.string.save_folders_text), inset, muted, style = MaterialTheme.typography.bodyMedium)
    FolderField(stringResource(R.string.subfolder, saved.root(MediaKind.AUDIO)), edited.audio) { onEdit(edited.copy(audio = it)) }
    Text(stringResource(R.string.save_videos_in), modifier = inset)
    Chips(VideoRoot.entries, edited.videoRoot, VideoRoot::directory) { onEdit(edited.copy(videoRoot = it)) }
    FolderField(stringResource(R.string.subfolder, edited.videoRoot.directory), edited.video) { onEdit(edited.copy(video = it)) }
    if (changed && valid) {
        Text(stringResource(R.string.folders_not_saved), inset.semantics { liveRegion = LiveRegionMode.Polite }, muted,
            style = MaterialTheme.typography.bodyMedium)
    }
    FlowRow(inset.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(onClick = onSave, enabled = changed && valid) { Text(stringResource(R.string.save)) }
        if (changed) TextButton(onClick = { onEdit(saved) }) { Text(stringResource(R.string.undo_changes)) }
        TextButton(onClick = { onEdit(SaveFolders()) }, enabled = edited != SaveFolders()) { Text(stringResource(R.string.use_defaults)) }
    }
}

@Composable
private fun FolderField(label: String, value: String, onChange: (String) -> Unit) {
    val valid = DownloadNames.validFolder(value.trim())
    OutlinedTextField(
        value, onChange, label = { Text(label) }, singleLine = true, isError = !valid,
        supportingText = if (valid) null else { { Text(stringResource(R.string.folder_error)) } },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppVersion(
    update: UpdateState,
    onCheck: () -> Unit,
    onDaily: (Boolean) -> Unit,
    onTests: (Boolean) -> Unit,
    onPage: (VersionPage) -> Unit,
) {
    val check = update.check
    // With large text the name and version go below the logo.
    FlowRow(Inset, horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Logo(56.dp)
        Column(Modifier.align(Alignment.CenterVertically)) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.app_version, BuildConfig.VERSION_NAME))
        }
    }
    if (!update.canUpdate) {
        Text(stringResource(R.string.own_build), Inset, MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
    FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (update.canUpdate) {
            OutlinedButton(onClick = onCheck, enabled = check?.running != true) {
                Text(stringResource(if (check?.running == true) R.string.checking_for_updates else R.string.check_for_updates))
            }
        }
        OutlinedButton(onClick = { onPage(VersionPage.HISTORY) }) { Text(stringResource(R.string.whats_new)) }
    }
    if (!update.canUpdate) return
    val problem = check?.problem
    if (check?.running == false) {
        val offered = update.offered
        Text(when {
            problem != null -> problemText(problem, check.until)
            offered != null -> stringResource(R.string.update_available, offered.version)
            else -> stringResource(R.string.up_to_date)
        }, modifier = Inset.semantics { liveRegion = LiveRegionMode.Polite },
            color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
    SwitchRow(stringResource(R.string.check_daily), stringResource(R.string.check_daily_text), update.daily, onDaily)
    SwitchRow(stringResource(R.string.test_versions), stringResource(R.string.test_versions_text), update.tests, onTests)
}

@Composable
private fun YtDlpVersion(update: YtDlpUpdate?, onUpdate: () -> Unit) {
    val context = LocalContext.current
    // Null until it is read, and empty while the copy that came with the app is in use.
    var version by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(update) { version = withContext(Dispatchers.IO) { YtDlpRuntime.updatedVersion(context) }.orEmpty() }
    Explained(when (val name = version) {
        null -> stringResource(R.string.yt_dlp)
        "" -> stringResource(R.string.yt_dlp_bundled)
        else -> stringResource(R.string.yt_dlp_version, name)
    }, stringResource(R.string.yt_dlp_text), Inset)
    OutlinedButton(onClick = onUpdate, enabled = update != YtDlpUpdate.RUNNING, modifier = Modifier.padding(horizontal = 16.dp)) {
        Text(stringResource(if (update == YtDlpUpdate.RUNNING) R.string.updating_yt_dlp else R.string.update_yt_dlp))
    }
    val result = when (update) {
        YtDlpUpdate.UPDATED -> R.string.yt_dlp_updated
        YtDlpUpdate.UP_TO_DATE -> R.string.yt_dlp_up_to_date
        YtDlpUpdate.FAILED -> R.string.yt_dlp_failed
        YtDlpUpdate.RUNNING, null -> return
    }
    Text(stringResource(result), modifier = Inset.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (update == YtDlpUpdate.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}
