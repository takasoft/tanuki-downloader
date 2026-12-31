package io.takasoft.tanukidownloader

import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

/**
 * One download in the queue: its picture, title, artist, and what is known about the file. The file
 * name, folder, and link open with a tap, so the entry stays short in a long list.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DownloadEntry(
    item: DownloadItem,
    onCancel: () -> Unit,
    onRemove: () -> Unit,
    onRetry: () -> Unit,
    onConvert: () -> Unit,
    onPlay: (MediaStoreSaver.Saved) -> Unit,
    onShare: (MediaStoreSaver.Saved) -> Unit,
    errorReport: ErrorReporter,
    startOnWifi: Boolean = true,
    onStart: () -> Unit = {},
) {
    val context = LocalContext.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    // Finished items show when they ended, which matters once the history spans days.
    val time = item.finishedAt.takeIf { item.finished }?.let {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it))
    }
    val items = pluralStringResource(R.plurals.playlist_items, item.itemCount, item.itemCount)
    val facts = EntryDetails.facts(item, size = { Formatter.formatShortFileSize(context, it) }, items = { items })
    // A plain tap handler, because a clickable card would be read out as one long button. The arrow
    // does the same for TalkBack and keyboards.
    Card(Modifier.fillMaxWidth().testTag("download-${item.id}")
        .pointerInput(Unit) { detectTapGestures { expanded = !expanded } }) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                EntryThumbnail(item.thumbnailFile, item.thumbnailVideoId)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(EntryDetails.title(item), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                        maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                    EntryDetails.artist(item)?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    for (line in listOf(facts, listOfNotNull(item.source?.let { sourceName(it) }, time))) {
                        if (line.isNotEmpty()) {
                            Text(line.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            if (!item.finished && item.phase != Phase.Queued && item.phase != Phase.Waiting) {
                if (item.progress >= 0f) {
                    LinearProgressIndicator(progress = { item.progress / 100f }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            // "Saved to <folder>" is in the details. Every other status matters right away.
            val saved = item.saved
            if (item.phase == Phase.Waiting) {
                Text(waitingStatus(item, startOnWifi), style = MaterialTheme.typography.bodyMedium)
            } else if (item.status.isNotEmpty() &&
                (saved == null || item.phase != Phase.Done || !item.status.startsWith(DownloadViewModel.SAVED_TO))) {
                Text(item.status, style = MaterialTheme.typography.bodyMedium)
            }
            for ((count, text) in listOf(item.namedCount to R.plurals.playlist_named, item.unnamedCount to R.plurals.playlist_unnamed)) {
                if (count > 0) Text(pluralStringResource(text, count, count), style = MaterialTheme.typography.bodyMedium)
            }
            item.error?.let { error ->
                ErrorText(error, item.errorDetail, MaterialTheme.colorScheme.error, report = {
                    val format = formatName(item.kind, item.videoQuality)
                    errorReport(error, item.errorDetail, item.url,
                        if (item.itemCount == 1) format else "$format playlist · ${item.itemCount} items", item.errorStep, item.finishedAt)
                })
            }
            if (saved != null && item.fileMissing) {
                Text("File missing", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (line in listOfNotNull(
                        saved?.let { stringResource(R.string.detail_file, it.displayName) },
                        saved?.let { stringResource(R.string.detail_folder, it.location) },
                        saved?.resolution?.let { stringResource(R.string.detail_resolution, it) },
                        stringResource(R.string.detail_link, item.url),
                    )) Text(line, style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    // Buttons grow with the font size, and would touch each other without this.
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (item.phase == Phase.Waiting) Button(onClick = onStart) { Text(stringResource(R.string.start)) }
                    if (item.phase == Phase.Queued || item.phase == Phase.Waiting) {
                        OutlinedButton(onClick = onRemove) { Text("Remove") }
                    } else if (item.canCancel) {
                        OutlinedButton(onClick = onCancel) { Text("Cancel") }
                    }
                    if (saved != null && !item.fileMissing) {
                        Button(onClick = { onPlay(saved) }) { Text(stringResource(R.string.play)) }
                        OutlinedButton(onClick = { onShare(saved) }) { Text("Share") }
                    }
                    if (item.canConvert) {
                        OutlinedButton(onClick = onConvert) {
                            Text(stringResource(if (item.itemCount > 1) R.string.convert_all_to_audio else R.string.convert_to_audio))
                        }
                    }
                    if (item.finished) {
                        if (item.canRetry) OutlinedButton(onClick = onRetry) { Text("Retry") }
                        TextButton(onClick = onRemove) { Text("Remove") }
                    }
                }
                IconButton(onClick = { expanded = !expanded }) {
                    Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = stringResource(if (expanded) R.string.hide_details else R.string.show_details))
                }
            }
        }
    }
}

/** What a waiting item waits for, and how much of a playlist is already done. */
@Composable
private fun waitingStatus(item: DownloadItem, startOnWifi: Boolean): String {
    val reason = stringResource(when {
        !startOnWifi -> R.string.waiting_for_start
        // Added on Wi-Fi, so that connection doesn't start it.
        item.heldOn != null -> R.string.waiting_for_next_wifi
        else -> R.string.waiting_for_wifi
    })
    val done = item.savedCount + item.skippedCount
    return if (done == 0) reason else reason + " " + stringResource(R.string.waiting_done, done, item.itemCount)
}

@Composable
private fun sourceName(source: LinkSource) = stringResource(when (source) {
    LinkSource.SHARED -> R.string.source_shared
    LinkSource.PASTED -> R.string.source_pasted
    LinkSource.SEARCH -> R.string.source_search
    LinkSource.CONVERTED -> R.string.source_converted
})

/** Every small picture is loaded for this width, so the queue and a playlist's page share them. */
private val THUMBNAIL_WIDTH = 88.dp

/**
 * A video's picture, or a plain sign until it loads and when there is none. Lists only build entries
 * that are on screen, so only those load one. TalkBack skips it, because the title is next to it.
 */
@Composable
internal fun EntryThumbnail(file: Uri?, videoId: String?, width: Dp = THUMBNAIL_WIDTH) {
    val context = LocalContext.current
    Box(
        Modifier.width(width).aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.outlineVariant),
        contentAlignment = Alignment.Center,
    ) {
        val pixels = with(LocalDensity.current) { THUMBNAIL_WIDTH.roundToPx() }
        // Kept while a better one loads, so the picture doesn't blink when the download is saved.
        var image by remember { mutableStateOf(EntryThumbnails.cached(file, videoId)) }
        LaunchedEffect(file, videoId, pixels) {
            EntryThumbnails.load(context.applicationContext, file, videoId, pixels, pixels * 9 / 16)?.let { image = it }
        }
        image?.let {
            Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } ?: Icon(Icons.Default.PlayArrow, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Scrolls to the entry of [id] unless all of it is on screen already. */
internal suspend fun LazyListState.showEntry(downloads: List<DownloadItem>, id: String) {
    val index = downloads.asReversed().indexOfFirst { it.id == id }
    if (index < 0) return
    // The entry was added just now, so wait until the list has laid it out.
    repeat(2) { withFrameNanos {} }
    val entry = layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }
    val end = layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding
    if (entry != null && entry.offset >= 0 && entry.offset + entry.size <= end) return
    // The link box and the queue's heading come first, and sometimes news about an update. The newest entry shows
    // below its heading.
    val before = (layoutInfo.totalItemsCount - downloads.size).coerceAtLeast(2)
    scrollToItem(if (index == 0) before - 1 else index + before)
}
