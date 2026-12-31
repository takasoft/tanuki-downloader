package io.takasoft.tanukidownloader

import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** The texts of one language straight from its resource file, because unit tests have no Android to read them. */
internal class FileWords private constructor(language: String) : Words {
    override val locale: Locale = Locale.forLanguageTag(language)
    val strings = mutableMapOf<String, String>()
    /** The forms of each counted text, by quantity. */
    val plurals = mutableMapOf<String, Map<String, String>>()

    init {
        val file = File("src/main/res/${if (language == "en") "values" else "values-$language"}/strings.xml")
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
        for (element in children(root)) {
            val name = element.getAttribute("name")
            if (element.tagName == "string") strings[name] = text(element)
            else plurals[name] = children(element).associate { it.getAttribute("quantity") to text(it) }
        }
    }

    override fun text(id: Int, vararg values: Any): String = strings.getValue(STRINGS.getValue(id)).format(locale, *values)

    override fun count(id: Int, count: Int): String = plurals.getValue(PLURALS.getValue(id)).let {
        (it["one"].takeIf { count == 1 } ?: it.getValue("other")).format(locale, count)
    }

    override fun size(bytes: Long) = "$bytes B"

    private fun children(element: Element) = List(element.childNodes.length) { element.childNodes.item(it) }.filterIsInstance<Element>()

    private fun text(element: Element) = element.textContent.replace(Regex("""\\(.)""")) { if (it.groupValues[1] == "n") "\n" else it.groupValues[1] }

    companion object {
        private fun names(resources: Class<*>) = resources.fields.associate { it.getInt(null) to it.name }
        private val STRINGS = names(R.string::class.java)
        private val PLURALS = names(R.plurals::class.java)

        val english = FileWords("en")
        val all = listOf(english, FileWords("ja"), FileWords("es"))
    }
}

/** What a failure behind [raw] says in English. */
internal fun friendly(raw: String): String = FileWords.english.text(ErrorMessages.friendly(raw))
