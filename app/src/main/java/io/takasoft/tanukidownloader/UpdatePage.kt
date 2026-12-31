package io.takasoft.tanukidownloader

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import java.util.Date

/**
 * News about [release] on the main screen: that it is there and its main changes, or how far its update is. A tap opens
 * the page with everything else.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UpdateBanner(state: UpdateState, release: Release, onOpen: () -> Unit, onUpdate: () -> Unit, onSkip: () -> Unit) {
    val step = state.step
    val details = stringResource(R.string.show_whats_new)
    Card(
        onClick = onOpen,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer),
        modifier = Modifier.fillMaxWidth().testTag("updateBanner").semantics { onClick(label = details, action = null) },
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(when (step) {
                null -> stringResource(R.string.update_available, release.version)
                is UpdateStep.Downloading, is UpdateStep.Checking -> stringResource(R.string.update_downloading, release.version)
                is UpdateStep.Waiting -> stringResource(R.string.update_waiting_short)
                is UpdateStep.Failed -> stringResource(R.string.update_failed, release.version)
                is UpdateStep.Installing -> stringResource(R.string.update_installing, release.version)
                is UpdateStep.Ready, is UpdateStep.NeedsPermission, is UpdateStep.Allowing -> stringResource(R.string.update_ready, release.version)
            }, style = MaterialTheme.typography.titleMedium)
            if (step == null) {
                if (release.test) Text(stringResource(R.string.test_version), style = MaterialTheme.typography.labelLarge)
                val changes = remember(state.releases, release, state.tests) { Releases.highlights(state.notesFor(release)) }
                changes.forEach {
                    Text(english("• $it"), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (step is UpdateStep.Downloading) Progress(step)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (step) {
                    null -> {
                        TextButton(onClick = onUpdate) { Text(updateLabel(release)) }
                        TextButton(onClick = onSkip) { Text(stringResource(R.string.skip_version)) }
                    }
                    is UpdateStep.Failed -> TextButton(onClick = onUpdate) { Text(stringResource(R.string.try_again)) }
                    is UpdateStep.Ready -> TextButton(onClick = onUpdate) { Text(stringResource(R.string.install)) }
                    else -> TextButton(onClick = onOpen) { Text(stringResource(R.string.show_details)) }
                }
            }
        }
    }
}

/** The page of a new version, of what an update brought, or of the recent versions. See [VersionPage]. */
@Composable
internal fun AppVersionPage(
    page: VersionPage,
    state: UpdateState,
    onUpdate: (Release) -> Unit,
    onSkip: (Release) -> Unit,
    onCancel: () -> Unit,
    onCheck: () -> Unit,
    /** Tells whether the update's page is on screen, because the app only installs then. */
    onAttend: (Boolean) -> Unit,
    onLink: (String) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)
    if (page == VersionPage.UPDATE) {
        val attend by rememberUpdatedState(onAttend)
        LifecycleStartEffect(Unit) {
            attend(true)
            onStopOrDispose { attend(false) }
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(end = 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
            }
            Text(stringResource(if (page == VersionPage.UPDATE) R.string.app_update else R.string.whats_new),
                style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            when (page) {
                VersionPage.UPDATE -> {
                    val release = state.offered
                    if (release == null) item { Text(stringResource(R.string.up_to_date)) }
                    else {
                        item(key = "actions") { UpdateActions(state, release, onUpdate, onSkip, onCancel) }
                        notes(state.notesFor(release), onLink)
                    }
                }
                VersionPage.NEWS -> {
                    item {
                        Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.updated_to, BuildConfig.VERSION_NAME))
                            Button(onClick = onClose) { Text(stringResource(R.string.done)) }
                        }
                    }
                    notes(state.newsNotes, onLink)
                }
                VersionPage.HISTORY -> {
                    if (state.history.isEmpty()) item { MissingNotes(state.check, onCheck) }
                    notes(state.history, onLink)
                }
            }
        }
    }
}

/** Where the update stands and what the user can do about it. It comes first, so long notes never hide it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UpdateActions(state: UpdateState, release: Release, onUpdate: (Release) -> Unit, onSkip: (Release) -> Unit, onCancel: () -> Unit) {
    val step = state.step
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val update = { onUpdate(release) }
    @Composable fun Says(text: String, color: Color = Color.Unspecified) =
        Text(text, color = color, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    @Composable fun Buttons(content: @Composable () -> Unit) =
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    @Composable fun Cancel() = OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }

    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.update_available, release.version), style = MaterialTheme.typography.titleMedium)
        if (release.test) Text(stringResource(R.string.test_version), color = MaterialTheme.colorScheme.primary)
        Text(stringResource(R.string.update_from, BuildConfig.VERSION_NAME), color = muted)
        if (step !is UpdateStep.Installing) Text(stringResource(R.string.update_closes))
        when (step) {
            null -> Buttons {
                Button(onClick = update) { Text(updateLabel(release)) }
                if (state.skipped != release.version) {
                    TextButton(onClick = { onSkip(release) }) { Text(stringResource(R.string.skip_version)) }
                }
            }
            is UpdateStep.Downloading -> {
                Progress(step)
                Buttons { Cancel() }
            }
            is UpdateStep.Checking -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Says(stringResource(R.string.update_checking))
            }
            is UpdateStep.Waiting -> {
                Says(stringResource(R.string.update_waiting))
                Buttons { Cancel() }
            }
            is UpdateStep.Ready -> {
                Says(stringResource(if (step.declined) R.string.update_declined else R.string.update_ready, release.version))
                Buttons {
                    Button(onClick = update) { Text(stringResource(R.string.install)) }
                    Cancel()
                }
            }
            is UpdateStep.NeedsPermission, is UpdateStep.Allowing -> {
                val refused = step is UpdateStep.NeedsPermission && step.refused
                Says(stringResource(if (refused) R.string.update_permission_refused else R.string.update_permission))
                Buttons {
                    Button(onClick = update, enabled = step is UpdateStep.NeedsPermission) { Text(stringResource(R.string.open_android_settings)) }
                    Cancel()
                }
            }
            is UpdateStep.Installing -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Says(stringResource(R.string.update_installing, release.version))
            }
            is UpdateStep.Failed -> {
                Says(problemText(step.problem), MaterialTheme.colorScheme.error)
                step.detail?.let { Text(it, color = muted, style = MaterialTheme.typography.bodySmall) }
                Buttons {
                    Button(onClick = update) { Text(stringResource(R.string.try_again)) }
                    Cancel()
                }
            }
        }
        HorizontalDivider(Modifier.padding(top = 8.dp))
    }
}

/** The size is always on the button, because the download may use mobile data. */
@Composable
private fun updateLabel(release: Release) =
    stringResource(R.string.update_with_size, Formatter.formatShortFileSize(LocalContext.current, release.file?.size ?: 0))

