package io.takasoft.tanukidownloader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

/**
 * Holds a text field's value in Compose state while the ViewModel keeps its own copy of the text.
 *
 * Keyboards for Japanese, Chinese, and many other languages edit a composing region (the underlined
 * text the keyboard is still converting, such as "y" on the way to "よ"). Only a [TextFieldValue] that
 * the field owns synchronously keeps that region. Feeding the field from a collected StateFlow
 * instead hands it the previous frame's text without the region, and the keyboard then treats the
 * pending letters as finished.
 *
 * [text] is the collected copy and may lag a frame behind. [liveText] reads the ViewModel's current
 * value directly. Keyboard edits reach the ViewModel synchronously, so the two only differ when the
 * ViewModel changed the text itself, for example clearing the box after a download starts or
 * accepting a shared link. Only then is the field replaced, with the cursor at the end. Edits must go
 * through [edit], because the ViewModel can also change the text inside the edit's own call.
 */
@Composable
internal fun rememberSyncedFieldValue(text: String, liveText: () -> String): MutableState<TextFieldValue> {
    val field = remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    LaunchedEffect(text) {
        val live = liveText()
        if (live != field.value.text) field.value = TextFieldValue(live, TextRange(live.length))
    }
    return field
}

/**
 * Shows a keyboard edit, sends changed text to the ViewModel with [send], then adopts whatever text
 * the ViewModel holds afterwards.
 *
 * The read-back matters when the ViewModel replaces the text during [send]. A pasted link is queued
 * and the box cleared inside the same call, so the collected state goes from "" to "" and never
 * shows the link. The [LaunchedEffect] in [rememberSyncedFieldValue] then has no change to react to,
 * and without this the box would keep showing a link the ViewModel no longer has. Pressing Download
 * would then check the ViewModel's empty text and report a missing link.
 */
internal fun MutableState<TextFieldValue>.edit(next: TextFieldValue, liveText: () -> String, send: (TextFieldValue) -> Unit) {
    val before = value.text
    value = next
    if (next.text == before) return
    send(next)
    val live = liveText()
    if (live != next.text) value = TextFieldValue(live, TextRange(live.length))
}
