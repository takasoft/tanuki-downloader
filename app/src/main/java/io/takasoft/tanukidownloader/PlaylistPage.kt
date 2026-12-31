package io.takasoft.tanukidownloader

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.drop

/** The header comes first in the list and the search second. */
private const val SEARCH_ITEM = 1

/**
 * A playlist's own page: what is in it, which songs are already saved, and which ones to download. The
 * choices live in the ViewModel. This only draws them.
 */
// Sticky headers are stable in later Compose releases and unchanged in use.
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PlaylistPage(
    playlist: PlaylistSelection,
    kind: MediaKind,
    quality: VideoQuality,
    /** The ViewModel's current search text, read synchronously. See [rememberSyncedFieldValue]. */
    liveQuery: () -> String,
    onQuery: (String) -> Unit,
    onToggle: (Int) -> Unit,
    onToggleShown: () -> Unit,
    onNewOnly: () -> Unit,
    onTags: (index: Int, title: String, artist: String, album: String) -> Unit,
    onKind: (MediaKind) -> Unit,
    onQuality: (VideoQuality) -> Unit,
    onClose: () -> Unit,
    onDownload: () -> Unit,
    onAddToQueue: () -> Unit,
) {
    val words = rememberWords()
    var editing by rememberSaveable { mutableStateOf<Int?>(null) }
    var leaving by rememberSaveable { mutableStateOf(false) }
    val list = rememberLazyListState()
    val selected = remember(playlist, kind) { playlist.selected(kind) }
    val named = remember(playlist, kind) { playlist.namedIndexed(kind).size }
    val shown = remember(playlist.entries, playlist.query) { playlist.shown() }
    // A phone on its side has no room for a fixed search bar, and with the keyboard open none for the bottom bar.
    val tall = LocalConfiguration.current.screenHeightDp >= 480
    val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    val leave = { if (playlist.changed(kind)) leaving = true else onClose() }
    BackHandler(onBack = leave)

    val query by rememberUpdatedState(playlist.query)
    LaunchedEffect(Unit) {
        // A new search starts at its first result, not wherever the longer list was. The first value is
        // skipped, so the position is kept when the page is rebuilt.
        snapshotFlow { query }.drop(1).collect { if (list.firstVisibleItemIndex > SEARCH_ITEM) list.scrollToItem(SEARCH_ITEM) }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(end = 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = leave) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
            }
            Text(playlist.title ?: stringResource(R.string.playlist), style = MaterialTheme.typography.titleLarge,
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("playlist"), state = list, contentPadding = PaddingValues(bottom = 8.dp)) {
            item { PlaylistHeader(playlist, kind) }
            val search: @Composable () -> Unit = {
                SearchBar(playlist, kind, liveQuery, onQuery, onToggleShown, onNewOnly)
            }
            if (tall) stickyHeader { search() } else item { search() }
            if (shown.isEmpty()) {
                item {
                    Text(stringResource(R.string.playlist_no_match), modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(shown, key = { it }, contentType = { "song" }) { index ->
                PlaylistRow(index, playlist.entries[index], checked = index in selected, saved = playlist.isSaved(index, kind),
                    enabled = playlist.canDownload(index, kind), file = playlist.entries[index].videoId?.let(playlist.pictures::get), onToggle = onToggle, onEdit = { editing = it })
            }
        }
        if (tall || !typing) {
            BottomBar(kind, quality, selected.size, named, hidden = selected.size - shown.count { it in selected },
                onKind, onQuality, onDownload, onAddToQueue)
        }
    }

    editing?.let { index ->
        playlist.entries.getOrNull(index)?.let { entry ->
            val name = entry.name(index, words)
            EditTagsDialog(name, entry.customArtist.orEmpty(), entry.customAlbum.orEmpty(),
                onDismiss = { editing = null }, onSave = { title, artist, album ->
                    // The app's own name for a song without a title must not end up in its file.
                    onTags(index, if (entry.title == null && title == name) entry.customTitle.orEmpty() else title, artist, album)
                    editing = null
                })
        }
    }
    if (leaving) {
        AlertDialog(
            onDismissRequest = { leaving = false },
            properties = roomyDialog(),
            title = { Text(stringResource(R.string.leave_playlist)) },
            text = { Text(stringResource(R.string.leave_playlist_text), Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.leave)) } },
            dismissButton = { TextButton(onClick = { leaving = false }) { Text(stringResource(R.string.stay)) } },
        )
    }
}

