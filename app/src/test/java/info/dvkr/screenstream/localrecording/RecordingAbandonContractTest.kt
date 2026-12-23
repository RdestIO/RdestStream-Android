package info.dvkr.screenstream.localrecording

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Abandoning a save lives only on the recording card, behind its confirmation: no other control in the app calls it. */
class RecordingAbandonContractTest {

    private fun mainSources(): File = listOf("src/main/java", "app/src/main/java").map(::File).firstOrNull { it.isDirectory }
        ?: error("app sources not found from ${File("").absolutePath}")

    @Test
    fun onlyTheCardsConfirmationAbandons() {
        val callers = mainSources().walk().filter { it.isFile && it.extension == "kt" }
            .filter { "abandonSaving" in it.readText().lineSequence().joinToString("\n") { line -> line.substringBefore("//") } }
            .map { it.name }.toSet()
        assertEquals(setOf("RecordingCard.kt"), callers)
        val card = File(mainSources(), "info/dvkr/screenstream/ui/tabs/stream/RecordingCard.kt").readText()
        assertTrue("onConfirm(savingId, recordingController::abandonSaving)" in card, "the card abandons only through the dialog's confirm")
        assertTrue("LifecycleEventEffect(Lifecycle.Event.ON_STOP)" in card, "the dialog closes when the screen leaves the foreground")
    }

    @Test
    fun theOngoingNotificationHasNoAbandonAction() {
        val notifier = File(mainSources(), "info/dvkr/screenstream/localrecording/RecordingNotifier.kt").readText()
        assertTrue("app_recording_abandon_saving" !in notifier)
    }
}
