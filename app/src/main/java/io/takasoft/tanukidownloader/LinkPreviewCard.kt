package io.takasoft.tanukidownloader

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.FormatStyle

/**
 * The video a pasted or shared link points to. It shows whatever is known so far, so it opens at
 * once and fills in as the details arrive. The thumbnail sits beside the title rather than above it,
 * so the download choices and [LinkPreviewActions] below the card still fit on a phone screen.
 */
@Composable
internal fun LinkPreviewCard(
    preview: LinkPreview,
    kind: MediaKind,
    queued: Boolean,
    onThumbnailFailed: (url: String) -> Unit = {},
    report: (suspend (problem: Problem, detail: String?) -> String)? = null,
) {
    val site = remember(preview.url) { LinkParser.shownSite(preview.url) }
    // Another site has no quick first look, so a page that can't be read never gets a title.
    val siteIsTitle = preview.site != null && preview.title == null && !preview.loadingDetails
    Card(Modifier.fillMaxWidth().testTag("linkPreview")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                preview.thumbnailUrl?.let { RemoteThumbnail(it, 144.dp, stringResource(R.string.video_thumbnail), onThumbnailFailed) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(preview.title ?: site?.takeIf { siteIsTitle } ?: stringResource(R.string.loading_title), style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("previewTitle"))
                    // Some pages give the site's name as the channel.
                    for (line in listOfNotNull(preview.channel?.takeIf { it != site }, site?.takeUnless { siteIsTitle })) {
                        Text(line, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    val facts = listOfNotNull(
                        preview.durationSeconds?.let(LinkPreviews::duration),
                        preview.uploadDate?.let(::readableDate),
                    )
                    if (facts.isNotEmpty()) {
                        Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (preview.loadingDetails) {
                LinearProgressIndicator(Modifier.fillMaxWidth().testTag("previewLoading"))
                Text(stringResource(R.string.loading_details), style = MaterialTheme.typography.bodySmall)
            }
            preview.description?.let { Description(it) }
            (kind.takeIf { it in preview.savedKinds } ?: preview.savedKinds.firstOrNull())?.let { savedKind ->
                val words = rememberWords()
                Text(words.sentences(listOfNotNull(
                    words.text(if (savedKind == MediaKind.AUDIO) R.string.already_audio else R.string.already_video),
                    if (savedKind == kind) words.text(R.string.overwrite_to_repeat) else null,
                )), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            if (queued) {
                Text(stringResource(R.string.in_download_queue), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary)
            }
            preview.error?.let { error ->
                Column(Modifier.testTag("previewError")) {
                    ErrorText(error, preview.errorDetail, MaterialTheme.colorScheme.error,
                        report = report?.let { { it(error, preview.errorDetail) } })
                    if (preview.worthTrying) {
                        Text(stringResource(R.string.try_download_anyway), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

/**
 * Download, Add to queue, and Cancel for the open preview. They sit below the Video or Audio choice, quality, and
 * folder, so those are chosen first and nothing downloads until Download is tapped.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LinkPreviewActions(kind: MediaKind, onDownload: () -> Unit, onAddToQueue: () -> Unit, onCancel: () -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        // Wrapped buttons would touch each other without this.
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(onClick = onDownload, modifier = Modifier.testTag("previewDownload")) {
            Text(stringResource(if (kind == MediaKind.AUDIO) R.string.download_audio else R.string.download_video))
        }
        OutlinedButton(onClick = onAddToQueue, modifier = Modifier.testTag("addToQueue")) {
            Text(stringResource(R.string.add_to_queue))
        }
        TextButton(onClick = onCancel, modifier = Modifier.testTag("previewCancel")) { Text(stringResource(R.string.cancel)) }
    }
}

private fun readableDate(iso: String): String = try {
    LocalDate.parse(iso).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
} catch (e: DateTimeParseException) {
    iso
}

@Composable
private fun Description(text: String) {
    var expanded by rememberSaveable(text) { mutableStateOf(false) }
    var overflows by rememberSaveable(text) { mutableStateOf(false) }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        maxLines = if (expanded) Int.MAX_VALUE else 3,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow },
        modifier = Modifier.testTag("previewDescription"),
    )
    if (overflows || expanded) {
        TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp)) {
            Text(stringResource(if (expanded) R.string.show_less else R.string.show_more))
        }
    }
}

/** A small 16:9 thumbnail from the web, with a plain box until it loads or when it can't. */
@Composable
internal fun RemoteThumbnail(url: String, width: Dp, description: String?, onFailed: (url: String) -> Unit = {}) {
    BoxWithConstraints(
        Modifier.width(width).aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        val px = with(LocalDensity.current) { maxWidth.roundToPx() }
        var image by remember(url) { mutableStateOf(RemoteThumbnails.cached(url)) }
        LaunchedEffect(url, px) {
            if (image == null) image = RemoteThumbnails.load(url, px)
            if (image == null) onFailed(url)
        }
        image?.let {
            Image(it.asImageBitmap(), contentDescription = description, contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().testTag("previewThumbnail"))
        } ?: Box(Modifier.fillMaxSize())
    }
}
