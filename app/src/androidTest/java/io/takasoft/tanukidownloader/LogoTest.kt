package io.takasoft.tanukidownloader

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The logo beside the app's name on the main screen. */
@RunWith(AndroidJUnit4::class)
class LogoTest {
    @get:Rule val compose = createComposeRule()
    private val name = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.app_name)

    /** With little room or large text the name keeps the whole line, and is never cut off for the logo. */
    @Test
    fun theLogoGivesWayToTheName() {
        var room by mutableStateOf(320.dp)
        var scale by mutableStateOf(1f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                Box(Modifier.width(room)) { AppTitle() }
            }
        }
        fun check(width: Dp, size: Float, shown: Boolean, lines: Int = 1) {
            compose.runOnIdle {
                room = width
                scale = size
            }
            compose.onNodeWithText(name).assertIsDisplayed()
            compose.onNodeWithTag("logo").apply { if (shown) assertIsDisplayed() else assertDoesNotExist() }
            assertEquals("$width at $size", lines, lines("$width at $size"))
        }
        check(320.dp, 1f, shown = true)
        check(230.dp, 1f, shown = false)
        check(320.dp, 2f, shown = false)
        // Even too large for one line, all of it is there.
        check(200.dp, 2f, shown = false, lines = 2)
        check(600.dp, 2f, shown = true)
    }

    /** It is the launcher's picture without its margins, and only decoration for TalkBack. */
    @Test
    fun theLogoIsDecorationMadeFromTheLauncherIcon() {
        compose.setContent { Logo(72.dp) }
        val logo = compose.onNodeWithTag("logo")
        val semantics = logo.fetchSemanticsNode().config
        assertNull(semantics.getOrNull(SemanticsProperties.ContentDescription))
        assertNull(semantics.getOrNull(SemanticsActions.OnClick))
        val image = logo.captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false)
        fun color(x: Int, y: Int) = image.getPixel(image.width * x / 72, image.height * y / 72) and 0xFFFFFF
        // The nose is a little below the middle, and the background reaches the edges between the round corners.
        assertEquals("nose", 0x245450, color(36, 45))
        val edge = color(36, 1)
        assertTrue("dark edge, not ${edge.toString(16)}", edge and 0xFF < 0x60 && edge shr 16 < 0x40)
        assertFalse("the corner is cut", color(0, 0) == color(36, 1))
    }

    private fun lines(case: String): Int {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(name).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(results)
        val layout = results.single()
        assertEquals("$case is cut off", name.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertFalse("$case is cut off", layout.didOverflowHeight)
        return layout.lineCount
    }
}
