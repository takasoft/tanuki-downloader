package io.takasoft.tanukidownloader

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL
import java.time.Instant

/** Which version is offered, with which file and notes, and what the app accepts from GitHub. All releases are made up. */
class ReleasesTest {
    private val arm = "arm64-v8a"
    private val x86 = "x86_64"
    private val sha = "0123456789abcdef".repeat(4)

    private fun asset(name: String, size: Any = 50_000_000, digest: Any? = "sha256:$sha", state: String = "uploaded") =
        JSONObject().put("name", name).put("size", size).put("digest", digest ?: JSONObject.NULL).put("state", state)
            .put("browser_download_url", "https://example.com/$name")

    private fun named(version: String) = listOf("tanuki-downloader-$version.apk", "tanuki-downloader-$version-x86_64.apk", "tanuki-downloader.apk").map { asset(it) }

    private fun release(version: String, body: String? = "## What's new\n\n- Change in $version", test: Boolean = false,
                        assets: List<JSONObject> = named(version)) =
        JSONObject().put("tag_name", "v$version").put("prerelease", test).put("draft", false).put("body", body ?: JSONObject.NULL).put("assets", JSONArray(assets))

    private fun parse(vararg releases: JSONObject, abi: String = arm) = Releases.parse(JSONArray(releases.toList()).toString(), abi)

    private fun code(time: String) = Instant.parse(time).epochSecond - Instant.parse("2020-01-01T00:00:00Z").epochSecond

    // ---- which version

    @Test fun aReleaseNameAndTheVersionCodeMeanTheSameTime() {
        assertEquals(220756545 / 60, Releases.minute("2026.12.30-0115"))
        assertEquals(Releases.minute("2026.12.30-1914"), Releases.installedMinute(code("2026-12-30T19:14:59Z")))
        for (other in listOf("", "2026.12.30", "2026.13.30-0115", "2026.02.30-0115", "2026.12.30-2460", "20261230T011500Z", "2026.12.30-0115 ", "2019.12.31-2359", "٢٠٢٦.12.30-0115")) {
            assertNull(other, Releases.minute(other))
        }
    }

    @Test fun onlyANewerVersionIsOffered() {
        val list = parse(release("2027.01.02-0900"), release("2027.01.05-1000"), release("2026.12.30-0115"))
        assertEquals(listOf("2027.01.05-1000", "2027.01.02-0900", "2026.12.30-0115"), list.map { it.version })
        fun offered(installed: String) = Releases.newest(list, Releases.installedMinute(code(installed)), tests = false)?.version
        assertEquals("2027.01.05-1000", offered("2026-12-30T01:15:45Z"))
        assertEquals("2027.01.05-1000", offered("2027-01-05T09:59:59Z"))
        assertNull("the same version, built some seconds into its minute", offered("2027-01-05T10:00:37Z"))
        assertNull("a newer one than all releases", offered("2027-02-01T00:00:00Z"))
    }

    /** A test version is offered with the switch on. Once the same release is a normal one, a phone that has it isn't offered it again. */
    @Test fun testVersionsNeedTheSwitch() {
        val installed = Releases.minute("2027.01.01-0000")!!
        val tried = parse(release("2027.01.05-1000", test = true), release("2027.01.02-0900"))
        assertEquals("2027.01.02-0900", Releases.newest(tried, installed, tests = false)?.version)
        assertEquals("2027.01.05-1000", Releases.newest(tried, installed, tests = true)?.version)
        assertEquals(listOf("2027.01.02-0900"), Releases.between(tried, installed, Releases.minute("2027.01.02-0900")!!, tests = false).map { it.version })

        val asTester = Releases.minute("2027.01.05-1000")!!
        val published = parse(release("2027.01.05-1000"), release("2027.01.02-0900"))
        for (tests in listOf(true, false)) {
            assertNull(Releases.newest(tried, asTester, tests))
            assertNull(Releases.newest(published, asTester, tests))
            assertEquals("the installed version always shows its notes", "2027.01.05-1000", Releases.between(tried, 0, asTester, tests).first().version)
            val later = parse(release("2027.01.09-1200"), release("2027.01.05-1000"))
            assertEquals("2027.01.09-1200", Releases.newest(later, asTester, tests)?.version)
        }
    }