@Composable
private fun Progress(step: UpdateStep.Downloading) {
    val context = LocalContext.current
    val size = step.release.file?.size ?: return
    LinearProgressIndicator(progress = { step.bytes.toFloat() / size }, modifier = Modifier.fillMaxWidth())
    Text(stringResource(R.string.update_progress, Formatter.formatShortFileSize(context, step.bytes), Formatter.formatShortFileSize(context, size)))
}

/** The history without any saved notes. They are only loaded when the user asks for them. */
@Composable
private fun MissingNotes(check: UpdateCheck?, onCheck: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.notes_missing))
        check?.problem?.let {
            Text(problemText(it, check.until), color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        val loading = check?.running == true
        OutlinedButton(onClick = onCheck, enabled = !loading) { Text(stringResource(if (loading) R.string.loading else R.string.load_notes)) }
    }
}

private fun LazyListScope.notes(releases: List<Release>, onLink: (String) -> Unit) = items(releases, key = { it.version }) { release ->
    Column(Modifier.fillMaxWidth().padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(release.version, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { heading() })
        if (release.test) Text(stringResource(R.string.test_version), style = MaterialTheme.typography.labelLarge)
        val blocks = remember(release.notes) { NotesMarkdown.parse(release.notes) }
        if (blocks.isEmpty()) Text(stringResource(R.string.notes_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        blocks.forEach { NoteBlockView(it, onLink) }
    }
}

@Composable
private fun NoteBlockView(block: NoteBlock, onLink: (String) -> Unit) {
    val text = styled(block.spans, MaterialTheme.colorScheme.primary, onLink)
    when (block) {
        is NoteBlock.Heading -> Text(text, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 4.dp).semantics { heading() })
        is NoteBlock.Paragraph -> Text(text)
        is NoteBlock.Bullet -> Row(Modifier.padding(start = 16.dp * block.depth), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(block.marker)
            Text(text, Modifier.weight(1f))
        }
        is NoteBlock.Code -> Text(text, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(8.dp))
    }
}

/** The notes are written in English, whatever language the phone uses. Screen readers need to know. */
private val English = SpanStyle(localeList = LocaleList("en"))

private fun english(text: String) = AnnotatedString(text, English)

private fun styled(spans: List<NoteSpan>, linkColor: Color, onLink: (String) -> Unit) = buildAnnotatedString {
    withStyle(English) {
        for (span in spans) {
            val style = SpanStyle(fontWeight = if (span.bold) FontWeight.Bold else null, fontFamily = if (span.code) FontFamily.Monospace else null)
            val link = span.link
            if (link == null) withStyle(style) { append(span.text) }
            else withLink(LinkAnnotation.Url(link, TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline))) { onLink(link) }) {
                withStyle(style) { append(span.text) }
            }
        }
    }
}

/** What went wrong in plain words. [until] is when GitHub answers again. */
@Composable
internal fun problemText(problem: UpdateProblem, until: Long? = null): String = when (problem) {
    UpdateProblem.OFFLINE -> stringResource(R.string.problem_offline)
    UpdateProblem.LIMIT -> if (until == null) stringResource(R.string.problem_limit)
        else stringResource(R.string.problem_limit_until, DateFormat.getTimeFormat(LocalContext.current).format(Date(until)))
    UpdateProblem.SERVER -> stringResource(R.string.problem_server)
    UpdateProblem.WITHDRAWN -> stringResource(R.string.problem_withdrawn)
    UpdateProblem.WRONG_HOST -> stringResource(R.string.problem_host)
    UpdateProblem.DAMAGED -> stringResource(R.string.problem_damaged)
    UpdateProblem.NOT_THIS_APP -> stringResource(R.string.problem_not_this_app)
    UpdateProblem.NO_SPACE -> stringResource(R.string.problem_space)
    UpdateProblem.DECLINED -> stringResource(R.string.update_declined)
    UpdateProblem.ANDROID -> stringResource(R.string.problem_android)
}
