package info.dvkr.screenstream.ui.tabs.stream

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The rule is run here; the cards that use it are composables no JVM test runs, so their use of it is pinned in the source text. */
class StreamTabSelectorTest {

    private val path = "java/info/dvkr/screenstream/ui/tabs/stream/StreamTabContent.kt"

    private val cards = (listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }?.readText()
        ?: error("$path not found from ${File("").absolutePath}"))
        .substringAfter("private fun StreamTabCards(").substringBefore("private fun StreamingModuleSelector(")

    private fun count(fragment: String): Int = cards.split(fragment).size - 1

    @Test
    fun theTypeSelectorShowsOnlyWithDebugOptionsAndAChoice() {
        assertFalse(showModuleSelector(moduleCount = 2, debugOptionsEnabled = false))
        assertTrue(showModuleSelector(moduleCount = 2, debugOptionsEnabled = true))
        assertFalse(showModuleSelector(moduleCount = 1, debugOptionsEnabled = true))
    }

    @Test
    fun theSelectorIsHiddenInBothLayouts() {
        assertTrue("showModuleSelector(streamingModulesManager.modules.size, " in cards)
        assertEquals(2, count("StreamingModuleSelector("))
        cards.split("StreamingModuleSelector(").dropLast(1).forEach { before ->
            assertEquals("if (showSelector) {", "if (" + before.substringAfterLast("if (").substringBefore("\n").trimEnd())
        }
    }

    @Test
    fun theWideLayoutStaysTwoColumns() {
        assertTrue("if (width >= 800.dp) {" in cards)
        assertFalse("800.dp && " in cards)
        assertEquals(2, count("top = if (showSelector) 0.dp else 8.dp"))
        assertEquals(2, count("VideoSourceCard("))
        assertEquals(2, count("RecordingCardIfSupported("))
    }
}
