package io.takasoft.tanukidownloader

import androidx.annotation.StringRes

/**
 * Decides what the link box does with its text.
 *
 * Text with a link opens that video's preview (or a YouTube playlist's review). Any other text is treated as YouTube
 * search words. [LinkParser.links] decides what is a link, the same as everywhere else, also without `https://`. A link
 * that arrives all at once (the keyboard's clipboard suggestion, or the box's long-press Paste) opens its preview right
 * away, or goes straight to the queue when the "Pasted or typed" preview setting is off. Typing one character at a time
 * never does anything by itself, even when the text briefly forms a valid link.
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
    @StringRes
    fun hint(previewPasted: Boolean, queueLinks: Boolean): Int = when {
        previewPasted -> R.string.hint_preview
        queueLinks -> R.string.hint_queue
        else -> R.string.hint_download
    }

    /** A single Enter keystroke. The link box is multi-line, so some keyboards send Enter as a newline. */
    fun pressedEnter(old: String, new: String): Boolean = new.length == old.length + 1 && inserted(old, new) == "\n"

    /** The box right before an edit: the selected part of its text, if any, and whether the keyboard was still composing. */
    data class Before(val selectionStart: Int = 0, val selectionEnd: Int = 0, val composing: Boolean = false)

    /**
     * True when the change from [old] to [new] pasted at least one complete link that [LinkParser] accepts. It has to be
     * one in the whole text too, because a link without `https://` is only a word among others. Single-character edits
     * and keyboard suggestions that only finish part of a link don't count.
     *
     * A link that replaces another one counts too. Two links often start the same way, so what [inserted] finds can be
     * less than a link. With a selection, the pasted text is known exactly. Without one, for example when a keyboard only
     * changes the part that differs, see [replacedLink].
     */
    fun pastedLink(old: String, new: String, before: Before = Before()): Boolean {
        if (!hasLink(new)) return false
        val added = inserted(old, new) ?: ""
        if (added.length >= 2 && hasLink(added)) return true
        val pasted = replacement(old, new, before)
        return if (pasted != null) pasted.length >= 2 && hasLink(pasted) else !before.composing && replacedLink(old, new, added)
    }

    private fun hasLink(text: String) = LinkParser.links(text).any { LinkParser.parse(it) is LinkResult.Valid }

    /** What took the place of the selected text, or null when nothing was selected or something else changed. */
    private fun replacement(old: String, new: String, before: Before): String? {
        val (start, end) = before
        if (start !in 0 until end || end > old.length) return null
        val rest = old.length - end
        if (new.length < start + rest || !new.startsWith(old.take(start)) || !new.endsWith(old.drop(end))) return null
        return new.substring(start, new.length - rest)
    }

    /**
     * Whether a link became another one in one edit that put [added] in place of something. An autocorrection, or taking
     * one back, also changes a few letters at once, so a small change is not enough.
     */
    private fun replacedLink(old: String, new: String, added: String): Boolean {
        val removed = old.length - (new.length - added.length)
        if (added.length < 2 || removed < 1 || maxOf(added.length, removed) < REPLACED_PART) return false
        val earlier = LinkParser.links(old)
        return earlier.isNotEmpty() && LinkParser.links(new).any { it !in earlier && LinkParser.parse(it) is LinkResult.Valid }
    }

    /** More letters than a correction usually changes. */
    private const val REPLACED_PART = 5
}
