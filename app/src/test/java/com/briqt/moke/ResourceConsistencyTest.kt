package com.briqt.moke

import java.io.File
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import org.xml.sax.InputSource

class ResourceConsistencyTest {
    private data class Resource(val type: String, val values: Map<String, String>)
    private val placeholders = Regex("%(?:(\\d+)\\$)?[-#+ 0,(<]*\\d*(?:\\.\\d+)?([tT])?([a-zA-Z%])")

    private fun signature(text: String): Map<Int, String> {
        var next = 1
        var previous = 0
        val result = linkedMapOf<Int, String>()
        for (match in placeholders.findAll(text)) {
            val conversion = match.groupValues[3]
            if (conversion == "%" || conversion == "n") continue
            val index = when {
                match.groupValues[1].isNotEmpty() -> match.groupValues[1].toInt()
                '<' in match.value -> previous
                else -> next++
            }
            previous = index
            val kind = if (match.groupValues[2].isNotEmpty()) "date" else conversion.lowercase()
            require(result[index] == null || result[index] == kind) { "Inconsistent placeholder type" }
            result[index] = kind
        }
        return result
    }

    private fun parse(xml: String): Map<String, Resource> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isExpandEntityReferences = false
        }
        val root = factory.newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement
        val result = linkedMapOf<String, Resource>()
        for (i in 0 until root.childNodes.length) {
            val element = root.childNodes.item(i) as? Element ?: continue
            if (element.tagName !in setOf("string", "plurals", "string-array")) continue
            if (element.getAttribute("translatable") == "false") continue
            val key = "${element.tagName}/${element.getAttribute("name")}"
            require(key !in result) { "Duplicate resource: $key" }
            val values = linkedMapOf<String, String>()
            if (element.tagName == "string") {
                values["value"] = element.textContent
            } else {
                val items = element.getElementsByTagName("item")
                for (j in 0 until items.length) {
                    val item = items.item(j) as Element
                    val quantity = if (element.tagName == "plurals") item.getAttribute("quantity") else j.toString()
                    require(quantity !in values) { "Duplicate item: $key/$quantity" }
                    values[quantity] = item.textContent
                }
                if (element.tagName == "plurals") require("other" in values) { "Missing plural fallback: $key" }
            }
            result[key] = Resource(element.tagName, values)
        }
        return result
    }

    private fun parseFiles(files: List<String>): Map<String, Resource> {
        val result = linkedMapOf<String, Resource>()
        for (xml in files) for ((key, value) in parse(xml)) {
            require(key !in result) { "Duplicate resource across files: $key" }
            result[key] = value
        }
        return result
    }

    @Test fun `split resource files are checked together and cross-file duplicates are rejected`() {
        val first = "<resources><string name=\"first\">one</string></resources>"
        val second = "<resources><string name=\"second\">two</string></resources>"
        assertEquals(setOf("string/first", "string/second"), parseFiles(listOf(first, second)).keys)
        assertThrows(IllegalArgumentException::class.java) { parseFiles(listOf(first, first)) }
    }

    /** The directory and the plural forms of each language, which Android picks from by the rules of that language. */
    private val translations = mapOf(
        "zh" to setOf("other"), "b+zh+Hant" to setOf("other"), "ja" to setOf("other"), "ko" to setOf("other"), "in" to setOf("other"),
        "de" to setOf("one", "other"), "tr" to setOf("one", "other"),
        "es" to setOf("one", "many", "other"), "pt" to setOf("one", "many", "other"), "fr" to setOf("one", "many", "other"), "it" to setOf("one", "many", "other"),
        "ru" to setOf("one", "few", "many", "other"), "pl" to setOf("one", "few", "many", "other"),
    )
    private val root = listOf(File("src/main/res"), File("app/src/main/res")).firstOrNull { File(it, "values/strings.xml").isFile }
        ?: error("Cannot locate application resources")
    private fun language(directory: String) =
        parseFiles(File(root, directory).listFiles().orEmpty().filter { it.extension == "xml" }.map { it.readText() })

    @Test fun `every language that can be chosen has its resources`() {
        val directories = root.list().orEmpty().filter { File(root, "$it/strings.xml").isFile }.map { it.removePrefix("values").removePrefix("-") }.toSet()
        assertEquals(translations.keys + "", directories)
        assertEquals(directories.size, Language.entries.size)
    }

    @Test fun `every language has the same keys, parameters and its own plural forms`() {
        val english = language("values")
        for ((tag, quantities) in translations) {
            val translated = language("values-$tag")
            assertEquals("Resource keys differ: $tag", english.keys, translated.keys)
            for ((key, text) in translated) {
                val original = english.getValue(key)
                if (text.type == "plurals") assertEquals("Plural forms: $tag $key", quantities, text.values.keys)
                for ((variant, value) in text.values) {
                    val reference = signature(original.values[variant] ?: original.values.getValue(if (text.type == "plurals") "other" else "value"))
                    // "One host" may leave its number out, in one language as in another.
                    val leaves = variant == "one" && signature(value) == reference.filterValues { it != "d" }
                    if (!leaves) assertEquals("Placeholder mismatch: $tag $key/$variant", if (variant == "one") signature(original.values.getValue("other")).takeIf { signature(value) == it } ?: reference else reference, signature(value))
                }
            }
        }
    }

    @Test fun `names of protocols and products are not translated`() {
        // "SSH key" is just a key in some languages.
        val names = listOf("mosh", "tmux", "SFTP", "Telnet", "Tailscale", "WebDAV", "OpenSSH", "Moke Terminal")
        fun names(resource: Resource) = names.filter { name -> resource.values.values.any { Regex("(?<![A-Za-z])${Regex.escape(name)}(?![A-Za-z])").containsMatchIn(it) } }
        val english = language("values")
        for (tag in translations.keys) for ((key, text) in language("values-$tag"))
            assertTrue("$tag $key: ${text.values}", names(text).containsAll(names(english.getValue(key))))
    }

    @Test fun `the guard rejects duplicate resources and duplicate plural branches`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("<resources><string name=\"a\">one</string><string name=\"a\">two</string></resources>")
        }
        assertThrows(IllegalArgumentException::class.java) {
            parse("<resources><plurals name=\"a\"><item quantity=\"other\">one</item><item quantity=\"other\">two</item></plurals></resources>")
        }
    }

    @Test fun `the guard detects changed parameter types and missing positional arguments`() {
        assertNotEquals(signature("%1\$s"), signature("%1\$d"))
        assertNotEquals(signature("%1\$s %2\$d"), signature("%1\$s"))
        assertEquals(signature("%1\$s %2\$d"), signature("%2\$d %1\$s"))
        assertTrue(signature("100%%").isEmpty())
    }
}
