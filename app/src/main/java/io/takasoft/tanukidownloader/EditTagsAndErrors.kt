package io.takasoft.tanukidownloader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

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