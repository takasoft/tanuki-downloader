package io.takasoft.tanukidownloader

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.text.format.Formatter
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.text.NumberFormat
import java.util.Locale

/**
 * The app's texts and number formats in one language. What the app keeps or passes around is a state, a [Problem], or
 * a [Message], and it only becomes a sentence here, right before it is shown. Unit tests read the same texts from the
 * resource files.
 */
internal interface Words {
    val locale: Locale
    fun text(@StringRes id: Int, vararg values: Any): String
    fun count(@PluralsRes id: Int, count: Int): String
    /** A file size, for example `5.2 MB`. */
    fun size(bytes: Long): String
}

internal class AppWords(private val context: Context) : Words {
    override val locale: Locale = context.resources.configuration.locales[0]
    override fun text(id: Int, vararg values: Any): String = if (values.isEmpty()) context.getString(id) else context.getString(id, *values)
    override fun count(id: Int, count: Int): String = context.resources.getQuantityString(id, count, count)
    override fun size(bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

    companion object {
        /** English whatever the app's language is, for error reports. */
        fun english(context: Context) = inLanguage(context, Locale.ENGLISH)

        // The APK always has every language. Lint warns about app bundles, which may not.
        @SuppressLint("AppBundleLocaleChanges")
        fun inLanguage(context: Context, language: Locale) =
            AppWords(context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(language) }))
    }
}

/** The texts in the app's current language. */
@Composable
internal fun rememberWords(): Words {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(context, configuration) { AppWords(context) }
}

@Composable
internal fun rememberEnglish(): Words {
    val context = LocalContext.current
    return remember(context) { AppWords.english(context) }
}

/** [percent] from 0 to 100, for example `45.3%`, or `45,3 %` in Spanish. */
internal fun Words.percent(percent: Float, digits: Int = 0): String = NumberFormat.getPercentInstance(locale).apply {
    minimumFractionDigits = digits
    maximumFractionDigits = digits
}.format(percent / 100.0)

/** Whole sentences after each other. Japanese has no space between them. */
internal fun Words.sentences(sentences: List<String>): String = sentences.reduce { all, next -> text(R.string.two_sentences, all, next) }

internal fun Words.text(message: Message): String = when (message) {
    is Problem -> text(message.text)
    is SharedPageProblem -> text(R.string.error_shared_page, text(message.problem.text))
    is BatchResult -> {
        val added = when {
            message.count == 0 -> text(R.string.batch_none)
            message.waiting -> count(R.plurals.batch_added, message.count)
            else -> count(R.plurals.batch_queued, message.count)
        }
        if (message.skipped.isEmpty()) added
        else sentences(listOf(added, text(R.string.batch_skipped, message.skipped.size))) +
            message.skipped.joinToString("") { "\n• ${it.link}: ${text(it.reason.text)}" }
    }
}

/** The name of a video quality. Only "Auto" is a word. */
internal fun Words.quality(quality: VideoQuality): String =
    if (quality == VideoQuality.AUTO) text(R.string.quality_auto) else quality.label
