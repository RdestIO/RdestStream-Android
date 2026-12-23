package info.dvkr.screenstream.localrecording

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/** The folder message read from the resources themselves: R ids alone cannot tell two texts apart. */
class RecordingStringsContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    private fun strings(values: String): Map<String, String> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file("res/$values/strings.xml")).documentElement
            .getElementsByTagName("string")
        return (0 until nodes.length).map { nodes.item(it) as Element }.associate { it.getAttribute("name") to it.textContent }
    }

    @Test
    fun theFolderMessageIsItsOwnAndNamesTheState() {
        for ((values, message) in listOf("values" to "Recording folder unavailable", "values-pl" to "Folder nagrań niedostępny")) {
            val texts = strings(values)
            assertEquals(message, texts["app_recording_error_folder_unavailable"], values)
            assertNotEquals(assertNotNull(texts["app_recording_error_write"], values), message, values)
        }
    }

    @Test
    fun theAbandonButtonNamesItsAction() {
        assertEquals("Abandon saving", strings("values")["app_recording_abandon_saving"])
        assertEquals("Przerwij zapis", strings("values-pl")["app_recording_abandon_saving"])
    }

    @Test
    fun theAbandonConfirmationAsksNamesTheConsequenceAndOffersAbandonAndWait() {
        val en = strings("values")
        val pl = strings("values-pl")
        assertEquals("Abandon saving the file?", en["app_recording_abandon_saving_title"])
        assertEquals("The file may stay incomplete.", en["app_recording_abandon_saving_text"])
        assertEquals("Abandon", en["app_recording_abandon_saving_confirm"])
        assertEquals("Wait", en["app_recording_abandon_saving_wait"])
        assertEquals("Przerwać zapis pliku?", pl["app_recording_abandon_saving_title"])
        assertEquals("Plik może pozostać niekompletny.", pl["app_recording_abandon_saving_text"])
        assertEquals("Przerwij", pl["app_recording_abandon_saving_confirm"])
        assertEquals("Czekaj", pl["app_recording_abandon_saving_wait"])
    }
}