@Composable
private fun PlaylistHeader(playlist: PlaylistSelection, kind: MediaKind) {
    val songs = pluralStringResource(R.plurals.playlist_songs, playlist.entries.size, playlist.entries.size)
    val length = playlist.totalSeconds?.let { lengthText(it) + if (playlist.totalIsPartial) "+" else "" }
    val saved = playlist.entries.indices.count { playlist.isSaved(it, kind) }
    val gone = playlist.entries.count { it.url == null }
    val status = listOfNotNull(
        if (saved > 0) stringResource(R.string.playlist_saved, saved) else null,
        if (gone > 0) stringResource(R.string.playlist_unavailable, gone) else null,
    )
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            // YouTube uses the first video's picture as the cover too. The address is made from its ID.
            playlist.entries.firstNotNullOfOrNull { it.videoId }?.let {
                RemoteThumbnail(LinkPreviews.thumbnailUrl(it, TestHooks.previewBase), 120.dp, description = null)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                playlist.channel?.let {
                    Text(it, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Text(listOfNotNull(songs, length).joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
                if (status.isNotEmpty()) {
                    Text(status.joinToString(" · "), style = MaterialTheme.typography.bodyMedium,
                        color = if (saved > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        for (note in listOfNotNull(
            if (playlist.capped) stringResource(R.string.playlist_mix_note, playlist.entries.size) else null,
            if (saved > 0 && playlist.tagName != null) stringResource(if (playlist.overwrite) R.string.playlist_overwrite_note else R.string.playlist_saved_note) else null,
        )) {
            Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** `2 h 38 min`, or `4 min` below an hour. */
@Composable
private fun lengthText(seconds: Long): String {
    val minutes = ((seconds + 30) / 60).coerceAtLeast(1)
    return if (minutes >= 60) stringResource(R.string.length_hours, minutes / 60, minutes % 60)
        else stringResource(R.string.length_minutes, minutes)
}

/** Search and the buttons for many songs at once, which say so when they only change the ones a search shows. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchBar(
    playlist: PlaylistSelection,
    kind: MediaKind,
    liveQuery: () -> String,
    onQuery: (String) -> Unit,
    onToggleShown: () -> Unit,
    onNewOnly: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val field = rememberSyncedFieldValue(playlist.query, liveQuery)
    val searching = playlist.query.isNotBlank()
    val allSelected = remember(playlist, kind) { playlist.allShownSelected(kind) }
    val selectable = remember(playlist, kind) { playlist.shownAvailable(kind).isNotEmpty() }
    // Without overwrite, "Select all" already means the new ones.
    val newOnly = playlist.overwrite && remember(playlist, kind) { playlist.entries.indices.any { playlist.isSaved(it, kind) } }
    // Rows scroll beneath it, so it needs its own background.
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp)) {
        OutlinedTextField(
            field.value,
            onValueChange = { next -> field.edit(next, liveQuery) { onQuery(it.text) } },
            label = { Text(stringResource(R.string.playlist_search)) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = if (playlist.query.isEmpty()) null else {
                { IconButton(onClick = { onQuery("") }) { Icon(Icons.Default.Clear, contentDescription = stringResource(R.string.clear_search)) } }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            modifier = Modifier.fillMaxWidth().testTag("playlistSearch"),
        )
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            TextButton(onClick = onToggleShown, enabled = selectable) {
                Text(stringResource(when {
                    searching && allSelected -> R.string.clear_shown
                    searching -> R.string.select_shown
                    allSelected -> R.string.clear_all
                    else -> R.string.select_all
                }))
            }
            if (newOnly) TextButton(onClick = onNewOnly) { Text(stringResource(R.string.new_only)) }
        }
    }
}

@Composable
private fun PlaylistRow(
    index: Int,
    entry: PlaylistEntry,
    checked: Boolean,
    saved: Boolean,
    /** Whether the song can be downloaded, which a saved one only can with overwrite on. */
    enabled: Boolean,
    /** The song's saved file, whose own picture is shown. */
    file: Uri?,
    onToggle: (Int) -> Unit,
    onEdit: (Int) -> Unit,
) {
    val available = entry.url != null
    val title = entry.name(index, rememberWords())
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    // Large text needs the row's full width, so the picture moves above it.
    val stacked = LocalDensity.current.fontScale >= 1.5f
    val picture = @Composable { EntryThumbnail(file, entry.videoId, 72.dp) }
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle(index) })
            .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Text("${index + 1}", style = MaterialTheme.typography.bodySmall, color = muted, textAlign = TextAlign.End,
            modifier = Modifier.widthIn(min = 20.dp))
        if (!stacked) picture()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (stacked) picture()
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 2,
                overflow = TextOverflow.Ellipsis, color = if (available) LocalContentColor.current else muted)
            val facts = listOfNotNull(entry.customArtist ?: entry.channel, entry.customAlbum, entry.durationSeconds?.let(LinkPreviews::duration))
            if (facts.isNotEmpty()) {
                Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = muted, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
            }
            if (saved || !available) {
                Text(stringResource(if (available) R.string.saved else R.string.unavailable), style = MaterialTheme.typography.labelMedium,
                    color = if (available) MaterialTheme.colorScheme.primary else muted)
            }
        }
        // The tags of a file that is already saved can't be edited here.
        if (enabled) {
            IconButton(onClick = { onEdit(index) }) {
                Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.edit_tags_for, title),
                    tint = if (entry.edited) MaterialTheme.colorScheme.primary else muted)
            }
        }
    }
}

/**
 * The format, how many songs are checked, Add to queue, and Download. [hidden] of the checked ones don't match the
 * search. With none checked, the button can still give the [named] saved songs the playlist's name.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BottomBar(
    kind: MediaKind,
    quality: VideoQuality,
    selected: Int,
    named: Int,
    hidden: Int,
    onKind: (MediaKind) -> Unit,
    onQuality: (VideoQuality) -> Unit,
    onDownload: () -> Unit,
    onAddToQueue: () -> Unit,
) {
    val count = if (hidden > 0) stringResource(R.string.playlist_selected_hidden, selected, hidden)
        else stringResource(R.string.playlist_selected, selected)
    val actions: @Composable (Modifier) -> Unit = { modifier ->
        FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = onAddToQueue, enabled = selected > 0, modifier = Modifier.testTag("playlistAddToQueue")) {
                Text(stringResource(R.string.add_to_queue))
            }
            Button(onClick = onDownload, enabled = selected + named > 0, modifier = Modifier.testTag("playlistDownload")) {
                Text(when {
                    selected > 0 -> stringResource(R.string.playlist_download_count, selected)
                    named > 0 -> stringResource(R.string.playlist_add_name)
                    else -> stringResource(R.string.download)
                })
            }
        }
    }
    Surface(tonalElevation = 3.dp) {
        // One line on a phone on its side, where height is scarce. Large text needs a second one.
        if (LocalConfiguration.current.screenWidthDp >= 600) {
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                FormatPicker(kind, quality, onKind, onQuality)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(count, modifier = Modifier.align(Alignment.CenterVertically))
                    actions(Modifier)
                }
            }
        } else {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    FormatPicker(kind, quality, onKind, onQuality)
                    Text(count, modifier = Modifier.align(Alignment.CenterVertically))
                }
                actions(Modifier.fillMaxWidth())
            }
        }
    }
}

/** Format and quality in one menu. It is the same setting as on the main screen, so the choice is remembered. */
@Composable
private fun FormatPicker(kind: MediaKind, quality: VideoQuality, onKind: (MediaKind) -> Unit, onQuality: (VideoQuality) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, contentPadding = PaddingValues(start = 16.dp, end = 8.dp)) {
            Text(formatText(kind, quality), modifier = Modifier.weight(1f, fill = false))
            Icon(Icons.Default.ArrowDropDown, contentDescription = stringResource(R.string.change_format))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val options = listOf(MediaKind.AUDIO to null) + VideoQuality.entries.map { MediaKind.VIDEO to it }
            for ((optionKind, optionQuality) in options) {
                val current = optionKind == kind && (optionQuality == null || optionQuality == quality)
                DropdownMenuItem(
                    text = { Text(formatText(optionKind, optionQuality ?: quality)) },
                    trailingIcon = if (current) { { Icon(Icons.Default.Check, contentDescription = null) } } else null,
                    modifier = Modifier.semantics { selected = current },
                    onClick = {
                        onKind(optionKind)
                        optionQuality?.let(onQuality)
                        open = false
                    },
                )
            }
        }
    }
}

@Composable
private fun formatText(kind: MediaKind, quality: VideoQuality): String =
    if (kind == MediaKind.AUDIO) stringResource(R.string.format_audio)
    else stringResource(R.string.format_video, rememberWords().quality(quality))