    @Test fun someoneSeveralVersionsBehindSeesAllOfThem() {
        val list = parse(release("2027.01.09-1200"), release("2027.01.05-1000", test = true), release("2027.01.02-0900"), release("2026.12.30-0115"))
        val from = Releases.minute("2026.12.30-0115")!!
        val to = Releases.minute("2027.01.09-1200")!!
        assertEquals(listOf("2027.01.09-1200", "2027.01.02-0900"), Releases.between(list, from, to, tests = false).map { it.version })
        assertEquals(3, Releases.between(list, from, to, tests = true).size)
    }

    @Test fun aCheckTakesOverCorrectionsAndWithdrawals() {
        val installed = Releases.minute("2027.01.05-1000")!!
        val saved = parse(release("2027.01.09-1200", test = true), release("2027.01.05-1000", test = true), release("2027.01.02-0900", "## What's new\n\nOld words"))
        val fresh = parse(release("2027.01.02-0900", "## What's new\n\nBetter words"))
        val now = Releases.refreshed(saved, fresh, installed)
        assertEquals("the offered one is gone, and the installed one stays", listOf("2027.01.05-1000", "2027.01.02-0900"), now.map { it.version })
        assertEquals("- Change in 2027.01.05-1000", now[0].notes)
        assertNull(now[0].file)
        assertEquals("Better words", now[1].notes)
        assertNull(Releases.newest(now, installed, tests = true))
        assertEquals(now, Releases.refreshed(now, fresh, installed))
        assertEquals("corrected notes of the installed version count too", "New words",
            Releases.refreshed(saved, parse(release("2027.01.05-1000", "## What's new\nNew words")), installed).single().notes)
    }

    // ---- which file

    @Test fun findsTheFileByBothKindsOfNames() {
        val new = "2027.01.02-0900"
        val old = listOf(asset("tanuki-downloader-x86_64.apk"), asset("tanuki-downloader.apk"))
        assertEquals("tanuki-downloader-$new.apk", parse(release(new)).single().file?.name)
        assertEquals("tanuki-downloader-$new-x86_64.apk", parse(release(new), abi = x86).single().file?.name)
        assertEquals("tanuki-downloader.apk", parse(release(new, assets = old)).single().file?.name)
        assertEquals("tanuki-downloader-x86_64.apk", parse(release(new, assets = old), abi = x86).single().file?.name)
        assertNull("the copy under the old name is for phones", parse(release(new, assets = listOf(asset("tanuki-downloader.apk"))), abi = x86).single().file)
        assertNull(parse(release(new), abi = "armeabi-v7a").single().file)
    }

    /** A test version comes without the copy under the fixed name, which is only added when it becomes the normal release. */
    @Test fun aReleaseWithOnlyTheVersionedFilesIsOffered() {
        val new = "2027.01.05-1000"
        val files = named(new).dropLast(1)
        for ((abi, name) in listOf(arm to "tanuki-downloader-$new.apk", x86 to "tanuki-downloader-$new-x86_64.apk")) {
            val before = Releases.installedMinute(code("2027-01-02T09:00:00Z"))
            val tried = Releases.newest(parse(release(new, test = true, assets = files), abi = abi), before, tests = true)
            assertEquals(name, tried?.file?.name)
            // With the copy added and the mark removed, it is the same offer.
            val normal = Releases.newest(parse(release(new, assets = named(new)), abi = abi), before, tests = false)
            assertEquals(tried?.file, normal?.file)
        }
    }

    @Test fun aFileThatCannotBeCheckedIsNotOffered() {
        val name = "tanuki-downloader-2027.01.05-1000.apk"
        val bad = listOf(asset(name, digest = null), asset(name, digest = "sha256:abc"), asset(name, digest = "md5:$sha"), asset(name, state = "open"),
            asset(name, size = 0), asset(name, size = -5), asset(name, size = 201L * 1024 * 1024), asset(name, size = "large"),
            asset("tanuki-downloader-2027.01.05-1001.apk"), asset("../$name"))
        for (one in bad) {
            val list = parse(release("2027.01.05-1000", assets = listOf(one)), release("2027.01.02-0900"))
            assertEquals("$one", "2027.01.02-0900", Releases.newest(list, 1, tests = false)?.version)
        }
        assertNull("two files with one name", parse(release("2027.01.05-1000", assets = listOf(asset(name), asset(name)))).single().file)
    }

