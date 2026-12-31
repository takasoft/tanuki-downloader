package io.takasoft.tanukidownloader

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.net.URISyntaxException
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/** The APK of a release for this phone's processor. */
internal data class ReleaseFile(val name: String, val size: Long, val sha256: String)

/**
 * One version of the app, read from its GitHub release. [notes] is only the "What's new" part, as Markdown.
 * [test] versions are GitHub's pre-releases. [file] is null when the release has no usable APK for this phone.
 */
internal data class Release(val version: String, val test: Boolean, val notes: String, val file: ReleaseFile?) {
    /** The version as a number that can be compared. */
    val minute: Int = checkNotNull(Releases.minute(version)) { "not a version: $version" }
}

/**
 * Reads GitHub's list of releases and picks what to offer. Everything in the answer is untrusted, so what doesn't
 * look right is left out. No Android classes, so JVM tests can run it.
 */
internal object Releases {
    /** Far more than the APKs have now, and little enough for a phone. */
    const val MAX_FILE_BYTES = 200L * 1024 * 1024
    private const val MAX_NOTES = 10_000
    private const val MAX_RELEASES = 30
    private const val MAX_HIGHLIGHTS = 3
    private val epoch = LocalDateTime.of(2020, 1, 1, 0, 0)
    // Android's \d would also take digits of other scripts.
    private val versionName = Regex("""([0-9]{4})\.([0-9]{2})\.([0-9]{2})-([0-9]{2})([0-9]{2})""")
    private val sha256 = Regex("sha256:([0-9a-f]{64})")
    private val heading = Regex("""(#{1,6})[ \t]+(.*?)[ \t]*#*[ \t]*""")

    /**
     * The minutes from the start of 2020 (UTC) to the time in a version name such as `2026.12.30-1914`, or null for
     * any other text. The version code counts the same time in seconds, see [installedMinute].
     */
    fun minute(version: String): Int? {
        val (year, month, day, hour, minute) = versionName.matchEntire(version)?.destructured ?: return null
        return try {
            val time = LocalDateTime.of(year.toInt(), month.toInt(), day.toInt(), hour.toInt(), minute.toInt())
            Math.toIntExact(ChronoUnit.MINUTES.between(epoch, time)).takeIf { it >= 0 }
        } catch (e: DateTimeException) {
            null
        } catch (e: ArithmeticException) {
            null
        }
    }

    /** Release names have no seconds, so an installed version is compared by its minute too. Test builds work the same way. */
    fun installedMinute(versionCode: Long): Int = (versionCode / 60).toInt()

    /**
     * The names an APK for [abi] can have. Releases up to 2026.12.30-0115 have only the second one. Later ones have
     * the version in the name, and a copy under the old name for links that were already shared.
     */
    fun fileNames(version: String, abi: String): List<String> = when (abi) {
        "arm64-v8a" -> listOf("tanuki-downloader-$version.apk", "tanuki-downloader.apk")
        "x86_64" -> listOf("tanuki-downloader-$version-x86_64.apk", "tanuki-downloader-x86_64.apk")
        else -> emptyList()
    }

    /** Reads GitHub's answer for a phone that prefers [abi], newest version first. */
    @Throws(JSONException::class)
    fun parse(json: String, abi: String): List<Release> {
        val list = try {
            JSONArray(json)
        } catch (e: StackOverflowError) {
            // Android's reader calls itself for every bracket, so thousands of them would crash the app.
            throw JSONException("nested too deeply")
        }
        return list.objects().filterNot { it.optBoolean("draft") }.mapNotNull { release ->
            val version = release.optString("tag_name").removePrefix("v")
            if (release.optString("tag_name") != "v$version" || minute(version) == null) return@mapNotNull null
            val assets = release.optJSONArray("assets")?.objects().orEmpty().groupBy { it.optString("name") }
            Release(version, release.optBoolean("prerelease"), whatsNew(if (release.isNull("body")) "" else release.optString("body")),
                fileNames(version, abi).firstNotNullOfOrNull { name -> assets[name]?.singleOrNull()?.let { file(name, it) } })
        }.distinctBy { it.version }.sortedByDescending { it.minute }.take(MAX_RELEASES)
    }

    /** An asset that is completely uploaded and has a checksum. Without one the download can't be checked. */
    private fun file(name: String, asset: JSONObject): ReleaseFile? {
        val size = asset.optLong("size")
        val (digest) = sha256.matchEntire(asset.optString("digest"))?.destructured ?: return null
        return if (asset.optString("state") == "uploaded" && size in 1..MAX_FILE_BYTES) ReleaseFile(name, size, digest) else null
    }

