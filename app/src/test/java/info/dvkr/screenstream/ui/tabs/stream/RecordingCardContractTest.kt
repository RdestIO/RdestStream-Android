package info.dvkr.screenstream.ui.tabs.stream

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The card is a composable, which no JVM test here runs. Pinned in its source text: it says "no sound" by the record bubble's rule. */
class RecordingCardContractTest {

    private val path = "java/info/dvkr/screenstream/ui/tabs/stream/RecordingCard.kt"

    private val card = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }?.readText()
        ?: error("$path not found from ${File("").absolutePath}")

    @Test
    fun theCardSaysNoSoundByTheBubblesRule() {
        assertTrue("if (RecordBubbleSound.silent(state)) {" in card)
        assertFalse("RecordingAudio.UNAVAILABLE" in card)
    }
}
