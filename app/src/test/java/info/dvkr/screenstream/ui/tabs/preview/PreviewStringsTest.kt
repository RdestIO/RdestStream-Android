package info.dvkr.screenstream.ui.tabs.preview

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The preview's texts are states and labels: none ends with a full stop, in either language. */
class PreviewStringsTest {

    private fun previewStrings(dir: String): Map<String, String> {
        val path = "src/main/res/$dir/strings.xml"
        val file = listOf(path, "app/$path").map(::File).firstOrNull { it.isFile } ?: error("$path not found from ${File("").absolutePath}")
        val strings = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement.getElementsByTagName("string")
        return (0 until strings.length).map { strings.item(it) as Element }.filter { it.getAttribute("name").startsWith("app_preview_") }
            .associate { it.getAttribute("name") to it.textContent }
    }

    @Test fun noPreviewTextEndsWithAFullStop() {
        val english = previewStrings("values")
        val polish = previewStrings("values-pl")
        assertEquals(english.keys, polish.keys)
        assertTrue(english.size > 40, "${english.size}")
        (english.mapKeys { "values/${it.key}" } + polish.mapKeys { "values-pl/${it.key}" }).forEach { (name, text) ->
            assertFalse(text.trimEnd().endsWith("."), "$name: $text")
        }
    }
}