    private fun JSONArray.objects() = (0 until length()).mapNotNull(::optJSONObject)

    /**
     * [fresh] as GitHub lists it now, so corrected notes and withdrawn versions count. Only the installed version
     * keeps the notes from [saved] when it isn't listed any more.
     */
    fun refreshed(saved: List<Release>, fresh: List<Release>, installed: Int): List<Release> {
        val own = saved.firstOrNull { it.minute == installed }?.takeIf { fresh.none { listed -> listed.minute == installed } } ?: return fresh
        return (fresh + own.copy(file = null)).sortedByDescending { it.minute }
    }

    /** The newest version after [installed] that this phone can install. Test versions only count with [tests]. */
    fun newest(releases: List<Release>, installed: Int, tests: Boolean): Release? =
        releases.filter { it.minute > installed && it.file != null && (tests || !it.test) }.maxByOrNull { it.minute }

    /** The versions after [from] up to [to], newest first. Test versions only count with [tests], or if it is [to] itself. */
    fun between(releases: List<Release>, from: Int, to: Int, tests: Boolean): List<Release> =
        releases.filter { it.minute in from + 1..to && (tests || !it.test || it.minute == to) }.sortedByDescending { it.minute }

    /**
     * The part of a release text under its "What's new" heading, without install steps and checksums. The first
     * release has no such heading, so there it is the text before any heading.
     */
    fun whatsNew(body: String): String {
        val lines = NotesMarkdown.clean(body).lines()
        var fenced = false
        // The level of each line that is a heading, and 0 for all others.
        val levels = lines.map { line ->
            if (line.trimStart().startsWith("```")) fenced = !fenced
            if (fenced) 0 else heading.matchEntire(line)?.groupValues?.get(1)?.length ?: 0
        }
        val start = lines.indices.firstOrNull { levels[it] > 0 && isWhatsNew(heading.matchEntire(lines[it])!!.groupValues[2]) }
        val from = if (start == null) 0 else start + 1
        val end = (from until lines.size).firstOrNull { levels[it] in 1..(start?.let(levels::get) ?: 6) } ?: lines.size
        val text = lines.subList(from, end).joinToString("\n").trim()
        return if (text.length <= MAX_NOTES) text else text.take(MAX_NOTES).substringBeforeLast('\n').trimEnd() + "\n\n…"
    }

    private fun isWhatsNew(title: String) = title.replace('’', '\'').trim('*', ' ').equals("What's new", ignoreCase = true)

    /** The main changes in a few words each: the headings inside the notes, or else their first points. */
    fun highlights(releases: List<Release>): List<String> = releases.flatMap { release ->
        val blocks = NotesMarkdown.parse(release.notes)
        val titles = blocks.filter { it is NoteBlock.Heading || it is NoteBlock.Paragraph && it.spans.all(NoteSpan::bold) }
        titles.ifEmpty { blocks.filterIsInstance<NoteBlock.Bullet>() }.ifEmpty { blocks.filterIsInstance<NoteBlock.Paragraph>().take(1) }
            .map { it.plain }
    }.distinct().take(MAX_HIGHLIGHTS)

    // ---- the copy on the phone

    fun encode(releases: List<Release>): String = JSONArray(releases.map { release ->
        JSONObject().put("version", release.version).put("test", release.test).put("notes", release.notes).apply {
            release.file?.let { put("file", JSONObject().put("name", it.name).put("size", it.size).put("sha256", it.sha256)) }
        }
    }).toString()

    @Throws(JSONException::class)
    fun decode(json: String): List<Release> = JSONArray(json).objects().filter { minute(it.getString("version")) != null }.map { saved ->
        Release(saved.getString("version"), saved.getBoolean("test"), saved.getString("notes"),
            saved.optJSONObject("file")?.let { ReleaseFile(it.getString("name"), it.getLong("size"), it.getString("sha256")) })
    }
}

/** A piece of text in one style. [link] is always an https address. */
internal data class NoteSpan(val text: String, val bold: Boolean = false, val code: Boolean = false, val link: String? = null)

internal sealed interface NoteBlock {
    val spans: List<NoteSpan>
    val plain: String get() = spans.joinToString("") { it.text }

    data class Heading(override val spans: List<NoteSpan>) : NoteBlock
    data class Paragraph(override val spans: List<NoteSpan>) : NoteBlock
    data class Bullet(val depth: Int, val marker: String, override val spans: List<NoteSpan>) : NoteBlock
    data class Code(val text: String) : NoteBlock {
        override val spans get() = listOf(NoteSpan(text, code = true))
    }
}

/**
 * The little Markdown that release notes need: headings, bold, lists, code, and links. Anything else, such as HTML,
 * stays plain text. Pictures are never loaded and show only their description.
 */
