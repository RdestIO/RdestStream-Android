package info.dvkr.screenstream.network

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The "Unexpected server error: %1$s" texts of pairing and the update card show the status and the server's code only. */
class UnexpectedAnswerTest {

    @Test
    fun theStatusAndTheServersCode() {
        assertEquals("500 internal_error", unexpectedAnswerText(500, "internal_error"))
        assertEquals("502", unexpectedAnswerText(502, ""))
    }

    private fun source(path: String): String = listOf(path, "../$path").map(::File).firstOrNull { it.exists() }?.readText()
        ?: error("$path not found from ${File("").absolutePath}")

    // Both mappings are composables, which no JVM test runs: pinned in the source text. PairingApiError.Unexpected's message
    // ("unexpected: HTTP 500 [code]") used to fill the pairing text.
    @Test
    fun pairingAndTheUpdateCardUseIt() {
        mapOf(
            "app/src/main/java/info/dvkr/screenstream/pairing/PairingScreen.kt" to "is PairingApiError.Unexpected ->",
            "app/src/main/java/info/dvkr/screenstream/ui/tabs/about/AboutTabContent.kt" to "is AppUpdateError.Unexpected ->"
        ).forEach { (path, branch) ->
            val text = source(path).substringAfter(branch).substringBefore("\n    is ").substringBefore("\n}")
            assertTrue("unexpectedAnswerText(statusCode, errorCode)" in text, "$path: $text")
            assertFalse("message" in text, "$path: $text")
        }
    }
}
