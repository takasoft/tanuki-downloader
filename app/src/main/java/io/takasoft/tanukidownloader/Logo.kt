package io.takasoft.tanukidownloader

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The app's icon, drawn from the launcher's own two layers, so there is only one picture to change. A launcher shows the
 * middle 72 of the layers' 108 units and rounds the corners, and so does this. The app's name always stands next to it, so
 * TalkBack skips it.
 */
@Composable
internal fun Logo(size: Dp, modifier: Modifier = Modifier) {
    Box(modifier.testTag("logo").size(size).clip(RoundedCornerShape(percent = 25))) {
        for (layer in listOf(R.drawable.ic_launcher_background, R.drawable.ic_launcher_foreground)) {
            Image(painterResource(layer), contentDescription = null, modifier = Modifier.requiredSize(size * (108f / 72f)))
        }
    }
}

/**
 * The app's name with the logo before it, as tall as the line. Without room for both on one line, the name has it alone. A
 * name that is still too long, such as the Japanese one with large text, gets the largest style that fits.
 */
@Composable
internal fun AppTitle(modifier: Modifier = Modifier) = BoxWithConstraints(modifier) {
    val name = stringResource(R.string.app_name)
    val styles = MaterialTheme.typography.run { listOf(headlineSmall, titleLarge, titleMedium) }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val room = maxWidth
    fun width(style: TextStyle) = with(density) { measurer.measure(name, style, softWrap = false).size.width.toDp() }
    val height = with(density) { styles.first().lineHeight.toDp() }
    Row(horizontalArrangement = Arrangement.spacedBy(GAP), verticalAlignment = Alignment.CenterVertically) {
        if (height + GAP + width(styles.first()) <= room) Logo(height)
        Text(name, style = styles.firstOrNull { width(it) <= room } ?: styles.last())
    }
}

private val GAP = 12.dp
