package io.takasoft.tanukidownloader

import java.net.URI
import java.text.Normalizer

/** Result of turning pasted or shared text into a YouTube video or playlist link. */
sealed interface LinkResult {
    data class Valid(val url: String, val isPlaylist: Boolean = false) : LinkResult
    data class Invalid(val reason: String) : LinkResult
}

/**
 * Finds the first link in free text and accepts it only if it points at a YouTube or YouTube Music
 * video or explicit playlist. Share sheets often send "Title https://youtu.be/..." so the link can
 * appear anywhere in the text.
 *
 * Text is [clean]ed first, because copied text can carry characters that look like nothing or like
 * ASCII: zero-width spaces, a byte order mark, non-breaking spaces, or full-width letters from a
 * Japanese keyboard. Links that are written without `https://`, such as `music.youtube.com/watch?v=…`,
 * are accepted too.
 *
 * A single video always becomes `https://www.youtube.com/watch?v=<id>`, whatever form it was shared
 * in, so share tracking such as `si=` is dropped and every download takes the same yt-dlp path.
 * A watch link that also carries a `list=` parameter still downloads just that video. Playlist links
 * keep their original form, because Mix and YouTube Music list handling depends on it.
 */
object LinkParser {
    // Only characters a URL can hold unescaped, so a link ends at the first space, quote, or
    // non-ASCII character such as Japanese punctuation directly after it.
    private const val URL_CHARS = """[A-Za-z0-9\-._~:/?#\[\]@!$&()*+,;=%]"""
    private val urlPattern = Regex(
        """https?://$URL_CHARS+|(?<![A-Za-z0-9.@/])(?:(?:www|m|music)\.)?(?:youtube\.com|youtu\.be)/$URL_CHARS*""",
        RegexOption.IGNORE_CASE,
    )
    private val schemePattern = Regex("^https?://", RegexOption.IGNORE_CASE)
    private val videoIdPattern = Regex("[A-Za-z0-9_-]+")

    private val youtubeHosts = setOf(
        "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be",
    )

    /**
     * Pasted text as the parser sees it. NFKC turns full-width and other compatibility forms into
     * ASCII (`ｈｔｔｐｓ：／／` becomes `https://`) and non-breaking spaces into plain spaces. Format
     * characters, such as zero-width spaces and joiners, direction marks, and the byte order mark,
     * are removed because they are invisible but would otherwise split or end a link.
     */
    fun clean(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC).filterNot { Character.getType(it) == Character.FORMAT.toInt() }

    /** Every link in the text, in order, with `https://` added when missing and trailing sentence punctuation removed. */
    fun links(text: String?): List<String> =
        text?.let { urlPattern.findAll(clean(it)).map { match -> withScheme(match.value.trimEnd('.', ',', ')', ']')) }.toList() }
            .orEmpty()

    private fun withScheme(link: String) = if (schemePattern.containsMatchIn(link)) link else "https://$link"

    /** The one URL every single-video download uses. */
    fun videoUrl(id: String) = "https://www.youtube.com/watch?v=$id"

    fun parse(text: String?): LinkResult {
        if (text.isNullOrBlank() || clean(text).isBlank()) return LinkResult.Invalid("Paste a YouTube link first.")
        val raw = links(text).firstOrNull()
            ?: return LinkResult.Invalid("There's no link in that text. Paste a YouTube or YouTube Music link.")
        val uri = try {
            URI(raw)
        } catch (e: Exception) {
            return LinkResult.Invalid("That link could not be read.")
        }
        val host = uri.host?.lowercase() ?: return LinkResult.Invalid("That link has no website name.")
        if (host !in youtubeHosts) {
            return LinkResult.Invalid("Only YouTube links are supported.")
        }
        val path = uri.path.orEmpty()
        val query = parseQuery(uri.rawQuery)
        if (host != "youtu.be" && path.trimEnd('/') == "/playlist") {
            val list = query["list"]
            return if (list.isNullOrBlank()) {
                LinkResult.Invalid("That playlist link is missing its playlist ID.")
            } else if (PlaylistLinks.isAccountOnly(list)) {
                LinkResult.Invalid("That playlist belongs to a signed-in account (like My Mix, Liked, or Watch later). " +
                    "This app doesn't sign in. Save the songs to a public or unlisted playlist and share that instead.")
            } else {
                LinkResult.Valid(uri.toString(), isPlaylist = true)
            }
        }
        val id = videoId(host, path, query)
            ?: return LinkResult.Invalid("That YouTube link does not point to a video or playlist.")
        return LinkResult.Valid(videoUrl(id))
    }

    internal fun videoId(url: String): String? {
        val uri = URI(url)
        val host = uri.host?.lowercase()?.takeIf { it in youtubeHosts } ?: return null
        return videoId(host, uri.path.orEmpty(), parseQuery(uri.rawQuery))
    }

    private fun videoId(host: String, path: String, query: Map<String, String>): String? {
        val candidate = when {
            host == "youtu.be" -> path.trim('/')
            path == "/watch" -> query["v"]
            path.startsWith("/shorts/") || path.startsWith("/live/") -> path.trimEnd('/').substringAfter('/', "")
                .substringAfter('/', "")
            else -> null
        }
        return candidate?.takeIf { videoIdPattern.matches(it) }
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> =
        rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate { part ->
            val key = part.substringBefore('=')
            key to part.substringAfter('=', "")
        }
}