    @Test fun oddAnswersAreLeftOut() {
        val odd = JSONArray(listOf(JSONObject.NULL, 5, "text", JSONObject(), JSONObject().put("tag_name", 7), release("2027.01.02-0900").put("draft", true),
            release("nightly"), release("2027.01.03-0900").put("tag_name", "2027.01.03-0900"), release("2027.01.04-0900").put("assets", "none").put("body", JSONObject.NULL)))
        val list = Releases.parse(odd.toString(), arm)
        assertEquals(listOf(Release("2027.01.04-0900", false, "", null)), list)
        for (broken in listOf("", "<html>", "{\"message\":\"Not Found\"}", "[{", "[".repeat(100_000))) {
            assertThrows(broken.take(20), JSONException::class.java) { Releases.parse(broken, arm) }
        }
        assertEquals(30, Releases.parse(JSONArray(List(50) { release("2027.01.02-%02d00".format(it % 24)).put("tag_name", "v2027.01.%02d-0900".format(it % 31 + 1)) } +
            List(28) { release("2027.02.%02d-0900".format(it + 1)) }).toString(), arm).size)
    }

    @Test fun savedNotesReadTheSame() {
        val list = parse(release("2027.01.05-1000", "## What's new\n\n**Größe** \"x\"\n新機能", test = true), release("2027.01.02-0900", assets = emptyList()))
        assertEquals(list, Releases.decode(Releases.encode(list)))
        assertThrows(JSONException::class.java) { Releases.decode("[{\"version\":\"2027.01.05-1000\"}]") }
    }

    // ---- what GitHub may send, and what may be installed

    @Test fun filesOnlyComeFromGitHub() {
        for (good in listOf("https://github.com/a", "https://release-assets.githubusercontent.com/a?b=c", "https://objects.githubusercontent.com:443/a")) {
            assertTrue(good, UpdateServer.isGitHub(URL(good)))
        }
        for (bad in listOf("http://github.com/a", "https://github.com.example.com/a", "https://example.com/github.com", "https://githubusercontent.com.example.com/",
            "https://evilgithubusercontent.com/", "https://github.com@example.com/", "https://user@github.com/", "https://github.com:8443/", "https://gist.github.com/a", "ftp://github.com/a")) {
            assertFalse(bad, UpdateServer.isGitHub(URL(bad)))
        }
    }

    @Test fun onlyANewerBuildOfThisAppByTheSameMakersFits() {
        val installed = PackageFacts("io.takasoft.tanukidownloader", code("2026-12-30T01:15:45Z"), setOf("ours"))
        val release = parse(release("2027.01.05-1000")).single()
        val good = installed.copy(versionCode = code("2027-01-05T10:00:12Z"))
        assertTrue(UpdatePackage.fits(good, installed, release))
        assertFalse("not an app", UpdatePackage.fits(null, installed, release))
        assertFalse("another app", UpdatePackage.fits(good.copy(name = "io.takasoft.other"), installed, release))
        assertFalse("another signer", UpdatePackage.fits(good.copy(signers = setOf("theirs")), installed, release))
        assertFalse("one signer more", UpdatePackage.fits(good.copy(signers = setOf("ours", "theirs")), installed, release))
        assertFalse("no signer", UpdatePackage.fits(good.copy(signers = emptySet()), installed.copy(signers = emptySet()), release))
        assertFalse("older", UpdatePackage.fits(good.copy(versionCode = installed.versionCode - 1), installed, release))
        assertFalse("the same", UpdatePackage.fits(installed, installed, release))
        assertFalse("another version than the release says", UpdatePackage.fits(good.copy(versionCode = code("2027-01-04T10:00:12Z")), installed, release))
    }

    @Test fun theAppLooksOnceADay() {
        val hour = 3_600_000L
        val now = 1_000_000 * hour
        assertTrue("never", Updates.isDue(now, checked = 0, tried = 0))
        assertFalse(Updates.isDue(now, checked = now - 23 * hour, tried = now - 23 * hour))
        assertTrue(Updates.isDue(now, checked = now - 25 * hour, tried = now - 25 * hour))
        assertFalse("it failed a moment ago", Updates.isDue(now, checked = now - 25 * hour, tried = now - 1))
        assertTrue("the clock was set back", Updates.isDue(now, checked = now + 50 * hour, tried = now + 50 * hour))
    }

    // ---- notes

