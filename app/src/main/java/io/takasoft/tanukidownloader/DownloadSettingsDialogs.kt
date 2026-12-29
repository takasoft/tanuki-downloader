package io.takasoft.tanukidownloader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun ParallelDownloadsDialog(current: Int, onDismiss: () -> Unit, onSelect: (Int) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Parallel downloads") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("How many videos download at the same time. New downloads still start in the order you add them. " +
                    "Higher numbers can make YouTube slow down or block downloads.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DownloadViewModel.PARALLEL_RANGE.forEach { count ->
                        FilterChip(selected = count == current, onClick = { onSelect(count) },
                            label = { Text(count.toString()) })
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

/** The switch for starting waiting downloads by themselves. It is saved at once, so Done only closes the dialog. */
@Composable
internal fun StartOnWifiDialog(enabled: Boolean, onChange: (Boolean) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.start_on_wifi)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.start_on_wifi_text))
                PreviewSwitch(stringResource(R.string.start_on_wifi), enabled, onChange, "startOnWifiSetting")
                Text(stringResource(R.string.start_on_wifi_note), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.done)) } },
    )
}

/** What links do that open no preview. The choice is saved at once, so Done only closes the dialog. */
@Composable
internal fun NewLinksDialog(queueLinks: Boolean, startOnWifi: Boolean, onChange: (Boolean) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.new_links)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.new_links_text))
                Column(Modifier.selectableGroup()) {
                    Choice(stringResource(R.string.download_now), stringResource(R.string.download_now_text), !queueLinks) { onChange(false) }
                    Choice(stringResource(R.string.add_to_queue), stringResource(
                        if (startOnWifi) R.string.queue_links_text else R.string.queue_links_text_no_wifi), queueLinks) { onChange(true) }
                }
                Text(stringResource(R.string.new_links_note), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.done)) } },
    )
}

@Composable
private fun Choice(label: String, description: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onSelect).padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(label)
            Text(description, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * One switch per place a link can come from. Each change is saved at once, like the parallel
 * downloads choice, so Done only closes the dialog. Playlists and Mixes always open their review.
 */
@Composable
internal fun LinkPreviewsDialog(
    shared: Boolean,
    onShared: (Boolean) -> Unit,
    pasted: Boolean,
    onPasted: (Boolean) -> Unit,
    search: Boolean,
    onSearch: (Boolean) -> Unit,
    queueLinks: Boolean,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Link previews") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("A preview shows the video before you tap Download. With it off, a video " +
                    (if (queueLinks) "is added to the queue. " else "starts downloading right away. ") +
                    "You can change that under New links. Playlists always open their list first.")
                PreviewSwitch("Shared from other apps", shared, onShared, "previewSharedSetting")
                PreviewSwitch("Pasted or typed", pasted, onPasted, "previewPastedSetting")
                PreviewSwitch("\"Use this link\" in search", search, onSearch, "previewSearchSetting")
                Text("A video picked in the YouTube app comes back as a share.",
                    style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun PreviewSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit, tag: String) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 8.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}

/**
 * A friendly error with yt-dlp's own message behind a toggle, for troubleshooting. [report] builds
 * the text for Copy error details, so the person can send it on without retyping anything.
 */
@Composable
internal fun ErrorText(
    message: String,
    detail: String?,
    color: Color,
    modifier: Modifier = Modifier,
    report: (suspend () -> String)? = null,
) {
    var open by rememberSaveable(message, detail) { mutableStateOf(false) }
    var copied by remember(message, detail) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    Column(modifier) {
        Text(message, color = color, modifier = Modifier.testTag("errorMessage"))
        val showToggle = detail != null && detail != message
        if (showToggle || report != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (showToggle) {
                    TextButton(onClick = { open = !open }, contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.testTag("errorDetailsToggle")) {
                        Text(if (open) "Hide error details" else "Show error details", color = color)
                    }
                }
                if (report != null) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                clipboard.setText(AnnotatedString(report()))
                                copied = true
                            }
                        },
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.testTag("copyErrorDetails"),
                    ) {
                        Text(if (copied) "Copied" else "Copy error details", color = color)
                    }
                }
            }
        }
        if (open && detail != null) {
            SelectionContainer {
                Text(detail, color = color, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.testTag("errorDetail"))
            }
        }
    }
}

@Composable
internal fun SaveFoldersDialog(folders: SaveFolders, onDismiss: () -> Unit, onSave: (SaveFolders) -> Unit) {
    var audio by rememberSaveable { mutableStateOf(folders.audio) }
    var video by rememberSaveable { mutableStateOf(folders.video) }
    var videoRoot by rememberSaveable { mutableStateOf(folders.videoRoot) }
    val audioError = DownloadNames.folderError(audio.trim())
    val videoError = DownloadNames.folderError(video.trim())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save folders") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Downloads are saved here. Leave a subfolder blank to save directly in Music, Download, or Movies.")
                OutlinedTextField(
                    audio, { audio = it }, label = { Text("Music subfolder") }, singleLine = true,
                    isError = audioError != null, supportingText = audioError?.let { { Text(it) } },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Save videos in")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VideoRoot.entries.forEach { root ->
                        FilterChip(
                            selected = videoRoot == root, onClick = { videoRoot = root },
                            label = { Text(root.directory) },
                        )
                    }
                }
                OutlinedTextField(
                    video, { video = it }, label = { Text("${videoRoot.directory} subfolder") }, singleLine = true,
                    isError = videoError != null, supportingText = videoError?.let { { Text(it) } },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = {
                    audio = SaveFolders.DEFAULT_SUBFOLDER
                    video = SaveFolders.DEFAULT_SUBFOLDER
                    videoRoot = VideoRoot.DOWNLOAD
                }) { Text("Use defaults") }
            }
        },
        confirmButton = {
            TextButton(
                enabled = audioError == null && videoError == null,
                onClick = { onSave(SaveFolders(audio.trim(), video.trim(), videoRoot)) },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * Edits the title one playlist video is saved under, plus its artist and album tags. Blank artist or
 * album keeps what yt-dlp finds.
 */
@Composable
internal fun EditTagsDialog(
    initialTitle: String,
    initialArtist: String,
    initialAlbum: String,
    onDismiss: () -> Unit,
    onSave: (title: String, artist: String, album: String) -> Unit,
) {
    var title by rememberSaveable(initialTitle) { mutableStateOf(initialTitle) }
    var artist by rememberSaveable(initialArtist) { mutableStateOf(initialArtist) }
    var album by rememberSaveable(initialAlbum) { mutableStateOf(initialAlbum) }
    val error = DownloadNames.titleError(title)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit tags") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    title, { title = it }, label = { Text("Title") }, singleLine = true,
                    isError = error != null, modifier = Modifier.fillMaxWidth().testTag("editTitle"),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                OutlinedTextField(
                    artist, { artist = it }, label = { Text("Artist (optional)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("editArtist"),
                )
                OutlinedTextField(
                    album, { album = it }, label = { Text("Album (optional)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("editAlbum"),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = error == null, onClick = { onSave(title.trim(), artist.trim(), album.trim()) }) {
                Text("Save")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}