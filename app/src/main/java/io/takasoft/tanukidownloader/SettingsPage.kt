package io.takasoft.tanukidownloader

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Every setting of the app on one page. Each one is saved and used at once. */
@Composable
internal fun SettingsPage(
    state: UiState,
    /** Opens Android's folder picker for music or videos. */
    onChooseFolder: (MediaKind) -> Unit,
    onDefaultFolder: (MediaKind) -> Unit,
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
    BackHandler(onBack = onClose)

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(end = 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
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
                Muted(stringResource(R.string.save_folders_text))
                FolderRow(R.string.music, state, MediaKind.AUDIO, onChooseFolder, onDefaultFolder)
                FolderRow(R.string.videos, state, MediaKind.VIDEO, onChooseFolder, onDefaultFolder)
                // Android 10 lets the user pick any folder.
                if (Build.VERSION.SDK_INT >= 30) Muted(stringResource(R.string.save_folders_limits))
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

@Composable
private fun Muted(text: String) =
    Text(text, Inset, MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

/** Where new music or videos go, and how to change that. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FolderRow(@StringRes title: Int, state: UiState, kind: MediaKind, onChoose: (MediaKind) -> Unit, onDefault: (MediaKind) -> Unit) {
    val name = stringResource(title)
    val words = rememberWords()
    val folder = state.folders.of(kind)
    val default = SaveFolders.default(kind)
    Explained(name, words.folder(folder.location), Inset)
    state.folderNotes[kind]?.let { note ->
        Text(stringResource(note.text, words.folder(default.location)), Inset.semantics { liveRegion = LiveRegionMode.Polite },
            if (note.wrong) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
    FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // Both rows have the same buttons, so TalkBack also says which row they are for.
        OutlinedButton(onClick = { onChoose(kind) }, modifier = Modifier.semantics { stateDescription = name }) { Text(stringResource(R.string.choose_folder)) }
        if (folder != default) {
            TextButton(onClick = { onDefault(kind) }, modifier = Modifier.semantics { stateDescription = name }) { Text(stringResource(R.string.use_default_folder)) }
        }
    }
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