internal object NotesMarkdown {
    private val heading = Regex("""#{1,6}[ \t]+(.*?)[ \t]*#*[ \t]*""")
    private val bullet = Regex("""([ \t]*)([-*+]|\d{1,3}[.)])[ \t]+(.*)""")

    /** [text] without characters that could hide or reorder what is written, and with plain line breaks. */
    fun clean(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n').filter {
        it == '\n' || it == '\t' || !it.isISOControl() && it !in '\u202A'..'\u202E' && it !in '\u2066'..'\u2069'
    }

    fun parse(text: String): List<NoteBlock> {
        val blocks = mutableListOf<NoteBlock>()
        val open = mutableListOf<String>()
        var item: MatchResult? = null
        fun finish() {
            val match = item
            if (match != null) {
                val (indent, marker) = match.destructured
                blocks += NoteBlock.Bullet((indent.replace("\t", "  ").length / 2).coerceAtMost(3),
                    if (marker[0].isDigit()) marker else "•", spans(open.joinToString(" ")))
            } else if (open.isNotEmpty()) blocks += NoteBlock.Paragraph(spans(open.joinToString("\n")))
            open.clear()
            item = null
        }
        val lines = clean(text).lines().iterator()
        while (lines.hasNext()) {
            val line = lines.next()
            val title = heading.matchEntire(line)
            val point = bullet.matchEntire(line)
            when {
                line.trimStart().startsWith("```") -> {
                    finish()
                    val code = mutableListOf<String>()
                    while (lines.hasNext()) {
                        val next = lines.next()
                        if (next.trimStart().startsWith("```")) break
                        code += next
                    }
                    if (code.isNotEmpty()) blocks += NoteBlock.Code(code.joinToString("\n"))
                }
                line.isBlank() -> finish()
                title != null -> {
                    finish()
                    blocks += NoteBlock.Heading(spans(title.groupValues[1]))
                }
                point != null -> {
                    finish()
                    item = point
                    open += point.groupValues[3]
                }
                else -> open += line.trim()
            }
        }
        finish()
        return blocks
    }

    /** Splits a line of text into its styles. A mark without its end is plain text. */
    fun spans(text: String): List<NoteSpan> = mutableListOf<NoteSpan>().also { read(text, NoteSpan(""), it) }

    private fun read(text: String, style: NoteSpan, out: MutableList<NoteSpan>) {
        val plain = StringBuilder()
        // Marks that don't come again in this text, so many open ones don't make it search the rest each time.
        val missing = mutableSetOf<String>()
        fun find(mark: String, from: Int): Int {
            if (mark in missing) return -1
            return text.indexOf(mark, from).also { if (it < 0) missing += mark }
        }
        fun flush() {
            if (plain.isNotEmpty()) out += style.copy(text = plain.toString())
            plain.clear()
        }
        var at = 0
        while (at < text.length) {
            val picture = text.startsWith("![", at)
            if (text[at] == '\\' && at + 1 < text.length && text[at + 1] in "\\`*_{}[]()#+-.!<>|~") {
                plain.append(text[at + 1])
                at += 2
                continue
            }
            if (text[at] == '`') {
                val end = find("`", at + 1)
                if (end > at + 1) {
                    flush()
                    out += style.copy(text = text.substring(at + 1, end), code = true)
                    at = end + 1
                    continue
                }
            }
            if (!style.bold && text.startsWith("**", at)) {
                val end = find("**", at + 2)
                if (end > at + 2) {
                    flush()
                    read(text.substring(at + 2, end), style.copy(bold = true), out)
                    at = end + 2
                    continue
                }
            }
            if (style.link == null && (picture || text[at] == '[')) {
                val label = if (picture) at + 2 else at + 1
                val middle = find("](", label)
                val end = if (middle < 0) -1 else find(")", middle + 2)
                if (end > 0) {
                    flush()
                    val link = if (picture) null else safeLink(text.substring(middle + 2, end))
                    // Inside a label there are no more links, also when this one can't be opened.
                    val inner = mutableListOf<NoteSpan>().also { read(text.substring(label, middle), style.copy(link = ""), it) }
                    out += inner.map { it.copy(link = link) }
                    at = end + 1
                    continue
                }
            }
            plain.append(text[at])
            at++
        }
        flush()
    }

    /** [target] if it is an ordinary https address, without a user name that could make it look like another site. */
    fun safeLink(target: String): String? {
        val address = target.trim().substringBefore(' ')
        return try {
            val uri = URI(address)
            address.takeIf { uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null }
        } catch (e: URISyntaxException) {
            null
        }
    }
}
