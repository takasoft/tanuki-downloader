package io.takasoft.tanukidownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Every text is there in every language, and nothing is left in the code. */
class TranslationsTest {
    private val placeholder = Regex("""%(\d+\$)?[a-z]""")

    @Test fun everyTextIsInAllLanguagesWithTheSamePlaceholders() {
        val english = FileWords.english
        fun placeholders(text: String) = placeholder.findAll(text).map { it.value }.toSet()
        for (words in FileWords.all) {
            assertEquals(words.locale.language, english.strings.keys, words.strings.keys)
            assertEquals(words.locale.language, english.plurals.keys, words.plurals.keys)
            for ((name, text) in words.strings) {
                assertTrue("$name is empty", text.isNotBlank())
                assertEquals("$name in ${words.locale.language}", placeholders(english.strings.getValue(name)), placeholders(text))
            }
            for ((name, forms) in words.plurals) for ((quantity, text) in forms) {
                assertEquals("$name ($quantity) in ${words.locale.language}", placeholders(english.plurals.getValue(name).getValue("other")), placeholders(text))
            }
        }
    }

    /** Only names and formats may be the same as in English. Add to the list when a new text really is. */
    @Test fun textsAreTranslated() {
        val names = setOf("yt_dlp", "yt_dlp_version")
        val spanish = names + setOf("app_name", "format_audio", "format_video", "format_video_plain", "audio_file", "video_file", "video_in_quality",
            "length_minutes", "length_hours", "two_sentences", "videos")
        val (english, japanese, other) = FileWords.all.map { it.strings }
        assertEquals(names, english.keys.filter { english[it] == japanese[it] }.toSet())
        assertEquals(spanish, english.keys.filter { english[it] == other[it] }.toSet() - "update_progress")
    }

    /** The list for Android 13 and newer comes from the folders. This is the other list, which leaves out the libraries' languages. */
    @Test fun theBuildKnowsEveryLanguage() {
        val folders = checkNotNull(File("src/main/res").list()).mapNotNull { Regex("values-([a-z]{2})").matchEntire(it)?.groupValues?.get(1) }
        val listed = Regex("""val languages = listOf\((.*)\)""").find(File("build.gradle.kts").readText())!!.groupValues[1]
        assertEquals((folders + "en").toSet(), Regex("[a-z]{2}").findAll(listed).map { it.value }.toSet())
        assertEquals(listOf("en", "ja", "es").toSet(), FileWords.all.map { it.locale.language }.toSet())
    }

    @Test fun everythingAnEntrySaysHasWordsInEveryLanguage() {
        val item = DownloadItem("a", "https://www.youtube.com/watch?v=aaaaaaaaaaa", MediaKind.AUDIO, 1)
        val running = item.copy(phase = Phase.Downloading, progress = 45.25f)
        val list = item.copy(itemCount = 5, savedCount = 1, skippedCount = 1)
        val expected = mapOf(
            item to listOf("Queued", "順番待ち", "En cola"),
            running to listOf("Downloading 45.2%", "ダウンロード中 45.2%", "Descargando: 45,2 %"),
            running.copy(transfer = Transfer(5_200, false, 72)) to listOf("Downloading 45.2% of 5200 B · 1:12 left", "ダウンロード中 45.2% / 5200 B · 残り1:12",
                "Descargando: 45,2 % de 5200 B · quedan 1:12"),
            running.copy(transfer = Transfer(5_200, true, 0)) to listOf("Downloading 45.2% of about 5200 B", "ダウンロード中 45.2% / 約5200 B", "Descargando: 45,2 % de unos 5200 B"),
            list.copy(phase = Phase.Downloading, running = 3) to listOf("Downloading 3 at once · 2 of 5 done", "3件を同時にダウンロード中 · 5件中2件が完了",
                "Descargando 3 a la vez · 2 de 5 listos"),
            list.copy(phase = Phase.Downloading, running = 1) to listOf("Downloading · 2 of 5 done", "ダウンロード中 · 5件中2件が完了", "Descargando · 2 de 5 listos"),
            list.copy(phase = Phase.Downloading, running = 1, source = LinkSource.CONVERTED) to listOf("Converting · 2 of 5 done", "変換中 · 5件中2件が完了", "Convirtiendo · 2 de 5 listos"),
            item.copy(phase = Phase.Processing, progress = 45.9f, source = LinkSource.CONVERTED) to listOf("Converting… 45%", "変換中… 45%", "Convirtiendo… 45 %"),
            item.copy(phase = Phase.Processing, note = Note.NAMING) to listOf("Adding the playlist name…", "再生リスト名を追加中…", "Añadiendo el nombre de la lista…"),
        )
        // Spanish has a space before the percent sign that doesn't break the line.
        for ((entry, texts) in expected) assertEquals(texts, FileWords.all.map { EntryDetails.status(entry, it)?.replace('\u00A0', ' ') })
        for (phase in Phase.entries.filter { it != Phase.Done }) {
            val (english, japanese, spanish) = FileWords.all.map { checkNotNull(EntryDetails.status(item.copy(phase = phase), it)) }
            assertNotEquals(phase.name, english, japanese)
            assertNotEquals(phase.name, english, spanish)
        }
    }

    /**
     * Lint only sees texts in layouts, and this app has none. This finds a sentence, or a word passed to something that shows
     * it, in the code. Texts for logs, exceptions, and the English error report are fine.
     */
    @Test fun noTextIsWrittenInTheCode() {
        val literal = Regex(""""((?:[^"\\]|\\.)*)"""")
        val shows = Regex("""(\bText\(|toast\(|makeText\(|contentDescription = |setContentTitle\(|setContentText\(|createChooser\(|label = )""")
        val sentence = Regex("""[A-Z][a-z']+,? [a-z'A-Z].*""")
        val internal = Regex("""Exception\(|Failure\(|\bLog\.|check\(|checkNotNull|require|error\(|@Suppress""")
        val english = setOf("OldHistory.kt", "ErrorMessages.kt")
        // What FFmpeg says, what goes into the error details, and the heading that release notes have.
        val notShown = setOf("No space left on device", "Stopped after  seconds without progress", "What's new")
        val found = File("src/main/java").walk().filter { it.extension == "kt" && it.name !in english }.flatMap { file ->
            file.readLines().filterNot { it.trim().startsWith("*") || it.trim().startsWith("/") }.map { it.substringBefore(" // ").replace(Regex("""testTag\("[^"]*"\)"""), "") }
                .filterNot(internal::containsMatchIn).flatMap { line -> literal.findAll(line).map { it.groupValues[1].replace(Regex("""\$\{[^}]*\}|\$\w+|\\."""), "") }
                    .filter { sentence.matches(it) || shows.containsMatchIn(line) && it.any(Char::isLetter) && "R.string" !in line }
                    .filterNot(notShown::contains)
                    .map { "${file.name}: $it" }
            }
        }.toList()
        assertEquals(emptyList<String>(), found)
    }
}
