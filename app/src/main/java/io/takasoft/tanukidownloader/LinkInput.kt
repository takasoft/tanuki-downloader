package io.takasoft.tanukidownloader

/**
 * Decides what the link box does with its text.
 *
 * Text with a YouTube link, with or without `https://`, opens that video's preview (or a playlist's
 * review). Any other text is treated as YouTube search words. Text is read through [LinkParser.clean],
 * the same as everywhere else. A link that arrives all at once (the keyboard's clipboard suggestion,
 * or the box's long-press Paste) opens its preview right away, or goes straight to the queue when
 * the "Pasted or typed" preview setting is off. Typing one character at a time never does anything by itself, even
 * when the text briefly forms a valid link.
 */
internal object LinkInput {
    enum class Action { NONE, SEARCH, DOWNLOAD }

    fun action(text: String): Action = when {
        LinkParser.clean(text).isBlank() -> Action.NONE
        LinkParser.links(text).isEmpty() -> Action.SEARCH
        else -> Action.DOWNLOAD
    }

    /**
     * The text inserted between [old] and [new], found from their common start and end.
     * Returns null when nothing was inserted, for example when text was only deleted.
     */
    fun inserted(old: String, new: String): String? {
        val prefix = old.commonPrefixWith(new).length
        val maxSuffix = minOf(old.length, new.length) - prefix
        val suffix = old.reversed().commonPrefixWith(new.reversed()).length.coerceAtMost(maxSuffix)
        return new.substring(prefix, new.length - suffix).takeIf { it.isNotEmpty() }
    }

    /** The line under the link box. It must stay true for the "Pasted or typed" preview setting and for "New links". */
    fun hint(previewPasted: Boolean, queueLinks: Boolean): String = when {
        previewPasted -> "Pasted links show a preview first. Nothing downloads until you tap Download."
        queueLinks -> "Pasted links are added to the queue with the choices below."
        else -> "Pasted links start downloading right away with the choices below."
    }

    /** A single Enter keystroke. The link box is multi-line, so some keyboards send Enter as a newline. */
    fun pressedEnter(old: String, new: String): Boolean = new.length == old.length + 1 && inserted(old, new) == "\n"

    /**
     * True when the change from [old] to [new] pasted at least one complete, supported YouTube link.
     * Single-character edits and keyboard suggestions that only finish part of a link don't count.
     */
    fun pastedLink(old: String, new: String): Boolean {
        val added = inserted(old, new) ?: return false
        if (added.length < 2) return false
        return LinkParser.links(added).any { LinkParser.parse(it) is LinkResult.Valid }
    }
}
