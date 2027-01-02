package io.takasoft.tanukidownloader

import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.AnnotatedString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Japanese and similar keyboards type into a composing region: "y" stays underlined until "o"
 * turns it into "よ". These tests drive the download screen's text fields through the same
 * [InputConnection] calls such a keyboard makes, with the screen fed from a collected StateFlow as in
 * the app. Before the fix, the first composing letter restarted the input session, so "yo" became
 * "y" followed by a separate "o".
 */
@RunWith(AndroidJUnit4::class)
class ComposingInputTest {
    @get:Rule(order = 0)
    val compose = createAndroidComposeRule<ComponentActivity>()

    // Inside the Compose rule, so a failed test's screenshot is taken while its screen is still open.
    @get:Rule(order = 1) val artifacts = FailureArtifacts(InstrumentationRegistry.getInstrumentation())

    private val state = MutableStateFlow(UiState())
    private val composingEdits = mutableListOf<Boolean>()
    private val searches = mutableListOf<String>()
    private lateinit var view: View

    private fun showScreen(
        onUrlChange: (String, Boolean, LinkInput.Before) -> Unit = { text, composing, _ ->
            composingEdits += composing
            state.update { it.copy(url = text) }
        },
        onDownload: () -> Unit = {},
        onDownloadPreview: () -> Unit = {},
    ) {
        // The device's own keyboard would also see these edits and finish compositions it did not
        // start. This flag keeps it away, so the test's connection is the only keyboard.
        compose.runOnUiThread { compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM) }
        compose.setContent {
            view = LocalView.current
            val collected by state.collectAsState()
            DownloaderScreen(
                state = collected,
                live = { state.value },
                scroll = rememberLazyListState(),
                onUrlChange = onUrlChange,
                onSearch = { searches += it }, onKind = {}, onVideoQuality = {},
                onTitle = { title -> state.update { it.copy(title = title) } },
                onDownload = onDownload, onCancelDownload = {}, onRemoveDownload = {}, onCancelPreview = {},
                onClearFinished = {}, onPlay = {}, onShare = {}, onOverwrite = {},
                onDownloadPreview = onDownloadPreview,
            )
        }
    }

    /** Focuses the field and returns a connection like the one the keyboard holds, plus its settings. */
    private fun connect(tag: String): Pair<InputConnection, EditorInfo> {
        compose.onNodeWithTag(tag).performScrollTo().performClick()
        compose.waitForIdle()
        val info = EditorInfo()
        val connection = compose.runOnUiThread { view.onCreateInputConnection(info) }
        return checkNotNull(connection) { "no input session for $tag" } to info
    }

    /** Types romaji one letter at a time, letting the screen recompose between letters. */
    private fun composeKana(connection: InputConnection, steps: List<String>) {
        steps.forEach { step ->
            compose.runOnUiThread { connection.setComposingText(step, 1) }
            compose.waitForIdle()
        }
        compose.runOnUiThread { connection.finishComposingText() }
        compose.waitForIdle()
    }

    private fun hasEditableText(text: String) =
        SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(text))

    private fun imeOptionsNow(): Int = EditorInfo().also { info ->
        compose.runOnUiThread { view.onCreateInputConnection(info) }
    }.imeOptions

    @Test
    fun linkBoxKeepsTheComposingLetter() {
        showScreen()
        val (connection, info) = connect("url")

        composeKana(connection, listOf("y", "よ"))

        assertEquals("よ", state.value.url)
        compose.onNodeWithTag("url").assert(hasEditableText("よ"))
        // The keyboard settings must not change once there is text, or the keyboard restarts.
        assertEquals(info.imeOptions, imeOptionsNow())
        assertEquals("both letters arrive as composing text", listOf(true, true), composingEdits)
    }

    @Test
    fun linkBoxConvertsKanjiAndThenSearches() {
        showScreen()
        val (connection, _) = connect("url")

        composeKana(connection, listOf("k", "か", "かw", "かわ", "かわい", "可愛い"))
        compose.runOnUiThread { connection.commitText("ねこ", 1) }
        compose.waitForIdle()

        assertEquals("可愛いねこ", state.value.url)
        compose.onNodeWithTag("primaryAction").assertTextEquals("Search YouTube")
        compose.onNodeWithTag("url").performImeAction()
        assertEquals(listOf("可愛いねこ"), searches)
    }

    @Test
    fun committedLinkReachesTheViewModelAsAPaste() {
        showScreen()
        val (connection, _) = connect("url")
        val link = "https://youtu.be/dQw4w9WgXcQ"

        compose.runOnUiThread { connection.commitText(link, 1) }
        compose.waitForIdle()

        // Not composing, so the ViewModel's paste detection can open the preview once.
        assertEquals(listOf(false), composingEdits)
        assertEquals(link, state.value.url)
        compose.onNodeWithTag("primaryAction").assertTextEquals("Preview")
    }

    @Test
    fun viewModelChangesReplaceTheBoxText() {
        showScreen()
        val (connection, _) = connect("url")
        composeKana(connection, listOf("y", "よ"))

        // For example, the box is cleared after a download starts.
        state.update { it.copy(url = "") }
        compose.waitForIdle()

        compose.onNodeWithTag("url").assert(hasEditableText(""))
    }

    /**
     * A pasted link opens its preview and queues nothing. Only the preview's Download button queues
     * it, once, and then the box is empty.
     *
     * The callbacks below do what [DownloadViewModel.editUrl], [DownloadViewModel.start], and
     * [DownloadViewModel.downloadPreview] do. The earlier bug report still applies: a pasted YouTube
     * Music link must reach the box clean, and the box must end up empty after Download, so no
     * button ever checks stale text.
     */
    @Test
    fun pastedLinkOpensAPreviewAndOnlyItsDownloadButtonQueuesIt() {
        val queued = mutableListOf<String>()
        fun start() = when (val link = LinkParser.parse(state.value.url)) {
            is LinkResult.Invalid -> state.update { it.copy(error = link.reason) }
            is LinkResult.Valid -> state.update {
                val id = checkNotNull(LinkParser.videoId(link.url))
                if (it.preview?.videoId == id) it else it.copy(preview = LinkPreview(link.url, id, title = "Fixture title"))
            }
        }
        showScreen(
            onUrlChange = { text, composing, before ->
                val old = state.value.url
                state.update { it.copy(url = text, error = null) }
                if (!composing && LinkInput.pastedLink(old, text, before)) start()
            },
            onDownload = { start() },
            onDownloadPreview = {
                state.value.preview?.let { preview -> queued += preview.url }
                state.update { it.copy(url = "", preview = null) }
            },
        )
        val (connection, _) = connect("url")

        // As copied from the YouTube Music app's share sheet, with a zero-width space and a newline.
        compose.runOnUiThread {
            connection.commitText("\u200Bhttps://music.youtube.com/watch?v=2MHsDNV9lgY&si=AbCdEf123\n", 1)
        }
        compose.waitForIdle()

        assertEquals("nothing downloads before Download is tapped", emptyList<String>(), queued)
        assertEquals("2MHsDNV9lgY", state.value.preview?.videoId)
        compose.onNodeWithTag("previewTitle").assertTextEquals("Fixture title")
        compose.onNodeWithTag("primaryAction").assertDoesNotExist()

        // The keyboard's Go key with the preview open doesn't queue anything either.
        compose.onNodeWithTag("url").performImeAction()
        compose.waitForIdle()
        assertEquals(emptyList<String>(), queued)

        compose.onNodeWithTag("previewDownload").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("https://www.youtube.com/watch?v=2MHsDNV9lgY"), queued)
        assertEquals("", state.value.url)
        compose.onNodeWithTag("url").assert(hasEditableText(""))
        compose.onNodeWithTag("linkPreview").assertDoesNotExist()
        compose.onNodeWithTag("primaryAction").assertIsNotEnabled()
        compose.onNodeWithTag("error").assertDoesNotExist()
        assertNull(state.value.error)
    }

    /** Select all and paste, where both links differ in one letter. Typing a letter over a selection is not a paste. */
    @Test
    fun aLinkPastedOverTheSelectedOneIsSeenAsAPaste() {
        val first = "https://videos.example/101"
        state.value = UiState(url = first)
        val pastes = mutableListOf<String>()
        showScreen(onUrlChange = { text, composing, before ->
            val old = state.value.url
            state.update { it.copy(url = text) }
            if (!composing && LinkInput.pastedLink(old, text, before)) pastes += text
        })
        val (connection, _) = connect("url")
        fun replaceAll(with: String) {
            compose.runOnUiThread { connection.setSelection(0, state.value.url.length) }
            compose.waitForIdle()
            compose.runOnUiThread { connection.commitText(with, 1) }
            compose.waitForIdle()
        }
        replaceAll("https://videos.example/102")
        assertEquals(listOf("https://videos.example/102"), pastes)
        replaceAll("h")
        compose.runOnUiThread { connection.commitText("i", 1) }
        compose.waitForIdle()
        assertEquals("hi", state.value.url)
        assertEquals(1, pastes.size)
    }

    @Test
    fun customTitleKeepsTheComposingLetter() {
        state.value = UiState(url = "https://youtu.be/dQw4w9WgXcQ")
        showScreen()
        val (connection, info) = connect("customTitle")

        composeKana(connection, listOf("t", "た", "たn", "たぬ", "たぬk", "たぬき", "狸"))

        assertEquals("狸", state.value.title)
        assertEquals(info.imeOptions, imeOptionsNow())
    }
}
