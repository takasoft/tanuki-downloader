package io.takasoft.tanukidownloader

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogicTest {
    private val english = FileWords.english
    @get:Rule val tmp = TemporaryFolder()

    @Test fun customFoldersStayInsideTheMediaDirectory() {
        assertTrue(DownloadNames.validFolder(""))
        assertTrue(DownloadNames.validFolder("Albums/Live"))
        for (invalid in listOf("/Albums", "Albums/../Movies", "Albums//Live", "Albums\\Live", ".hidden", "Albums/ ")) {
            assertFalse(invalid, DownloadNames.validFolder(invalid))
        }
    }

    @Test fun saveFolderPreferencesFallBackToDefaults() {
        val defaults = SaveFolders("TanukiDownloader", "TanukiDownloader", VideoRoot.DOWNLOAD)
        assertEquals(defaults, SaveFolders.fromPreferences(null, null, null))
        assertEquals(SaveFolders("", "Clips", VideoRoot.MOVIES), SaveFolders.fromPreferences("", "Clips", "MOVIES"))
        assertEquals(VideoRoot.DOWNLOAD, SaveFolders.fromPreferences("a", "b", "SOMEWHERE").videoRoot)
    }

    @Test fun customTitlePreservesTheVideoIdAndFileExtension() {
        val name = DownloadNames.renamedFile("Original [A_bCdeFgHij] (2).m4a", " Quiet Night ")
        assertEquals("Quiet Night [A_bCdeFgHij].m4a", name)
        assertEquals("A_bCdeFgHij", OutputFiles.videoIdFromName(name))
        assertTrue(DownloadNames.titleError("../Quiet Night") != null)
    }

    private fun valid(text: String) = (LinkParser.parse(text) as LinkResult.Valid).url
    private fun invalid(text: String?) = english.text((LinkParser.parse(text) as LinkResult.Invalid).reason)

    @Test fun youtubeSearchEncodesTheQueryAndDoesNotTreatResultsAsDownloadable() {
        assertNull(YouTubeSearch.resultsUrl("   "))
        val url = YouTubeSearch.resultsUrl("  jazz & café + piano  ")
        assertEquals("https://www.youtube.com/results?search_query=jazz+%26+caf%C3%A9+%2B+piano", url)
        assertTrue(LinkParser.parse(url) is LinkResult.Invalid)
    }

    @Test fun acceptsCommonYoutubeVideoLinks() {
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", valid("https://youtu.be/dQw4w9WgXcQ"))
        assertEquals("https://www.youtube.com/watch?v=abc123", valid("https://www.youtube.com/watch?v=abc123"))
        assertEquals("https://www.youtube.com/watch?v=xyz", valid("https://m.youtube.com/shorts/xyz"))
        assertEquals("https://www.youtube.com/watch?v=q1", valid("https://music.youtube.com/watch?v=q1&si=z"))
    }

    @Test fun extractsLinkFromSharedText() {
        assertEquals("https://www.youtube.com/watch?v=abc", valid("Great song https://youtu.be/abc?si=x."))
    }

    @Test fun watchLinkInsidePlaylistIsSingleVideo() {
        val url = "https://www.youtube.com/watch?v=a&list=PL1"
        assertEquals(LinkResult.Valid("https://www.youtube.com/watch?v=a"), LinkParser.parse(url))
    }

    /** The link from the bug report, which showed "starts with https://" after it was queued. */
    private val reported = "https://music.youtube.com/watch?v=2MHsDNV9lgY"
    private val reportedVideo = "https://www.youtube.com/watch?v=2MHsDNV9lgY"

    @Test fun youtubeMusicLinksInEveryShapeAreAccepted() {
        for (text in listOf(
            reported,
            "$reported&si=AbCdEf123",
            "$reported&feature=share",
            "$reported&list=RDAMVM2MHsDNV9lgY",
            "music.youtube.com/watch?v=2MHsDNV9lgY",
            "HTTPS://MUSIC.YOUTUBE.COM/watch?v=2MHsDNV9lgY",
            "https://youtu.be/2MHsDNV9lgY?si=AbCdEf123",
            "youtu.be/2MHsDNV9lgY",
            // Share text from the YouTube Music app, in English and Japanese.
            "Check out this song on YouTube Music: $reported&si=AbCdEf123",
            "「Song」をYouTube Musicで聴く $reported&si=AbCdEf123。",
        )) {
            assertEquals(text, LinkResult.Valid(reportedVideo), LinkParser.parse(text))
            assertEquals(text, LinkInput.Action.DOWNLOAD, LinkInput.action(text))
            assertTrue(text, LinkInput.pastedLink("", text))
        }
        assertEquals(LinkResult.Valid("https://music.youtube.com/playlist?list=OLAK5uy_abc&si=x", isPlaylist = true),
            LinkParser.parse("Album https://music.youtube.com/playlist?list=OLAK5uy_abc&si=x"))
    }

    @Test fun invisibleAndLookalikeCharactersAroundOrInsideTheLinkAreIgnored() {
        for (text in listOf(
            "\u200B$reported\u200B",
            "\uFEFF$reported",
            "$reported\n",
            "\n  $reported  \r\n",
            "\u00A0$reported\u00A0",
            "\u3000$reported",
            "https://music.youtube.com/watch?v=2MH\u200BsDNV9lgY",
            "\u200E$reported\u200F",
            "ｈｔｔｐｓ：／／ｍｕｓｉｃ．ｙｏｕｔｕｂｅ．ｃｏｍ／ｗａｔｃｈ？ｖ＝２ＭＨｓＤＮＶ９ｌｇＹ",
            "https://music.youtube.com/watch?v=2MHｓDNV9lgY",
        )) {
            assertEquals(text, LinkResult.Valid(reportedVideo), LinkParser.parse(text))
            assertTrue(text, LinkInput.pastedLink("", text))
        }
    }

    @Test fun aLinkIsNeverRejectedForMissingHttps() {
        assertEquals("Paste a link first.", invalid(""))
        assertEquals("Paste a link first.", invalid("\u200B \uFEFF"))
        assertTrue(invalid("just words").startsWith("There's no link"))
    }

    @Test fun acceptsSharedPlaylistLinksFromYoutubeAndYoutubeMusic() {
        for (host in listOf("www.youtube.com", "music.youtube.com")) {
            val url = "https://$host/playlist?list=PL1"
            assertEquals(LinkResult.Valid(url, isPlaylist = true), LinkParser.parse("My playlist $url"))
        }
    }

    @Test fun rejectsMalformedPlaylistLinksAndJunk() {
        assertTrue(invalid("https://www.youtube.com/playlist?list=").contains("missing its playlist ID"))
        assertTrue(invalid("https://www.youtube.com/@channel").contains("video or playlist"))
        assertTrue(invalid("just words").startsWith("There's no link"))
        assertTrue(invalid(null).startsWith("Paste"))
    }

    @Test fun videoOptionsMergeMp4AndNeverUsePlaylists() {
        val opts = YtDlpOptions.build(MediaKind.VIDEO, tmp.root).toMap()
        assertEquals("mp4", opts["--merge-output-format"])
        assertTrue(opts.containsKey("--no-playlist"))
        assertTrue(opts["-o"]!!.startsWith(tmp.root.absolutePath))
        assertTrue("no cookies or sign-in", opts.keys.none { "cookie" in it || "password" in it || "username" in it })
    }

    @Test fun audioOptionsExtractM4a() {
        val opts = YtDlpOptions.build(MediaKind.AUDIO, tmp.root).toMap()
        assertTrue(opts.containsKey("-x"))
        assertEquals("m4a", opts["--audio-format"])
    }

    @Test fun noOptionPutsPlaylistTextIntoYtDlpTemplates() {
        // Playlist names go into the grouping tag through FFmpeg, never into album or a yt-dlp rule.
        for (kind in MediaKind.entries) {
            val opts = YtDlpOptions.build(kind, tmp.root)
            assertTrue(kind.name, opts.none { (it.second.orEmpty()).let { v -> "meta_album" in v || "grouping" in v } })
            assertTrue(kind.name, opts.none { "playlist_title" in it.second.orEmpty() })
        }
    }

    @Test fun playlistPreviewKeepsThePlaylistTitle() {
        val playlist = Playlist.parse("""{"id":"PLabc","title":" Road Trip ","entries":[{"id":"aaaaaaaaaaa","title":"A"}]}""")
        assertEquals("Road Trip", playlist.title)
        assertEquals("PLabc", playlist.id)
        assertNull(Playlist.parse("""{"entries":[]}""").title)
    }

    @Test fun picksLargestFinishedFileAndIgnoresPartials() {
        tmp.newFile("a.f137.mp4.part").writeBytes(ByteArray(5000))
        tmp.newFile("a.mp4").writeBytes(ByteArray(100))
        tmp.newFile("a.webp").writeBytes(ByteArray(10))
        assertEquals("a.mp4", OutputFiles.pickResult(tmp.root)?.name)
    }

    @Test fun emptyFolderHasNoResult() {
        assertNull(OutputFiles.pickResult(tmp.newFolder("empty")))
    }

    @Test fun mapsYtDlpErrorsToFriendlyMessages() {
        assertTrue(friendly("ERROR: [youtube] x: Private video. Sign in").contains("private"))
        assertTrue(friendly("ERROR: [youtube] x: Video unavailable").contains("unavailable"))
        assertTrue(friendly("ERROR: This video is DRM protected").contains("DRM"))
        assertTrue(friendly("ERROR: Unable to download webpage: <urlopen error>").startsWith("Network"))
    }

    @Test fun signInCheckDoesNotSuggestAnUpdate() {
        val message = friendly("ERROR: Sign in to confirm you're not a bot")
        assertTrue(message.contains("doesn't sign in"))
        assertTrue("An update does not bypass sign-in checks", "update" !in message.lowercase())
    }

    @Test fun unavailableFormatSuggestsSwitchingMediaType() {
        val message = friendly("ERROR: Requested format is not available")
        assertTrue(message.contains("switching between video and audio"))
    }

    @Test fun formatsEta() {
        assertEquals("1:05", DownloadViewModel.formatEta(65))
        assertEquals("1:01:01", DownloadViewModel.formatEta(3661))
    }

    @Test fun queueRunsTwoJobsAndPromotesWaitingJobsInOrder() = runBlocking {
        val queue = DownloadQueue(this, slots = 2)
        val started = mutableListOf<Int>()
        val cancelled = mutableListOf<Int>()
        val release = List(4) { CompletableDeferred<Unit>() }
        repeat(4) { index ->
            queue.enqueue("$index", onCancelled = { cancelled += index }) {
                queue.withSlot {
                    started += index
                    release[index].await()
                }
            }
        }
        try {
            yield()
            assertEquals(listOf(0, 1), started)
            queue.cancel("2")
            queue.cancel("0")
            withTimeout(2_000) {
                while (cancelled.size < 2 || started.size < 3) yield()
            }
            assertEquals(listOf(0, 1, 3), started)
            assertEquals(setOf(0, 2), cancelled.toSet())
        } finally {
            release.forEach { it.complete(Unit) }
        }
    }

    @Test fun mixAndRadioListsAreRecognizedAndKeepTheirStartingSong() {
        assertTrue(PlaylistLinks.isMix("RDATgi"))
        assertTrue(PlaylistLinks.isMix("RDOPf0YbXqDm0"))
        assertTrue("YouTube Music editorial lists are regular playlists", !PlaylistLinks.isMix("RDCLAK5uy_lBNUteBRencHzKelu5iDHwLF6mYqjL-JU"))
        assertTrue(!PlaylistLinks.isMix("PL1234567890"))
        assertEquals("OPf0YbXqDm0", PlaylistLinks.seed("RDOPf0YbXqDm0"))
        assertEquals("OPf0YbXqDm0", PlaylistLinks.seed("RDAMVMOPf0YbXqDm0"))
        assertNull(PlaylistLinks.seed("RDATgi"))
        assertEquals("RDATgi", PlaylistLinks.listId("https://music.youtube.com/playlist?list=RDATgi&si=x"))
    }

    @Test fun accountOnlyPlaylistsExplainThatTheAppDoesNotSignIn() {
        for (id in listOf("RDMM", "LL", "WL", "LM")) {
            assertTrue(id, invalid("https://music.youtube.com/playlist?list=$id").contains("doesn't sign in"))
        }
        assertTrue(LinkParser.parse("https://music.youtube.com/playlist?list=RDATgi") is LinkResult.Valid)
    }

    // org.json is not available in JVM tests, so the fake yt-dlp output is a comma-separated ID list.
    private fun playlistJson(vararg ids: String) = ids.joinToString(",")
    private fun parseIds(out: String) = PlaylistSelection(out.split(",").map {
        PlaylistEntry("Song $it", "https://www.youtube.com/watch?v=$it")
    })

    private class FakeFetch(val answer: (String, Int?) -> String) {
        val calls = mutableListOf<Pair<String, Int?>>()
        suspend fun fetch(url: String, limit: Int?): String {
            calls += url to limit
            return answer(url, limit)
        }
    }

    @Test fun mixWithoutStartingSongReloadsFromItsOwnFirstSongAndIsCapped() = runBlocking {
        val probe = PlaylistLinks.PROBE_SEED
        val songs = Array(PlaylistLinks.MIX_LIMIT) { "song${it.toString().padStart(7, '0')}" }
        val fake = FakeFetch { url, _ ->
            when {
                "/playlist?" in url -> throw Exception("ERROR: [youtube:tab] RDATgi: YouTube said: This playlist type is unviewable.")
                "v=$probe" in url -> playlistJson(probe, songs[0], songs[1])
                else -> playlistJson(*songs)
            }
        }
        val selection = PlaylistLoader(::parseIds, fake::fetch).load("https://music.youtube.com/playlist?list=RDATgi")
        assertEquals(listOf(
            "https://music.youtube.com/playlist?list=RDATgi" to null,
            "https://www.youtube.com/watch?v=$probe&list=RDATgi" to 3,
            "https://www.youtube.com/watch?v=${songs[0]}&list=RDATgi" to PlaylistLinks.MIX_LIMIT,
        ), fake.calls)
        assertTrue("the placeholder song is never offered", selection.entries.none { probe in it.url.orEmpty() })
        assertEquals(PlaylistLinks.MIX_LIMIT, selection.selected(MediaKind.AUDIO).size)
        assertTrue(selection.capped)
    }

    @Test fun radioAndRegularPlaylistsLoadInOneRequest() = runBlocking {
        val radio = FakeFetch { _, _ -> playlistJson("OPf0YbXqDm0", "aaaaaaaaaaa") }
        val mix = PlaylistLoader(::parseIds, radio::fetch).load("https://music.youtube.com/playlist?list=RDAMVMOPf0YbXqDm0")
        assertEquals(listOf("https://www.youtube.com/watch?v=OPf0YbXqDm0&list=RDAMVMOPf0YbXqDm0" to PlaylistLinks.MIX_LIMIT),
            radio.calls)
        assertTrue(!mix.capped)

        val regular = FakeFetch { _, _ -> playlistJson("aaaaaaaaaaa") }
        PlaylistLoader(::parseIds, regular::fetch).load("https://www.youtube.com/playlist?list=PL1")
        assertEquals(listOf("https://www.youtube.com/playlist?list=PL1" to null), regular.calls)
    }

    @Test fun otherPlaylistErrorsAreNotRetriedAsMixes() = runBlocking {
        val fake = FakeFetch { _, _ -> throw Exception("ERROR: Sign in to confirm you're not a bot") }
        val error = runCatching { PlaylistLoader(::parseIds, fake::fetch).load("https://music.youtube.com/playlist?list=RDATgi") }
            .exceptionOrNull()
        assertTrue(error!!.message!!.contains("not a bot"))
        assertEquals(1, fake.calls.size)
    }

    @Test fun playlistErrorsAreSpecificAndKeepYtDlpsMessage() {
        val raw = "WARNING: [youtube:tab] YouTube Music is not directly supported.\n" +
            "ERROR: [youtube:tab] RDATgi: YouTube said: This playlist type is unviewable.\n"
        assertTrue(friendly(raw).contains("doesn't let apps open this kind of playlist"))
        assertEquals("ERROR: [youtube:tab] RDATgi: YouTube said: This playlist type is unviewable.", ErrorMessages.detail(raw))
        assertTrue(friendly("ERROR: The playlist does not exist.").contains("doesn't exist"))
        assertEquals(Problem.UNKNOWN_PLAYLIST, ErrorMessages.friendly("ERROR: something new", Problem.UNKNOWN_PLAYLIST))
    }

    @Test fun pastedLinksStartButTypingAndSearchWordsDoNot() {
        val link = "https://youtu.be/dQw4w9WgXcQ"
        assertTrue(LinkInput.pastedLink("", link))
        assertTrue("pasted after other text", LinkInput.pastedLink("Song ", "Song $link"))
        assertTrue(LinkInput.pastedLink("", "Watch this $link please"))
        // Typing one character at a time never starts, even when it completes a valid link.
        val typed = link.indices.map { link.substring(0, it + 1) }
        assertTrue(typed.zipWithNext().none { (before, after) -> LinkInput.pastedLink(before, after) })
        assertTrue(!LinkInput.pastedLink("", "lofi hip hop"))
        assertTrue("another site", LinkInput.pastedLink("", "https://videos.example/123"))
        assertTrue("deleting text doesn't start", !LinkInput.pastedLink("$link x", link))
        assertEquals(LinkInput.Action.SEARCH, LinkInput.action("lofi hip hop"))
        assertEquals(LinkInput.Action.DOWNLOAD, LinkInput.action(link))
        assertEquals(LinkInput.Action.NONE, LinkInput.action("  "))
        assertEquals("X", LinkInput.inserted("abc", "abXc"))
        assertEquals("a", LinkInput.inserted("aa", "aaa"))
        assertTrue(LinkInput.pressedEnter("lofi piano", "lofi piano\n"))
        assertTrue("a pasted multi-line list is not Enter", !LinkInput.pressedEnter("", "$link\n"))
    }

    private val linkPairs = listOf(
        "https://youtu.be/dQw4w9WgXcQ" to "https://youtu.be/2MHsDNV9lgY",
        "https://www.youtube.com/watch?v=dQw4w9WgXcQ" to "https://www.youtube.com/playlist?list=PL1",
        "https://videos.example/clips/holiday" to "https://videos.example/clips/evening",
        "https://one.example/a" to "https://two.example/b",
    )

    /** Select all and paste: the whole text is known to be replaced, however alike the links are. */
    @Test fun aLinkPastedOverAnotherOneCounts() {
        val alike = listOf("https://videos.example/101" to "https://videos.example/102", "https://videos.example/1" to "https://videos.example/123",
            "https://videos.example/123" to "https://videos.example/1")
        for ((old, new) in linkPairs + alike) {
            assertTrue(new, LinkInput.pastedLink(old, new, LinkInput.Before(0, old.length)))
            // Only the link in a longer text is selected.
            assertTrue(new, LinkInput.pastedLink("See $old now", "See $new now", LinkInput.Before(4, 4 + old.length)))
        }
    }

    /** Some keyboards leave what both links share and only replace the rest, without a selection. */
    @Test fun aKeyboardThatInsertsOnlyTheDifferingPartCounts() {
        for ((old, new) in linkPairs) {
            assertTrue(new, LinkInput.pastedLink(old, new))
            assertTrue(new, LinkInput.pastedLink("See $old now", "See $new now", LinkInput.Before(7, 7)))
        }
    }

    @Test fun editingALinkOpensNothing() {
        val link = "https://videos.example/clips/holiday"
        fun edit(new: String, before: LinkInput.Before = LinkInput.Before(), old: String = link) = LinkInput.pastedLink(old, new, before)
        // One character: added, replaced, deleted, and typed over a selection.
        assertFalse(edit("${link}s"))
        assertFalse(edit(link.replace("holiday", "holidaz")))
        assertFalse(edit(link.dropLast(1)))
        assertFalse(edit("h", LinkInput.Before(0, link.length)))
        assertFalse(edit(link.replace("holiday", "x"), LinkInput.Before(link.length - 7, link.length)))
        // A word, a part of the link, or nothing in place of the selection.
        assertFalse(edit(link.replace("holiday", "evening"), LinkInput.Before(link.length - 7, link.length)))
        assertFalse(edit("lofi piano", LinkInput.Before(0, link.length)))
        assertFalse(edit(link.removeSuffix("/holiday"), LinkInput.Before(link.length - 8, link.length)))
        // An autocorrection ends a composition, and taking it back changes a few letters without one.
        assertFalse(edit("https://videos.example/evening ", LinkInput.Before(composing = true), old = "https://videos.example/holiday"))
        assertFalse(edit("https://videos.example/teh", old = "https://videos.example/the "))
        // Only finishing a link, and words that aren't one.
        assertFalse(edit("https://youtu.be/dQw4w9WgXcQ", old = "https://youtu.be/dQw4"))
        assertFalse(edit("lofi evening songs", old = "lofi holiday songs"))
    }

    @Test fun parallelSlotsStartWorkInArrivalOrderAndCanBeResized() = runBlocking {
        val queue = DownloadQueue(this, slots = 3)
        val started = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val release = mutableMapOf<String, CompletableDeferred<Unit>>()
        fun work(name: String) = CompletableDeferred<Unit>().also { release[name] = it }
        // A playlist job asks for one slot per video, in order, then a single video joins the line.
        queue.enqueue("playlist", onCancelled = {}, onFailed = { failed += "playlist" }) {
            coroutineScope {
                listOf("p1", "p2", "p3", "p4").forEach { name ->
                    val done = work(name)
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        queue.withSlot {
                            started += name
                            done.await()
                            if (name == "p2") throw java.io.IOException("one video failed")
                        }
                    }
                }
            }
        }
        val single = work("single")
        queue.enqueue("single", onCancelled = {}) { queue.withSlot { started += "single"; single.await() } }
        try {
            withTimeout(2_000) { while (started.size < 3) yield() }
            yield()
            assertEquals(listOf("p1", "p2", "p3"), started)
            queue.slots = 4
            withTimeout(2_000) { while (started.size < 4) yield() }
            assertEquals("p4", started[3])
            release.getValue("p1").complete(Unit)
            withTimeout(2_000) { while (started.size < 5) yield() }
            assertEquals(listOf("p1", "p2", "p3", "p4", "single"), started)
            release.getValue("single").complete(Unit)
            release.getValue("p2").complete(Unit)
            withTimeout(2_000) { while (failed.isEmpty()) yield() }
            assertEquals("a failure inside one job only fails that job", listOf("playlist"), failed)
        } finally {
            release.values.forEach { it.complete(Unit) }
        }
    }

    @Test fun batchKeepsValidVideosInOrderAndExplainsEverySkippedLink() {
        val text = """
            Mix for tonight:
            https://youtu.be/aaaaaaaaaaa?si=x,
            https://user:word@videos.example/123
            https://www.youtube.com/playlist?list=PL1
            https://www.youtube.com/@channel
            https://music.youtube.com/watch?v=bbbbbbbbbbb&list=PL2
            https://www.youtube.com/shorts/aaaaaaaaaaa
            https://www.youtube.com/watch?v=ccccccccccc.
        """.trimIndent()
        assertTrue(DownloadBatch.isBatch(text))
        val plan = DownloadBatch.plan(text, alreadyQueued = setOf("ccccccccccc"))
        assertEquals(listOf(
            "https://www.youtube.com/watch?v=aaaaaaaaaaa",
            "https://www.youtube.com/watch?v=bbbbbbbbbbb",
        ), plan.urls)
        val notices = plan.skipped.map { "${it.link}: ${english.text(it.reason)}" }
        assertEquals(5, notices.size)
        assertTrue(notices[0].endsWith("This app doesn't sign in."))
        assertTrue(notices[1].contains("Paste the playlist on its own"))
        assertTrue(notices[2].contains("video or playlist"))
        assertTrue(notices[3].contains("Duplicate"))
        assertTrue(notices[4].contains("Already in the queue"))
        assertEquals("Queued 2 downloads in order. Skipped 5:\n" + notices.joinToString("\n") { "• $it" }, english.text(plan.result()))
    }

    @Test fun singleLinksAndPlaylistsAloneAreNotBatches() {
        assertTrue(!DownloadBatch.isBatch("Great song https://youtu.be/abc"))
        assertTrue(!DownloadBatch.isBatch("https://www.youtube.com/playlist?list=PL1"))
        assertTrue(!DownloadBatch.isBatch(null))
        val rejected = DownloadBatch.plan("https://www.youtube.com/@one https://consent.youtube.com/2")
        assertTrue(rejected.urls.isEmpty())
        assertTrue(english.text(rejected.result()).startsWith("Nothing was queued. Skipped 2:"))
        // Downloading a link whose video only waits starts that entry. Adding it again is a duplicate.
        val waiting = DownloadBatch.plan("https://youtu.be/aaaaaaaaaaa https://youtu.be/bbbbbbbbbbb", setOf("aaaaaaaaaaa"), setOf("aaaaaaaaaaa"))
        assertEquals(listOf("aaaaaaaaaaa"), waiting.started)
        assertEquals("Queued 2 downloads in order.", english.text(waiting.result()))
        assertTrue(english.text(DownloadBatch.plan("https://youtu.be/aaaaaaaaaaa https://youtu.be/bbbbbbbbbbb", setOf("aaaaaaaaaaa"))
            .result(wait = true)).startsWith("Added 1 download to the queue. Skipped 1:"))
    }

    @Test fun sequentialQueueRunsInOrderAndIsolatesFailureAndCancellation() = runBlocking {
        val queue = DownloadQueue(this)
        val started = mutableListOf<Int>()
        val finished = mutableListOf<Int>()
        val failed = mutableListOf<Int>()
        val cancelled = mutableListOf<Int>()
        val release = List(5) { CompletableDeferred<Unit>() }
        repeat(5) { index ->
            queue.enqueue("$index", onCancelled = { cancelled += index }, onFailed = { failed += index }) {
                queue.withSlot {
                    started += index
                    release[index].await()
                    if (index == 1) throw java.io.IOException("network")
                    finished += index
                }
            }
        }
        try {
            yield()
            assertEquals("only one job runs at a time", listOf(0), started)
            queue.cancel("3")
            release[0].complete(Unit)
            withTimeout(2_000) { while (started.size < 2) yield() }
            assertEquals(listOf(0, 1), started)
            release[1].complete(Unit)
            withTimeout(2_000) { while (started.size < 3) yield() }
            queue.cancel("2")
            withTimeout(2_000) { while (started.size < 4) yield() }
            release[4].complete(Unit)
            withTimeout(2_000) { while (finished.size < 2) yield() }
            assertEquals(listOf(0, 1, 2, 4), started)
            assertEquals(listOf(0, 4), finished)
            assertEquals(listOf(1), failed)
            assertEquals(setOf(2, 3), cancelled.toSet())
        } finally {
            release.forEach { it.complete(Unit) }
        }
    }

    @Test fun equivalentLinksAndCollisionSuffixedFilesUseTheSameId() {
        val id = "A_bCdeFgHij"
        val urls = listOf(
            "https://youtu.be/$id?si=share",
            "https://music.youtube.com/watch?v=$id&list=PL1",
            "https://www.youtube.com/shorts/$id/",
            "https://www.youtube.com/live/$id",
        )
        assertTrue(urls.all { LinkParser.videoId(it) == id })
        assertEquals(id, OutputFiles.videoIdFromName("Retitled song [$id] (2).m4a"))
        assertNull(OutputFiles.videoIdFromName("Another download.m4a"))
    }

    @Test fun artworkDecodesAtTheSmallestPowerOfTwoAboveTheTarget() {
        assertEquals(1, artworkSampleSize(100, 100, 96))
        assertEquals(8, artworkSampleSize(1200, 1200, 144))
        assertEquals(2, artworkSampleSize(2000, 300, 144))
        assertEquals(1, artworkSampleSize(0, 500, 144))
    }

    @Test fun elongatedArtworkNeverDecodesPastTheLongestEdgeBound() {
        // Keeping the 300 px side at the target alone would decode 2000 px wide.
        assertEquals(4, artworkSampleSize(4000, 300, 144))
        for ((width, height) in listOf(100_000 to 10, 10 to 100_000, 1025 to 1, 3000 to 3000)) {
            val sample = artworkSampleSize(width, height, 1024)
            val longest = (maxOf(width, height) + sample - 1) / sample
            assertTrue("$width x $height decodes $longest px", longest <= MAX_THUMBNAIL_PX)
            assertTrue(longest > MAX_THUMBNAIL_PX / 2)
        }
    }

    @Test fun sharedMediaPathsNameTheVolumeUnlessItIsThePrimaryOne() {
        assertEquals(Triple(MediaKind.AUDIO, "external_primary", 12L), sharedMediaPath(listOf("audio", "12", "a.m4a")))
        assertEquals(Triple(MediaKind.VIDEO, "1234-abcd", 7L), sharedMediaPath(listOf("video", "1234-abcd", "7", "b.mp4")))
        for (bad in listOf(
            listOf("audio", "0", "a.m4a"), listOf("image", "1", "a.png"), listOf("audio", "x", "a"),
            listOf("audio", "external", "1", "a"), listOf("audio", "../x", "1", "a"), listOf("audio", "1"),
        )) {
            assertNull(bad.toString(), sharedMediaPath(bad))
        }
    }
}
