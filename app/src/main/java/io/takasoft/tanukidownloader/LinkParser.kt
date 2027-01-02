package io.takasoft.tanukidownloader

import java.net.URI
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** Result of turning pasted or shared text into a link to download. Only YouTube has playlist links. */
sealed interface LinkResult {
    data class Valid(val url: String, val isPlaylist: Boolean = false) : LinkResult
    data class Invalid(val reason: Problem) : LinkResult
}

/**
 * Finds the first link in free text. Share sheets often send "Title https://youtu.be/..." so the link can
 * appear anywhere in the text. A YouTube or YouTube Music link has to point at a video or an explicit
 * playlist. Any other http or https link is accepted as it is, because only yt-dlp knows which sites work.
 *
 * Text is [clean]ed first, because copied text can carry characters that look like nothing or like
 * ASCII: zero-width spaces, a byte order mark, non-breaking spaces, or full-width letters from a
 * Japanese keyboard. Links can come without `https://`: YouTube's anywhere in the text, and other sites' when they
 * are all there is, see [complete].
 *
 * A single YouTube video always becomes `https://www.youtube.com/watch?v=<id>`, whatever form it was shared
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
    private val wholeLink = Regex("https?://$URL_CHARS+", RegexOption.IGNORE_CASE)

    /**
     * `site.name/something` without `https://`. Browsers copy a site's name in small letters, so an ending with a capital is
     * a name such as `Mr.Mr/Kyrie`. What stands before an `@` is taken too, so that [parse] can refuse it.
     */
    private val bareLink = Regex("""(?:[^\s/?#@]*@)?(?:[A-Za-z0-9_-]+\.)+([a-z]{2,})(?::\d+)?[/?]$URL_CHARS+""")

    /**
     * Endings of sites' names: all countries, and the longer ones that video and music sites mostly use. There are over a
     * thousand more, and many are ordinary words. A link with one of those needs its `https://`.
     */
    private val endings: Set<String> by lazy {
        Locale.getISOCountries().map { it.lowercase(Locale.ROOT) }.toSet() + setOf("uk", "eu") +
            ("""com org net edu gov mil int info biz name mobi asia cat gal lat app dev tech cloud digital online site website space
                page link blog news media social network video tube film movie live stream watch show studio audio radio music
                art games game club fun life world today town global plus one pro vip top xyz icu moe wiki zone team store shop
                services desi cymru""").split(Regex("\\s+"))
    }

    private val youtubeHosts = setOf(
        "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be",
    )
    /** YouTube's other pages, such as its sign-in and embedded ones. None of them is another site. */
    private val youtubePages = Regex("""(?:.*\.)?(?:youtube\.com|youtube-nocookie\.com|youtu\.be)""")
    private val hostAndPort = Regex("""([a-z0-9._-]*[a-z0-9_-]|\[[0-9a-f:.]+])\.?(?::\d*)?""")
    /** Parts of a link that only say where a visitor came from. */
    private val tracking = Regex("(?:utm_[a-z]+|fbclid|gclid|igshid)(?:=.*)?", RegexOption.IGNORE_CASE)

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
        text?.let { urlPattern.findAll(complete(it)).map { match -> withScheme(withoutPunctuation(match.value)) }.toList() }
            .orEmpty()

    /**
     * [clean]ed text, with `https://` in front of links that came without it. Only when every line is one link and nothing
     * else, because words such as `and/or` or `Mr.Children/HANABI` can look much like one.
     */
    internal fun complete(text: String): String {
        val cleaned = clean(text)
        val lines = cleaned.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return if (lines.all { wholeLink.matches(it) || isBareLink(it) }) lines.joinToString("\n", transform = ::withScheme) else cleaned
    }

    private fun isBareLink(text: String) = bareLink.matchEntire(text)?.let { it.groupValues[1] in endings } == true

    /** Addresses such as `…/Name_(2019)` end with a parenthesis of their own, which stays. */
    private fun withoutPunctuation(link: String): String {
        val end = link.trimEnd('.', ',', ')', ']')
        return if (link.startsWith("$end)") && end.count { it == '(' } > end.count { it == ')' }) "$end)" else end
    }

    private fun withScheme(link: String) = if (schemePattern.containsMatchIn(link)) link else "https://$link"

    /** The one URL every single-video download uses. */
    fun videoUrl(id: String) = "https://www.youtube.com/watch?v=$id"

    fun parse(text: String?): LinkResult {
        if (text.isNullOrBlank() || clean(text).isBlank()) return LinkResult.Invalid(Problem.NO_TEXT)
        val raw = links(text).firstOrNull()
            ?: return LinkResult.Invalid(Problem.NO_LINK)
        val uri = uri(raw)
        val host = uri?.host?.lowercase()
        // Other sites' addresses can have characters that Java's strict check refuses.
        if (uri == null || host == null || host !in youtubeHosts) return otherSite(raw)
        val path = uri.path.orEmpty()
        val query = parseQuery(uri.rawQuery)
        if (host != "youtu.be" && path.trimEnd('/') == "/playlist") {
            val list = query["list"]
            return if (list.isNullOrBlank()) {
                LinkResult.Invalid(Problem.NO_PLAYLIST_ID)
            } else if (PlaylistLinks.isAccountOnly(list)) {
                LinkResult.Invalid(Problem.ACCOUNT_PLAYLIST)
            } else {
                LinkResult.Valid(uri.toString(), isPlaylist = true)
            }
        }
        val id = videoId(host, path, query)
            ?: return LinkResult.Invalid(Problem.NO_VIDEO)
        return LinkResult.Valid(videoUrl(id))
    }

    /** The ID of a YouTube video, or null for every other link. */
    internal fun videoId(url: String): String? {
        val uri = uri(url) ?: return null
        val host = uri.host?.lowercase()?.takeIf { it in youtubeHosts } ?: return null
        return videoId(host, uri.path.orEmpty(), parseQuery(uri.rawQuery))
    }

    /**
     * What a link's video is known by in the queue and in the names of its files. A YouTube video has its ID. For
     * another site it is the site's name and a checksum of the link, such as `videos.example 1f3a9c2b10`, because the
     * site's own IDs are only known after asking it and can be the same as another site's. The space keeps it apart
     * from every YouTube ID. Null for a playlist.
     */
    internal fun itemId(url: String): String? = videoId(url) ?: site(url)?.let { "$it ${checksum(samePage(url))}" }

    /** The short name of another site, for example `videos.example`, or null for a YouTube link. */
    internal fun site(url: String): String? {
        if (otherSite(url) !is LinkResult.Valid) return null
        val host = hostAndPort.matchEntire(authority(url).lowercase())!!.groupValues[1]
        // It goes into file names, which have a limit.
        return host.removePrefix("www.").replace(Regex("[^a-z0-9.-]"), "-").takeLast(40).trim('.', '-').ifEmpty { "site" }
    }

    /**
     * The name of the site as the user knows it, such as `youtube.com`, or null without a link. It is only for showing:
     * files and the queue go by [itemId]. [text] can have words around the link, because a playlist's entry keeps what was
     * in the link box.
     */
    internal fun shownSite(text: String): String? {
        val link = links(text).firstOrNull() ?: return null
        val host = host(link) ?: return null
        if (youtubePages.matches(host)) return "youtube.com"
        val name = host.replace(sitePrefix, "")
        // The end says whose site it is.
        return if (name.length > MAX_SHOWN_SITE) "…" + name.takeLast(MAX_SHOWN_SITE) else name
    }

    /** What stands before a site's name for its phone pages, and for TikTok's short links. */
    private val sitePrefix = Regex("""^(?:(?:www|m|mobile)\.(?=.+\.)|v[mt]\.(?=tiktok\.com$))""")
    private const val MAX_SHOWN_SITE = 40

    private fun otherSite(link: String): LinkResult {
        val authority = authority(link)
        // A name and password in front of the site's name would sign in there.
        if ('@' in authority) return LinkResult.Invalid(Problem.LINK_WITH_LOGIN)
        val host = hostAndPort.matchEntire(authority.lowercase())?.groupValues?.get(1)
        return when {
            host == null -> LinkResult.Invalid(Problem.NO_HOST)
            host in youtubeHosts && uri(link) == null -> LinkResult.Invalid(Problem.BAD_LINK)
            youtubePages.matches(host) -> LinkResult.Invalid(Problem.NO_VIDEO)
            else -> LinkResult.Valid(link.substringBefore("://").lowercase() + "://" + authority.lowercase() +
                link.substringAfter("://").drop(authority.length))
        }
    }

    /** The exact name of the server in [link], without a port. */
    internal fun host(link: String): String? = hostAndPort.matchEntire(authority(link).lowercase())?.groupValues?.get(1)

    private fun uri(link: String): URI? = runCatching { URI(link) }.getOrNull()

    /** The part with the site's name, between `://` and the path. */
    private fun authority(link: String) = link.substringAfter("://").takeWhile { it !in "/?#" }

    /** [link] without the parts that differ between links to the same page. It is only compared, never opened. */
    private fun samePage(link: String): String {
        val authority = authority(link)
        val page = link.substringAfter("://").drop(authority.length)
        val place = page.substringAfter('#', "").takeUnless { it.startsWith("t=") || it.startsWith(":~:") }.orEmpty()
        val query = page.substringBefore('#').substringAfter('?', "").split('&').filterNot { it.isEmpty() || tracking.matches(it) }
        return authority.lowercase().removePrefix("www.").removeSuffix(":80").removeSuffix(":443") +
            page.substringBefore('#').substringBefore('?').trimEnd('/') + "?" + query.joinToString("&") + "#" + place
    }

    private fun checksum(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }.take(10)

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