    @Test fun onlyTheWhatsNewPartIsShown() {
        val body = "Turn videos into songs.\r\n\r\n## What's new\r\n\r\n**Convert to audio**\r\n\r\n- A button.\r\n\r\n### More\r\n\r\n```text\r\n## Install\r\n```\r\n\r\n" +
            "## Install\r\n\r\n1. Download it.\r\n\r\n## SHA-256\r\n\r\n```text\r\nabc\r\n```\r\n"
        assertEquals("**Convert to audio**\n\n- A button.\n\n### More\n\n```text\n## Install\n```", Releases.whatsNew(body))
        assertEquals("The first release.", Releases.whatsNew("The first release.\n\n## What it does\n\n- Things\n\n## SHA-256\n\nabc"))
        assertEquals("a", Releases.whatsNew("# **What’s New** ##\na\n# Install\nb"))
        assertEquals("", Releases.whatsNew("## Install\n\n1. Download it."))
        assertEquals("", Releases.whatsNew(""))
        val long = Releases.whatsNew("## What's new\n" + "- a point\n".repeat(5_000))
        assertTrue(long.length < 10_100 && long.endsWith("- a point\n\n…"))
    }

    @Test fun theBannerNamesTheMainChanges() {
        fun highlights(vararg notes: String) = Releases.highlights(notes.mapIndexed { i, it -> Release("2027.01.0${9 - i}-0900", false, it, null) })
        assertEquals(listOf("Convert to audio", "Playlist page", "Add to queue"),
            highlights("**Convert to audio**\n\n- One\n- Two\n\n**Playlist page**\n\n- Three\n\n**Add to queue**", "- Older"))
        assertEquals(listOf("Each download shows its picture.", "Fixes"), highlights("- Each **download** shows its picture.", "### Fixes\n- a"))
        assertEquals(listOf("The first release."), highlights("The first release.\n\nMore."))
        assertEquals(emptyList<String>(), highlights(""))
    }

    @Test fun readsTheMarkdownThatNotesNeed() {
        assertEquals(listOf(
            NoteBlock.Heading(listOf(NoteSpan("Title"))),
            NoteBlock.Paragraph(listOf(NoteSpan("Some "), NoteSpan("bold", bold = true), NoteSpan(" text\nand "), NoteSpan("code", code = true))),
            NoteBlock.Bullet(0, "•", listOf(NoteSpan("One goes on"))),
            NoteBlock.Bullet(1, "•", listOf(NoteSpan("Two"))),
            NoteBlock.Bullet(0, "2.", listOf(NoteSpan("See "), NoteSpan("the page", link = "https://example.com/a"))),
            NoteBlock.Code("**as is**\n\n# too"),
        ), NotesMarkdown.parse("### Title ###\nSome **bold** text\nand `code`\n\n- One\n  goes on\n  * Two\n2. See [the page](https://example.com/a \"title\")\n```kotlin\n**as is**\n\n# too\n```"))
    }

    @Test fun hostileNotesStayPlainText() {
        fun plain(text: String) = NotesMarkdown.parse(text).joinToString("|") { it.plain }
        val html = "<script>alert(1)</script> <img src=x onerror=y> &amp;"
        assertEquals(html, plain(html))
        assertEquals("picture", plain("![picture](https://example.com/track.png)"))
        assertTrue(NotesMarkdown.parse("![picture](https://example.com/track.png)").all { it.spans.all { span -> span.link == null } })
        for (bad in listOf("http://example.com", "javascript:alert(1)", "intent://x#Intent;end", "file:///etc/hosts", "https://", "https://github.com@example.com/", "//example.com", "https://exa%mple.com/", "")) {
            assertNull(bad, NotesMarkdown.safeLink(bad))
        }
        assertEquals(listOf(NoteSpan("a")), NotesMarkdown.spans("[a](javascript:b)"))
        assertEquals("no link inside a link", listOf(NoteSpan("[a", link = "https://example.com")), NotesMarkdown.spans("[[a](https://example.com)"))
        assertEquals("abc", plain("a\u202Eb\u0000\u2066c"))
        for (open in listOf("**", "`", "[a", "[a](", "```", "[a](https://example.com", "\\", "#", "- ")) plain(open)
        val started = System.nanoTime()
        for (many in listOf("[", "**", "`", "![", "[a](", "**[", "[a](b", "- ", "#", "\\")) plain(many.repeat(100_000 / many.length))
        assertTrue("took too long", System.nanoTime() - started < 10_000_000_000)
    }
}
