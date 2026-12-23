package info.dvkr.screenstream.overlay

import info.dvkr.screenstream.overlay.OverlayAutoStart.Action
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class OverlayAutoStartTest {

    private val autoStart = OverlayAutoStart()

    @Test fun anIssuedTokenStartsItsActionOnce() {
        val token = autoStart.issue(Action.STREAM)
        assertTrue(autoStart.redeem(token, Action.STREAM))
        assertFalse(autoStart.redeem(token, Action.STREAM))
    }

    // What another app can put into the exported activity's intent: no token, the old boolean (read as no string), a guess.
    @Test fun anythingButAnIssuedTokenStartsNothing() {
        autoStart.issue(Action.STREAM); autoStart.issue(Action.RECORDING)
        listOf(null, "", "true", "00000000000000000000000000000000").forEach { token ->
            Action.entries.forEach { action -> assertFalse(autoStart.redeem(token, action), "$token $action") }
        }
    }

    @Test fun aTokenIsForItsOwnActionOnly() {
        val recording = autoStart.issue(Action.RECORDING)
        assertFalse(autoStart.redeem(recording, Action.STREAM))
        assertTrue(autoStart.redeem(recording, Action.RECORDING))
    }

    @Test fun tokensAre128RandomBits() {
        val tokens = List(50) { autoStart.issue(Action.STREAM) }
        assertEquals(50, tokens.toSet().size)
        tokens.forEach { assertTrue(Regex("[0-9a-f]{32}").matches(it), it) }
        assertNotEquals(OverlayAutoStart().issue(Action.STREAM), OverlayAutoStart().issue(Action.STREAM))
    }

    @Test fun onlyTheNewestTokensAreKept() {
        val oldest = autoStart.issue(Action.STREAM)
        val newer = List(8) { autoStart.issue(Action.STREAM) }
        assertFalse(autoStart.redeem(oldest, Action.STREAM))
        newer.forEach { assertTrue(autoStart.redeem(it, Action.STREAM)) }
    }
}

/** The activity and the service are not run by a JVM test, so the hand-over of the token is pinned in their source text. */
class AutoStartExtrasContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    private val activity = file("java/info/dvkr/screenstream/SingleActivity.kt").readText()
    private val service = file("java/info/dvkr/screenstream/overlay/OverlayService.kt").readText()

    @Test fun theActivityStartsNothingFromABooleanExtra() {
        assertFalse("getBooleanExtra(EXTRA_AUTO_START_STREAM" in activity)
        assertFalse("getBooleanExtra(EXTRA_AUTO_START_RECORDING" in activity)
        assertTrue("redeemAutoStart(intent, EXTRA_AUTO_START_STREAM, OverlayAutoStart.Action.STREAM)" in activity)
        assertTrue("redeemAutoStart(intent, EXTRA_AUTO_START_RECORDING, OverlayAutoStart.Action.RECORDING)" in activity)
        val redeem = activity.substringAfter("private fun redeemAutoStart(").substringBefore("\n    }\n")
        assertTrue("overlayAutoStart.redeem(token, action)" in redeem, redeem)
        assertTrue("intent.removeExtra(extra)" in redeem, redeem)
    }

    @Test fun eachStartRequestOfTheActivityFollowsARedeemedToken() {
        val stream = activity.substringAfter("private fun consumeAutoStartStreamExtra(").substringBefore("\n    }\n")
        assertTrue(stream.indexOf("redeemAutoStart(") in 0 until stream.indexOf("overlayAutoStart.request()"), stream)
        val recording = activity.substringAfter("private fun consumeRecordingExtras(").substringBefore("\n    }\n")
        assertTrue(recording.indexOf("redeemAutoStart(") in 0 until recording.indexOf("overlayAutoStart.requestRecording()"), recording)
        assertEquals(1, activity.split("overlayAutoStart.request()").size - 1)
        assertEquals(1, activity.split("overlayAutoStart.requestRecording()").size - 1)
    }

    // Android 9-13: the floating button's start and silent restart open the activity with these extras (both modules).
    @Test fun theFloatingButtonPutsATokenIntoEachStartIntent() {
        val start = service.substringAfter("private fun startSingleActivity(").substringBefore("\n    }\n")
        assertTrue("SingleActivity.EXTRA_AUTO_START_STREAM -> intent.putExtra(extra, overlayAutoStart.issue(OverlayAutoStart.Action.STREAM))" in start, start)
        assertTrue("SingleActivity.EXTRA_AUTO_START_RECORDING -> intent.putExtra(extra, overlayAutoStart.issue(OverlayAutoStart.Action.RECORDING))" in start, start)
        assertTrue(service.split("startSingleActivity(SingleActivity.EXTRA_AUTO_START_STREAM)").size - 1 >= 1)
        assertTrue(service.split("startSingleActivity(SingleActivity.EXTRA_AUTO_START_RECORDING)").size - 1 >= 1)
    }
}
