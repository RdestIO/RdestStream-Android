package info.dvkr.screenstream.viewer

import info.dvkr.screenstream.viewer.PreviewEffect.CheckAccess
import info.dvkr.screenstream.viewer.PreviewEffect.Poll
import info.dvkr.screenstream.viewer.PreviewEffect.RefreshList
import info.dvkr.screenstream.viewer.PreviewEffect.RequestPlayback
import info.dvkr.screenstream.viewer.PreviewEffect.StartWhep
import info.dvkr.screenstream.viewer.PreviewEffect.StopWhep
import info.dvkr.screenstream.viewer.PreviewEffect.Wait
import info.dvkr.screenstream.viewer.PreviewEffect.WatchConnection
import info.dvkr.screenstream.viewer.PreviewInput.AccessCheckFailed
import info.dvkr.screenstream.viewer.PreviewInput.AccessChecked
import info.dvkr.screenstream.viewer.PreviewInput.CannotDecode
import info.dvkr.screenstream.viewer.PreviewInput.Close
import info.dvkr.screenstream.viewer.PreviewInput.Connected
import info.dvkr.screenstream.viewer.PreviewInput.ConnectedFor10s
import info.dvkr.screenstream.viewer.PreviewInput.Lost
import info.dvkr.screenstream.viewer.PreviewInput.PlaybackFailed
import info.dvkr.screenstream.viewer.PreviewInput.PlaybackIssued
import info.dvkr.screenstream.viewer.PreviewInput.PlaybackUnusable
import info.dvkr.screenstream.viewer.PreviewInput.PollFailed
import info.dvkr.screenstream.viewer.PreviewInput.Polled
import info.dvkr.screenstream.viewer.PreviewInput.TimerFired
import info.dvkr.screenstream.viewer.PreviewInput.Unavailable
import info.dvkr.screenstream.viewer.PreviewInput.WhepRejected
import info.dvkr.screenstream.viewer.PreviewMachine.ACCESS_CHECK_INTERVAL_MS
import info.dvkr.screenstream.viewer.PreviewMachine.NONE
import java.io.File
import java.io.IOException
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class PreviewMachineTest {

    private fun feed(step: PreviewStep, vararg inputs: (PreviewState) -> PreviewInput): PreviewStep =
        inputs.fold(step) { s, input -> PreviewMachine.next(s.state, input(s.state)) }

    private val started = PreviewMachine.start(baseId = 100)
    private val playing = feed(started, { PlaybackIssued(it.pending) }, { Connected(it.attempt) })
    private val whepRunning = feed(started, { PlaybackIssued(it.pending) })
    private val stoppedAfter404 = feed(whepRunning, { WhepRejected(it.attempt, 404, false) })
    private val live = ViewerStream("1", "A", "p", online = true)

    private fun network() = ViewerApiError.Network(IOException())
    private fun offline(reason: String?) = ViewerStream("1", "A", "p", online = false, stopReason = reason)

    // The brief's cases

    @Test fun anOpenAsksForPlaybackThenStartsWhep() {
        assertEquals(PreviewPhase.Connecting(0), started.state.phase); assertEquals(listOf(RequestPlayback(101)), started.effects)
        val issued = feed(started, { PlaybackIssued(101) }); assertEquals(listOf(StartWhep(102)), issued.effects)
    }

    @Test fun theFirstFrameIsPlayingAndTheConnectionIsWatchedFor10s() {
        assertEquals(PreviewPhase.Playing(0), playing.state.phase)
        assertEquals(listOf(WatchConnection(playing.state.pending, 10_000)), playing.effects)
    }

    @Test fun aLostConnectionRetriesAfter1s2s5sThen10s() {
        var s = feed(playing, { Lost(it.attempt) }); val delays = mutableListOf((s.state.phase as PreviewPhase.Reconnecting).delayMs)
        repeat(4) {
            s = feed(s, { TimerFired(it.pending) }); assertIs<RequestPlayback>(s.effects.single())
            s = feed(s, { PlaybackFailed(it.pending, network()) }); delays += (s.state.phase as PreviewPhase.Reconnecting).delayMs
        }
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 10_000L, 10_000L), delays)
    }

    @Test fun everyAttemptAsksForANewPlayback() {
        var s = feed(playing, { Lost(it.attempt) }, { TimerFired(it.pending) })
        val first = s.effects.single() as RequestPlayback
        s = feed(s, { PlaybackIssued(it.pending) }, { Lost(it.attempt) }, { TimerFired(it.pending) })
        val second = s.effects.single() as RequestPlayback
        assertNotEquals(first.id, second.id)
        val late = PreviewMachine.next(s.state, PlaybackIssued(first.id))
        assertEquals(s.state, late.state); assertTrue(late.effects.isEmpty())
    }

    // Connected after two failures: lost before it has stayed up 10 s, the delays go on; lost after, they start over.
    private val connectedAfterTwoFailures = feed(
        playing, { Lost(it.attempt) }, { TimerFired(it.pending) }, { PlaybackFailed(it.pending, network()) }, { TimerFired(it.pending) },
        { PlaybackIssued(it.pending) }, { Connected(it.attempt) }
    )

    @Test fun aConnectionLostBeforeItStayedUp10sContinuesTheDelays() {
        assertEquals(PreviewPhase.Playing(2), connectedAfterTwoFailures.state.phase)
        val s = feed(connectedAfterTwoFailures, { Lost(it.attempt) })
        assertEquals(PreviewPhase.Reconnecting(3, 5_000), s.state.phase); assertEquals(listOf(StopWhep, Wait(s.state.pending, 5_000)), s.effects)
    }

    @Test fun aConnectionThatStayedUp10sStartsTheDelaysOver() {
        val steady = feed(connectedAfterTwoFailures, { ConnectedFor10s(it.pending) })
        assertEquals(PreviewPhase.Playing(0), steady.state.phase); assertEquals(NONE, steady.state.pending)
        assertEquals(listOf(CheckAccess(steady.state.check, ACCESS_CHECK_INTERVAL_MS)), steady.effects)
        val s = feed(steady, { Lost(it.attempt) })
        assertEquals(PreviewPhase.Reconnecting(1, 1_000), s.state.phase); assertEquals(listOf(StopWhep, Wait(s.state.pending, 1_000)), s.effects)
    }

    @Test fun aSecondFrameEventOfTheAttemptRestartsNoWatch() {
        val again = PreviewMachine.next(connectedAfterTwoFailures.state, Connected(connectedAfterTwoFailures.state.attempt))
        assertEquals(connectedAfterTwoFailures.state, again.state); assertTrue(again.effects.isEmpty())
    }

    @Test fun aWhep404OnTheFirstAttemptShowsTheStreamStoppedAndPolls() {
        var s = feed(started, { PlaybackIssued(it.pending) }, { WhepRejected(it.attempt, 404, false) })
        assertEquals(PreviewPhase.Stopped(null, 0), s.state.phase); assertEquals(0L, (s.effects.last() as Poll).delayMs)
        s = feed(s, { Polled(it.pending, ViewerStream("1", "A", "p", online = false, stopReason = "device_stop")) })
        assertEquals(PreviewPhase.Stopped(StopReasonText.DEVICE_STOP, 0), s.state.phase); assertEquals(10_000L, (s.effects.single() as Poll).delayMs)
        s = feed(s, { Polled(it.pending, ViewerStream("1", "A", "p", online = true)) })
        assertEquals(PreviewPhase.Connecting(1), s.state.phase); assertIs<RequestPlayback>(s.effects.single())
    }

    @Test fun aListThatStillSaysLiveDoesNotRetryWithoutPause() {
        var s = feed(started, { PlaybackIssued(it.pending) }, { WhepRejected(it.attempt, 404, false) })
        val polls = mutableListOf<Long>()
        repeat(5) {
            s = feed(
                s, { Polled(it.pending, ViewerStream("1", "A", "p", online = true)) }, { PlaybackIssued(it.pending) },
                { WhepRejected(it.attempt, 404, false) }
            )
            polls += (s.effects.last() as Poll).delayMs
        }
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 10_000L, 10_000L), polls)
    }

    @Test fun aStoppedStreamKeepsPollingThroughErrors() {
        var s = feed(stoppedAfter404, { Polled(it.pending, offline("panel_stop")) })
        listOf(PollFailed(0), PollFailed(0, network()), PollFailed(0, ViewerApiError.Unexpected(503, ""))).forEach { failure ->
            val before = s.state
            s = PreviewMachine.next(before, failure.copy(id = before.pending))
            assertEquals(PreviewPhase.Stopped(StopReasonText.PANEL_STOP, 0), s.state.phase)
            assertNotEquals(before.pending, s.state.pending); assertEquals(listOf(Poll(s.state.pending, 10_000)), s.effects)
        }
    }

    @Test fun aStreamGoneFromTheListClosesAndRefreshesTheList() {
        val s = feed(stoppedAfter404, { Polled(it.pending, null) })
        assertEquals(PreviewPhase.Closed(CloseMessage.StreamGone), s.state.phase); assertEquals(listOf(RefreshList), s.effects)
    }

    @Test fun noAccessOrADeletedStreamClosesWithAMessageAndRefreshesTheList() {
        val retrying = feed(playing, { Lost(it.attempt) }, { TimerFired(it.pending) })
        listOf(started, retrying).forEach { from ->
            val noAccess = feed(from, { PlaybackFailed(it.pending, ViewerApiError.NoAccess()) })
            assertEquals(PreviewPhase.Closed(CloseMessage.NoAccess), noAccess.state.phase); assertEquals(listOf(StopWhep, RefreshList), noAccess.effects)
            val gone = feed(from, { PlaybackFailed(it.pending, ViewerApiError.StreamNotFound()) })
            assertEquals(PreviewPhase.Closed(CloseMessage.StreamGone), gone.state.phase); assertEquals(listOf(StopWhep, RefreshList), gone.effects)
        }
    }

    @Test fun aLogoutClosesWithoutAMessage() {
        listOf(ViewerApiError.Unauthorized(), ViewerApiError.AccountBlocked()).forEach { error ->
            val s = feed(started, { PlaybackFailed(it.pending, error) })
            assertEquals(PreviewPhase.Closed(null), s.state.phase, "$error"); assertEquals(listOf(StopWhep), s.effects)
        }
    }

    @Test fun aSessionThatEndsWhileTheStreamIsStoppedClosesThePreview() {
        listOf(ViewerApiError.Unauthorized(), ViewerApiError.AccountBlocked()).forEach { error ->
            val s = feed(stoppedAfter404, { PollFailed(it.pending, error) })
            assertEquals(PreviewPhase.Closed(null), s.state.phase, "$error"); assertEquals(listOf(StopWhep), s.effects)
        }
    }

    @Test fun aLogoutInAnyPhaseClosesWithoutAMessage() {
        val reconnecting = feed(playing, { Lost(it.attempt) })
        listOf(started, whepRunning, playing, reconnecting, stoppedAfter404).forEach { from ->
            val s = PreviewMachine.next(from.state, Close)
            assertEquals(PreviewPhase.Closed(null), s.state.phase, "${from.state}"); assertEquals(listOf(StopWhep), s.effects)
        }
    }

    @Test fun aWhep401IsANewPlaybackNotALogout() {
        var s = feed(started, { PlaybackIssued(it.pending) }, { WhepRejected(it.attempt, 401, false) })
        assertEquals(PreviewPhase.Reconnecting(1, 1_000), s.state.phase); assertEquals(listOf(StopWhep, Wait(s.state.pending, 1_000)), s.effects)
        s = feed(s, { TimerFired(it.pending) }); assertIs<RequestPlayback>(s.effects.single())
    }

    @Test fun anUndecodableStreamClosesWithItsCodec() {
        listOf(whepRunning, playing).forEach { from ->
            fun outcome(codec: String?, overloaded: Boolean) = feed(from, { CannotDecode(it.attempt, codec, overloaded) })
            assertEquals(PreviewPhase.Closed(CloseMessage.NoDecoder("H.265")), outcome("H.265", false).state.phase)
            assertEquals(PreviewPhase.Closed(CloseMessage.NoDecoder(null)), outcome(null, false).state.phase)
            assertEquals(PreviewPhase.Closed(CloseMessage.Overloaded("H.265")), outcome("H.265", true).state.phase)
            assertEquals(PreviewPhase.Closed(CloseMessage.Overloaded("?")), outcome(null, true).state.phase)
            assertEquals(listOf(StopWhep), outcome("AV1", false).effects)
        }
        val mismatch = feed(whepRunning, { WhepRejected(it.attempt, 400, true) })
        assertEquals(PreviewPhase.Closed(CloseMessage.NoDecoder(null)), mismatch.state.phase); assertEquals(listOf(StopWhep), mismatch.effects)
    }

    // A WHEP address the player cannot send to would fail the same way at every retry.
    @Test fun aPlaybackWithAnUnusableAddressClosesWithAMessage() {
        val retrying = feed(playing, { Lost(it.attempt) }, { TimerFired(it.pending) })
        listOf(started, retrying).forEach { from ->
            val s = feed(from, { PlaybackUnusable(it.pending) })
            assertEquals(PreviewPhase.Closed(CloseMessage.UnsupportedAddress), s.state.phase); assertEquals(listOf(StopWhep), s.effects)
        }
    }

    @Test fun aPlayerThatCannotReceiveClosesWithoutRetrying() {
        listOf(whepRunning, playing).forEach { from ->
            val s = feed(from, { Unavailable(it.attempt) })
            assertEquals(PreviewPhase.Closed(CloseMessage.PlayerUnavailable), s.state.phase); assertEquals(listOf(StopWhep), s.effects)
        }
    }

    // Item 1: while playing, the session and the stream's place in the list are checked every 5 min, from the 10 s connection watch on.
    private val checking = feed(playing, { ConnectedFor10s(it.pending) })

    @Test fun aSteadyConnectionChecksItsAccessIn5Minutes() {
        assertEquals(listOf(CheckAccess(checking.state.check, 300_000)), checking.effects)
        assertEquals(NONE, checking.state.pending); assertEquals(playing.state.attempt, checking.state.attempt)
        assertNotEquals(NONE, checking.state.check); assertTrue(checking.state.check > playing.state.seq)
    }

    @Test fun aCheckThatFindsTheStreamListedKeepsPlayingAndChecksAgainIn5Minutes() {
        listOf<(Long) -> PreviewInput>({ AccessChecked(it, live) }, { AccessChecked(it, offline("panel_stop")) }).forEach { answer ->
            val s = feed(checking, { answer(it.check) })
            assertEquals(PreviewPhase.Playing(0), s.state.phase); assertEquals(checking.state.attempt, s.state.attempt)
            assertNotEquals(checking.state.check, s.state.check); assertEquals(listOf(CheckAccess(s.state.check, 300_000)), s.effects)
        }
    }

    @Test fun aCheckThatCannotReadTheListKeepsPlayingAndChecksAgainIn5Minutes() {
        listOf(null, network(), ViewerApiError.Unexpected(503, ""), ViewerApiError.NoAccess(), ViewerApiError.StreamNotFound()).forEach { error ->
            val s = feed(checking, { AccessCheckFailed(it.check, error) })
            assertEquals(PreviewPhase.Playing(0), s.state.phase, "$error"); assertEquals(checking.state.attempt, s.state.attempt, "$error")
            assertEquals(listOf(CheckAccess(s.state.check, 300_000)), s.effects, "$error")
        }
    }

    @Test fun aCheckThatFindsTheStreamGoneClosesAndRefreshesTheList() {
        val s = feed(checking, { AccessChecked(it.check, null) })
        assertEquals(PreviewPhase.Closed(CloseMessage.StreamGone), s.state.phase); assertEquals(listOf(StopWhep, RefreshList), s.effects)
        assertEquals(NONE, s.state.check)
    }

    @Test fun aSessionThatEndsWhilePlayingClosesThePreview() {
        listOf(ViewerApiError.Unauthorized(), ViewerApiError.AccountBlocked()).forEach { error ->
            val s = feed(checking, { AccessCheckFailed(it.check, error) })
            assertEquals(PreviewPhase.Closed(null), s.state.phase, "$error"); assertEquals(listOf(StopWhep), s.effects, "$error")
        }
    }

    // Reconnecting and stopped, the preview asks for a playback or reads the list anyway, both through the session.
    @Test fun leavingThePlayingStateOrClosingDropsTheCheck() {
        val lost = feed(checking, { Lost(it.attempt) })
        assertIs<PreviewPhase.Reconnecting>(lost.state.phase); assertEquals(NONE, lost.state.check)
        val late = PreviewMachine.next(lost.state, AccessChecked(checking.state.check, null))
        assertEquals(lost.state, late.state); assertTrue(late.effects.isEmpty())
        val closed = feed(checking, { Close })
        assertEquals(NONE, closed.state.check)
        listOf(lost, feed(lost, { TimerFired(it.pending) }), stoppedAfter404).forEach { from ->
            assertTrue(inputs.none { (_, input) -> PreviewMachine.next(from.state, input(from.state.pending, from.state.attempt, from.state.check)).effects.any { it is CheckAccess } })
        }
    }

    @Test fun oneCheckAtATime() {
        val next = feed(checking, { AccessChecked(it.check, live) })
        listOf(AccessChecked(checking.state.check, null), AccessCheckFailed(checking.state.check, unauthorized), ConnectedFor10s(playing.state.pending)).forEach { late ->
            val s = PreviewMachine.next(next.state, late)
            assertEquals(next.state, s.state, "$late"); assertTrue(s.effects.isEmpty(), "$late")
        }
    }

    @Test fun lateEventsOfAnEarlierAttemptAreIgnored() {
        val old = playing.state.attempt
        val again = feed(playing, { Lost(old) }, { TimerFired(it.pending) }, { PlaybackIssued(it.pending) }, { Connected(it.attempt) })
        val late = PreviewMachine.next(again.state, Lost(old)); assertEquals(again.state, late.state); assertTrue(late.effects.isEmpty())
    }

    @Test fun aLateEventOfAReplacedStreamIsIgnored() {
        val other = PreviewMachine.start(baseId = 1_000_000); val late = PreviewMachine.next(other.state, Lost(playing.state.attempt))
        assertEquals(other.state, late.state); assertTrue(late.effects.isEmpty())
    }

    @Test fun closingIsFinal() {
        val closed = PreviewMachine.next(playing.state, Close)
        assertEquals(PreviewPhase.Closed(null), closed.state.phase); assertEquals(listOf(StopWhep), closed.effects)
        val ids = listOf(NONE, 101L, 102L, 103L)
        ids.flatMap { id -> inputs.map { (_, input) -> input(id, id, id) } }.forEach { input ->
            val after = PreviewMachine.next(closed.state, input)
            assertEquals(closed.state, after.state, "$input"); assertTrue(after.effects.isEmpty(), "$input")
        }
    }

    // Beyond the brief

    @Test fun aRepeatedAnswerStartsNoSecondPlayerAndAsksNoSecondPlayback() {
        val again = PreviewMachine.next(whepRunning.state, PlaybackIssued(started.state.pending))
        assertEquals(whepRunning.state, again.state); assertTrue(again.effects.isEmpty())
        val failedLate = PreviewMachine.next(whepRunning.state, PlaybackFailed(started.state.pending, network()))
        assertEquals(whepRunning.state, failedLate.state); assertTrue(failedLate.effects.isEmpty())
        val waiting = feed(playing, { Lost(it.attempt) })
        val fired = feed(waiting, { TimerFired(it.pending) })
        val firedAgain = PreviewMachine.next(fired.state, TimerFired(waiting.state.pending))
        assertEquals(fired.state, firedAgain.state); assertTrue(firedAgain.effects.isEmpty())
        val polled = feed(stoppedAfter404, { Polled(it.pending, live) })
        val polledAgain = PreviewMachine.next(polled.state, Polled(stoppedAfter404.state.pending, live))
        assertEquals(polled.state, polledAgain.state); assertTrue(polledAgain.effects.isEmpty())
    }

    @Test fun closingTwiceDoesNothingTheSecondTime() {
        val closed = PreviewMachine.next(whepRunning.state, Close)
        val again = PreviewMachine.next(closed.state, Close)
        assertEquals(closed.state, again.state); assertTrue(again.effects.isEmpty())
        assertEquals(NONE, closed.state.attempt); assertEquals(NONE, closed.state.pending)
    }

    @Test fun theDelaysCoverEveryFailureCount() {
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 10_000L, 10_000L, 10_000L), (1..6).map(PreviewMachine::delayFor))
        listOf(0, -1, Int.MIN_VALUE).forEach { assertEquals(1_000L, PreviewMachine.delayFor(it), "$it") }
        assertEquals(10_000L, PreviewMachine.delayFor(Int.MAX_VALUE))
        assertEquals(10_000L, PreviewMachine.POLL_INTERVAL_MS)
        assertEquals(10_000L, PreviewMachine.CONNECTED_FOR_MS)
        assertEquals(300_000L, ACCESS_CHECK_INTERVAL_MS)
    }

    @Test fun aNegativeBaseStillGivesIdsThatMatch() {
        val s = PreviewMachine.start(baseId = -2)
        val id = (s.effects.single() as RequestPlayback).id
        assertNotEquals(NONE, id)
        assertIs<StartWhep>(PreviewMachine.next(s.state, PlaybackIssued(id)).effects.single())
    }

    @Test fun theSameStateAndInputGiveTheSameStep() {
        listOf(started, whepRunning, playing, checking, stoppedAfter404).forEach { from ->
            inputs.forEach { (name, input) ->
                val i = input(from.state.pending, from.state.attempt, from.state.check)
                val a = PreviewMachine.next(from.state, i)
                val b = PreviewMachine.next(from.state, i)
                assertEquals(a.state, b.state, name); assertEquals(a.effects, b.effects, name)
            }
        }
    }

    @Test fun theMachineHasNoClockNoThreadAndNoAndroid() {
        val candidates = listOf(File(MACHINE_SOURCE), File("app/$MACHINE_SOURCE"))
        val source = candidates.firstOrNull { it.exists() }?.readText() ?: fail("cannot locate $MACHINE_SOURCE from ${File("").absolutePath}")
        listOf("import android", "kotlinx.coroutines", "System.", "Thread", "java.time", "Clock", "delay(", "Handler").forEach {
            assertTrue(it !in source, "PreviewMachine.kt mentions $it")
        }
    }

    // The table: every state × every input with the ids the state awaits

    private val unauthorized = ViewerApiError.Unauthorized()
    private val blocked = ViewerApiError.AccountBlocked()
    private val panelStopped = ViewerStream("1", "A", "p", online = false, stopReason = "panel_stop")

    /** Each input made with the ids (pending, attempt, check) a state awaits. */
    private val inputs: List<Pair<String, (Long, Long, Long) -> PreviewInput>> = listOf(
        "PlaybackIssued" to { p, _, _ -> PlaybackIssued(p) },
        "PlaybackFailed(Unauthorized)" to { p, _, _ -> PlaybackFailed(p, unauthorized) },
        "PlaybackFailed(AccountBlocked)" to { p, _, _ -> PlaybackFailed(p, blocked) },
        "PlaybackFailed(NoAccess)" to { p, _, _ -> PlaybackFailed(p, ViewerApiError.NoAccess()) },
        "PlaybackFailed(StreamNotFound)" to { p, _, _ -> PlaybackFailed(p, ViewerApiError.StreamNotFound()) },
        "PlaybackFailed(Network)" to { p, _, _ -> PlaybackFailed(p, network()) },
        "PlaybackFailed(Unexpected)" to { p, _, _ -> PlaybackFailed(p, ViewerApiError.Unexpected(401, "")) },
        "PlaybackUnusable" to { p, _, _ -> PlaybackUnusable(p) },
        "Connected" to { _, a, _ -> Connected(a) },
        "ConnectedFor10s" to { p, _, _ -> ConnectedFor10s(p) },
        "Lost" to { _, a, _ -> Lost(a) },
        "WhepRejected(404)" to { _, a, _ -> WhepRejected(a, 404, false) },
        "WhepRejected(400 codec)" to { _, a, _ -> WhepRejected(a, 400, true) },
        "WhepRejected(404 codec)" to { _, a, _ -> WhepRejected(a, 404, true) },
        "WhepRejected(401)" to { _, a, _ -> WhepRejected(a, 401, false) },
        "WhepRejected(no answer)" to { _, a, _ -> WhepRejected(a, null, false) },
        "CannotDecode(H.265)" to { _, a, _ -> CannotDecode(a, "H.265", false) },
        "CannotDecode(unknown)" to { _, a, _ -> CannotDecode(a, null, false) },
        "CannotDecode(AV1 overloaded)" to { _, a, _ -> CannotDecode(a, "AV1", true) },
        "CannotDecode(unknown overloaded)" to { _, a, _ -> CannotDecode(a, null, true) },
        "Unavailable" to { _, a, _ -> Unavailable(a) },
        "TimerFired" to { p, _, _ -> TimerFired(p) },
        "Polled(gone)" to { p, _, _ -> Polled(p, null) },
        "Polled(live)" to { p, _, _ -> Polled(p, live) },
        "Polled(stopped from the panel)" to { p, _, _ -> Polled(p, panelStopped) },
        "PollFailed" to { p, _, _ -> PollFailed(p) },
        "PollFailed(Network)" to { p, _, _ -> PollFailed(p, network()) },
        "PollFailed(Unauthorized)" to { p, _, _ -> PollFailed(p, unauthorized) },
        "PollFailed(AccountBlocked)" to { p, _, _ -> PollFailed(p, blocked) },
        "AccessChecked(listed)" to { _, _, c -> AccessChecked(c, live) },
        "AccessChecked(stopped from the panel)" to { _, _, c -> AccessChecked(c, panelStopped) },
        "AccessChecked(gone)" to { _, _, c -> AccessChecked(c, null) },
        "AccessCheckFailed" to { _, _, c -> AccessCheckFailed(c) },
        "AccessCheckFailed(Network)" to { _, _, c -> AccessCheckFailed(c, network()) },
        "AccessCheckFailed(Unexpected)" to { _, _, c -> AccessCheckFailed(c, ViewerApiError.Unexpected(503, "")) },
        "AccessCheckFailed(NoAccess)" to { _, _, c -> AccessCheckFailed(c, ViewerApiError.NoAccess()) },
        "AccessCheckFailed(Unauthorized)" to { _, _, c -> AccessCheckFailed(c, unauthorized) },
        "AccessCheckFailed(AccountBlocked)" to { _, _, c -> AccessCheckFailed(c, blocked) },
        "Close" to { _, _, _ -> Close }
    )

    private val states: Map<String, PreviewState> = linkedMapOf(
        "awaiting playback" to PreviewState(PreviewPhase.Connecting(2), seq = 50, attempt = NONE, pending = 50),
        "connecting" to PreviewState(PreviewPhase.Connecting(2), seq = 51, attempt = 51, pending = NONE),
        "playing" to PreviewState(PreviewPhase.Playing(2), seq = 52, attempt = 51, pending = 52),
        "playing for 10 s" to PreviewState(PreviewPhase.Playing(0), seq = 53, attempt = 51, pending = NONE, check = 53),
        "reconnecting" to PreviewState(PreviewPhase.Reconnecting(2, 2_000), seq = 52, attempt = NONE, pending = 52),
        "stopped" to PreviewState(PreviewPhase.Stopped(StopReasonText.DEVICE_STOP, 2), seq = 52, attempt = NONE, pending = 52),
        "closed" to PreviewState(PreviewPhase.Closed(CloseMessage.NoAccess), seq = 52, attempt = NONE, pending = NONE)
    )

    private class Row(val state: PreviewState, val effects: List<PreviewEffect>)

    private fun closedAt(seq: Long, message: CloseMessage?) = PreviewState(PreviewPhase.Closed(message), seq, NONE, NONE)

    private val table: Map<Pair<String, String>, Row> = buildMap {
        fun row(state: String, input: String, to: PreviewState, vararg effects: PreviewEffect) = put(state to input, Row(to, effects.toList()))

        row("awaiting playback", "PlaybackIssued", PreviewState(PreviewPhase.Connecting(2), 51, attempt = 51, pending = NONE), StartWhep(51))
        row("awaiting playback", "PlaybackFailed(Unauthorized)", closedAt(50, null), StopWhep)
        row("awaiting playback", "PlaybackFailed(AccountBlocked)", closedAt(50, null), StopWhep)
        row("awaiting playback", "PlaybackFailed(NoAccess)", closedAt(50, CloseMessage.NoAccess), StopWhep, RefreshList)
        row("awaiting playback", "PlaybackFailed(StreamNotFound)", closedAt(50, CloseMessage.StreamGone), StopWhep, RefreshList)
        row("awaiting playback", "PlaybackFailed(Network)", PreviewState(PreviewPhase.Reconnecting(3, 5_000), 51, NONE, 51), Wait(51, 5_000))
        row("awaiting playback", "PlaybackFailed(Unexpected)", PreviewState(PreviewPhase.Reconnecting(3, 5_000), 51, NONE, 51), Wait(51, 5_000))
        row("awaiting playback", "PlaybackUnusable", closedAt(50, CloseMessage.UnsupportedAddress), StopWhep)
        row("awaiting playback", "Close", closedAt(50, null), StopWhep)

        val reconnectAfterWhep = PreviewState(PreviewPhase.Reconnecting(3, 5_000), 52, NONE, 52)
        row("connecting", "Connected", PreviewState(PreviewPhase.Playing(2), 52, 51, 52), WatchConnection(52, 10_000))
        row("connecting", "Lost", reconnectAfterWhep, StopWhep, Wait(52, 5_000))
        row("connecting", "WhepRejected(404)", PreviewState(PreviewPhase.Stopped(null, 2), 52, NONE, 52), StopWhep, Poll(52, 2_000))
        row("connecting", "WhepRejected(400 codec)", closedAt(51, CloseMessage.NoDecoder(null)), StopWhep)
        row("connecting", "WhepRejected(404 codec)", closedAt(51, CloseMessage.NoDecoder(null)), StopWhep)
        row("connecting", "WhepRejected(401)", reconnectAfterWhep, StopWhep, Wait(52, 5_000))
        row("connecting", "WhepRejected(no answer)", reconnectAfterWhep, StopWhep, Wait(52, 5_000))

        listOf("connecting" to 51L, "playing" to 52L, "playing for 10 s" to 53L).forEach { (s, seq) ->
            row(s, "CannotDecode(H.265)", closedAt(seq, CloseMessage.NoDecoder("H.265")), StopWhep)
            row(s, "CannotDecode(unknown)", closedAt(seq, CloseMessage.NoDecoder(null)), StopWhep)
            row(s, "CannotDecode(AV1 overloaded)", closedAt(seq, CloseMessage.Overloaded("AV1")), StopWhep)
            row(s, "CannotDecode(unknown overloaded)", closedAt(seq, CloseMessage.Overloaded("?")), StopWhep)
            row(s, "Unavailable", closedAt(seq, CloseMessage.PlayerUnavailable), StopWhep)
            row(s, "Close", closedAt(seq, null), StopWhep)
        }

        row("playing", "ConnectedFor10s", PreviewState(PreviewPhase.Playing(0), 53, 51, NONE, check = 53), CheckAccess(53, 300_000))
        row("playing", "Lost", PreviewState(PreviewPhase.Reconnecting(3, 5_000), 53, NONE, 53), StopWhep, Wait(53, 5_000))
        row("playing for 10 s", "Lost", PreviewState(PreviewPhase.Reconnecting(1, 1_000), 54, NONE, 54), StopWhep, Wait(54, 1_000))

        val checkedAgain = PreviewState(PreviewPhase.Playing(0), 54, 51, NONE, check = 54)
        listOf("AccessChecked(listed)", "AccessChecked(stopped from the panel)", "AccessCheckFailed", "AccessCheckFailed(Network)", "AccessCheckFailed(Unexpected)",
            "AccessCheckFailed(NoAccess)").forEach { row("playing for 10 s", it, checkedAgain, CheckAccess(54, 300_000)) }
        row("playing for 10 s", "AccessChecked(gone)", closedAt(53, CloseMessage.StreamGone), StopWhep, RefreshList)
        row("playing for 10 s", "AccessCheckFailed(Unauthorized)", closedAt(53, null), StopWhep)
        row("playing for 10 s", "AccessCheckFailed(AccountBlocked)", closedAt(53, null), StopWhep)

        row("reconnecting", "TimerFired", PreviewState(PreviewPhase.Connecting(2), 53, NONE, 53), RequestPlayback(53))
        row("reconnecting", "Close", closedAt(52, null), StopWhep)

        row("stopped", "Polled(gone)", closedAt(52, CloseMessage.StreamGone), RefreshList)
        row("stopped", "Polled(live)", PreviewState(PreviewPhase.Connecting(3), 53, NONE, 53), RequestPlayback(53))
        row("stopped", "Polled(stopped from the panel)", PreviewState(PreviewPhase.Stopped(StopReasonText.PANEL_STOP, 2), 53, NONE, 53), Poll(53, 10_000))
        row("stopped", "PollFailed", PreviewState(PreviewPhase.Stopped(StopReasonText.DEVICE_STOP, 2), 53, NONE, 53), Poll(53, 10_000))
        row("stopped", "PollFailed(Network)", PreviewState(PreviewPhase.Stopped(StopReasonText.DEVICE_STOP, 2), 53, NONE, 53), Poll(53, 10_000))
        row("stopped", "PollFailed(Unauthorized)", closedAt(52, null), StopWhep)
        row("stopped", "PollFailed(AccountBlocked)", closedAt(52, null), StopWhep)
        row("stopped", "Close", closedAt(52, null), StopWhep)
    }

    @Test fun everyPairFollowsTheTable() {
        val names = inputs.map { it.first }.toSet()
        table.keys.forEach { (s, i) -> assertTrue(s in states && i in names, "unknown row $s × $i") }
        states.forEach { (stateName, state) ->
            inputs.forEach { (inputName, input) ->
                val step = PreviewMachine.next(state, input(state.pending, state.attempt, state.check))
                val row = table[stateName to inputName]
                val expectedState = row?.state ?: state
                val expectedEffects = row?.effects ?: emptyList()
                assertEquals(expectedState, step.state, "$stateName × $inputName")
                assertEquals(expectedEffects, step.effects, "$stateName × $inputName")
            }
        }
    }

    @Test fun inputsWithAnotherIdChangeNothing() {
        val ids = listOf(NONE, 7L, 49L, 50L, 51L, 52L, 53L, 54L, 1_000_051L)
        states.forEach { (stateName, state) ->
            ids.filter { (it != state.pending && it != state.attempt && it != state.check) || it == NONE }.forEach { id ->
                inputs.filter { it.first != "Close" }.forEach { (inputName, input) ->
                    val step = PreviewMachine.next(state, input(id, id, id))
                    assertEquals(state, step.state, "$stateName × $inputName($id)"); assertTrue(step.effects.isEmpty(), "$stateName × $inputName($id)")
                }
            }
        }
    }

    // The controller carries a step's effects out in order, and the work an effect starts may, run in place, step the machine again
    // before the rest are carried out: that effect comes last.
    @Test fun theEffectThatStartsWorkComesLastInEveryStep() {
        val steps = listOf("start" to PreviewMachine.start(baseId = 100)) + states.flatMap { (stateName, state) ->
            inputs.map { (inputName, input) -> "$stateName × $inputName" to PreviewMachine.next(state, input(state.pending, state.attempt, state.check)) }
        }
        steps.forEach { (name, step) ->
            val starting = step.effects.indexOfFirst(::startsWork)
            assertTrue(starting == -1 || starting == step.effects.lastIndex, "$name: ${step.effects}")
        }
        assertTrue(steps.count { (_, step) -> step.effects.size > 1 && startsWork(step.effects.last()) } >= 3)
    }

    private fun startsWork(effect: PreviewEffect): Boolean =
        effect is RequestPlayback || effect is StartWhep || effect is Wait || effect is Poll || effect is WatchConnection || effect is CheckAccess

    // The machine run as the controller will run it: a virtual clock and one timer per awaited id

    private class Driver(baseId: Long) {
        enum class Kind { WAIT, POLL, WATCH, CHECK }

        data class Timer(val due: Long, val id: Long, val kind: Kind)

        var now: Long = 0L
            private set
        lateinit var state: PreviewState
            private set
        val playbackRequestsAt = mutableListOf<Long>()
        private val timers = mutableListOf<Timer>()

        init {
            take(PreviewMachine.start(baseId))
        }

        fun feed(input: PreviewInput): PreviewStep = PreviewMachine.next(state, input).also(::take)

        /** Moves the clock to the earliest timer and hands it over; null when none is set. */
        fun nextTimer(): Timer? = timers.minByOrNull { it.due }?.also { timers.remove(it); now = it.due }

        /** Moves the clock on by [ms], before any timer falls due. */
        fun advance(ms: Long) {
            check(timers.none { it.due <= now + ms }) { "a timer falls due within $ms ms" }
            now += ms
        }

        private fun take(step: PreviewStep) {
            state = step.state
            timers.removeAll { it.id != state.pending && it.id != state.check }
            step.effects.forEach { effect ->
                when (effect) {
                    is Wait -> timers += Timer(now + effect.delayMs, effect.id, Kind.WAIT)
                    is Poll -> timers += Timer(now + effect.delayMs, effect.id, Kind.POLL)
                    is WatchConnection -> timers += Timer(now + effect.delayMs, effect.id, Kind.WATCH)
                    is CheckAccess -> timers += Timer(now + effect.delayMs, effect.id, Kind.CHECK)
                    is RequestPlayback -> playbackRequestsAt += now
                    else -> Unit
                }
            }
        }
    }

    @Test fun onTheClockTheRetriesComeAt1s3s8s18sThenEvery10s() {
        val d = Driver(baseId = 0)
        d.feed(PlaybackIssued(d.state.pending)); d.feed(Connected(d.state.attempt)); d.feed(Lost(d.state.attempt))
        repeat(6) {
            val timer = d.nextTimer() ?: fail("no timer")
            d.feed(TimerFired(timer.id)); d.feed(PlaybackFailed(d.state.pending, network()))
        }
        assertEquals(listOf(0L, 1_000L, 3_000L, 8_000L, 18_000L, 28_000L, 38_000L), d.playbackRequestsAt)
    }

    @Test fun onTheClockALossAt9sContinuesTheDelaysAndALossAfter10sStartsThemOver() {
        val d = Driver(baseId = 0)
        fun connectAfterTheWait() {
            d.feed(TimerFired((d.nextTimer() ?: fail("no wait")).id)); d.feed(PlaybackIssued(d.state.pending)); d.feed(Connected(d.state.attempt))
        }
        d.feed(PlaybackIssued(d.state.pending)); d.feed(Lost(d.state.attempt))
        connectAfterTheWait()
        assertEquals(PreviewPhase.Playing(1), d.state.phase)
        d.advance(9_000); d.feed(Lost(d.state.attempt))
        assertEquals(PreviewPhase.Reconnecting(2, 2_000), d.state.phase)

        connectAfterTheWait()
        val connectedAt = d.now
        val watch = d.nextTimer() ?: fail("no watch")
        assertEquals(Driver.Kind.WATCH, watch.kind); assertEquals(connectedAt + 10_000, watch.due)
        d.feed(ConnectedFor10s(watch.id)); d.feed(Lost(d.state.attempt))
        assertEquals(PreviewPhase.Reconnecting(1, 1_000), d.state.phase)
    }

    @Test fun onTheClockAStoppedStreamIsAskedAboutEvery10s() {
        val d = Driver(baseId = 0)
        d.feed(PlaybackIssued(d.state.pending)); d.feed(WhepRejected(d.state.attempt, 404, false))
        val askedAt = mutableListOf<Long>()
        listOf<(Long) -> PreviewInput>({ Polled(it, offline("device_stop")) }, { PollFailed(it) }, { Polled(it, offline(null)) }, { Polled(it, live) })
            .forEach { answer -> val timer = d.nextTimer() ?: fail("no poll"); assertEquals(Driver.Kind.POLL, timer.kind); askedAt += d.now; d.feed(answer(timer.id)) }
        assertEquals(listOf(0L, 10_000L, 20_000L, 30_000L), askedAt)
        assertEquals(listOf(0L, 30_000L), d.playbackRequestsAt)
    }

    @Test fun onTheClockAPlayingPreviewChecksItsAccess5MinutesAfterTheWatchAndThenEvery5Minutes() {
        val d = Driver(baseId = 0)
        d.feed(PlaybackIssued(d.state.pending)); d.feed(Connected(d.state.attempt))
        val checkedAt = mutableListOf<Long>()
        listOf<(Long) -> PreviewInput>({ ConnectedFor10s(it) }, { AccessChecked(it, live) }, { AccessCheckFailed(it, network()) }, { AccessCheckFailed(it) })
            .forEach { answer ->
                val timer = d.nextTimer() ?: fail("no timer")
                if (timer.kind == Driver.Kind.CHECK) checkedAt += d.now
                d.feed(answer(timer.id))
            }
        assertEquals(listOf(310_000L, 610_000L, 910_000L), checkedAt)
        assertEquals(PreviewPhase.Playing(0), d.state.phase)
        val last = d.nextTimer() ?: fail("no check")
        assertEquals(Driver.Kind.CHECK, last.kind); assertEquals(1_210_000L, d.now)
        d.feed(AccessChecked(last.id, null))
        assertEquals(PreviewPhase.Closed(CloseMessage.StreamGone), d.state.phase); assertEquals(null, d.nextTimer())
    }

    @Test fun aRandomRunKeepsEveryPromise() {
        val random = Random(20_261_209L)
        val issued = HashSet<Long>()
        val startedAttempts = HashSet<Long>()
        val errors = listOf(unauthorized, blocked, ViewerApiError.NoAccess(), ViewerApiError.StreamNotFound(), network(), ViewerApiError.Unexpected(500, ""))
        val streams = listOf(null, live, offline("device_stop"), offline(null))
        var base = 0L
        var d = Driver(base)
        var seen = mutableListOf(d.state.pending)
        issued += d.state.pending
        var closes = 0
        var checksAnswered = 0
        repeat(60_000) { step ->
            val before = d.state
            val timer = if (random.nextInt(4) == 0) d.nextTimer() else null
            val id = if (random.nextInt(4) == 0) seen[random.nextInt(seen.size)] else before.pending
            val attempt = if (random.nextInt(4) == 0) seen[random.nextInt(seen.size)] else before.attempt
            val check = if (random.nextInt(4) == 0) seen[random.nextInt(seen.size)] else before.check
            val input: PreviewInput = when {
                timer != null && timer.kind == Driver.Kind.WAIT -> TimerFired(timer.id)
                timer != null && timer.kind == Driver.Kind.WATCH -> ConnectedFor10s(timer.id)
                timer != null && timer.kind == Driver.Kind.CHECK -> if (random.nextBoolean()) AccessChecked(timer.id, streams[random.nextInt(streams.size)])
                else AccessCheckFailed(timer.id, if (random.nextBoolean()) null else errors[random.nextInt(errors.size)])
                timer != null -> if (random.nextBoolean()) Polled(timer.id, streams[random.nextInt(streams.size)])
                else PollFailed(timer.id, if (random.nextBoolean()) null else errors[random.nextInt(errors.size)])
                random.nextInt(50) == 0 -> Close
                random.nextInt(100) == 0 -> PlaybackUnusable(id)
                else -> when (random.nextInt(11)) {
                    0 -> PlaybackIssued(id)
                    1 -> PlaybackFailed(id, errors[random.nextInt(errors.size)])
                    2 -> Connected(attempt)
                    3 -> Lost(attempt)
                    4 -> WhepRejected(attempt, listOf(null, 400, 401, 404, 500)[random.nextInt(5)], random.nextInt(4) == 0)
                    5 -> CannotDecode(attempt, listOf(null, "H.265", "AV1")[random.nextInt(3)], random.nextBoolean())
                    6 -> Unavailable(attempt)
                    7 -> ConnectedFor10s(id)
                    8 -> AccessChecked(check, streams[random.nextInt(streams.size)])
                    9 -> AccessCheckFailed(check, if (random.nextBoolean()) null else errors[random.nextInt(errors.size)])
                    else -> TimerFired(id)
                }
            }
            val result = d.feed(input)
            val where = "step $step: $before × $input → ${result.state} ${result.effects}"
            val after = result.state
            val effects = result.effects
            if ((input is AccessChecked && input.id == before.check || input is AccessCheckFailed && input.id == before.check) && before.check != NONE) checksAnswered++

            if (before.phase is PreviewPhase.Closed || after == before) assertTrue(effects.isEmpty(), where)
            if (before.phase is PreviewPhase.Closed) assertEquals(before, after, where)
            assertTrue(effects.count(::startsWork) <= 1, where)
            effects.indexOfFirst(::startsWork).let { assertTrue(it == -1 || it == effects.lastIndex, where) }
            if (StopWhep in effects) assertEquals(StopWhep, effects.first(), where)
            if (before.attempt != NONE && after.attempt != before.attempt) assertTrue(StopWhep in effects, where)
            effects.forEach { effect ->
                when (effect) {
                    is RequestPlayback -> {
                        assertTrue(issued.add(effect.id), where); assertEquals(after.pending, effect.id, where); assertTrue(effect.id > before.seq, where)
                    }
                    is StartWhep -> {
                        assertTrue(input is PlaybackIssued && input.id == before.pending && before.attempt == NONE, where)
                        assertTrue(startedAttempts.add(effect.attempt), where); assertEquals(after.attempt, effect.attempt, where)
                    }
                    is Wait -> {
                        assertEquals(after.pending, effect.id, where); assertTrue(effect.delayMs in PreviewMachine.RECONNECT_DELAYS_MS, where)
                    }
                    is Poll -> {
                        assertEquals(after.pending, effect.id, where)
                        assertTrue(effect.delayMs == 0L || effect.delayMs in PreviewMachine.RECONNECT_DELAYS_MS, where)
                    }
                    is WatchConnection -> {
                        assertTrue(input is Connected, where); assertEquals(after.pending, effect.id, where)
                        assertEquals(PreviewMachine.CONNECTED_FOR_MS, effect.delayMs, where)
                    }
                    is CheckAccess -> {
                        assertTrue(before.phase is PreviewPhase.Playing && after.phase is PreviewPhase.Playing, where)
                        assertTrue(input is ConnectedFor10s || input is AccessChecked || input is AccessCheckFailed, where)
                        assertEquals(after.check, effect.id, where); assertTrue(effect.id > before.seq, where)
                        assertEquals(ACCESS_CHECK_INTERVAL_MS, effect.delayMs, where)
                    }
                    StopWhep, RefreshList -> Unit
                }
            }
            when (val phase = after.phase) {
                is PreviewPhase.Connecting -> assertTrue((after.pending == NONE) != (after.attempt == NONE), where)
                is PreviewPhase.Playing ->
                    assertTrue(after.attempt != NONE && (after.pending != NONE) != (after.check != NONE) && (after.pending != NONE || phase.failures == 0), where)
                is PreviewPhase.Reconnecting, is PreviewPhase.Stopped -> assertTrue(after.pending != NONE && after.attempt == NONE, where)
                is PreviewPhase.Closed -> assertTrue(after.pending == NONE && after.attempt == NONE, where)
            }
            if (after.phase !is PreviewPhase.Playing) assertEquals(NONE, after.check, where)
            if (after.pending != NONE) seen.add(after.pending)
            if (after.check != NONE) seen.add(after.check)
            if (after.attempt != NONE) seen.add(after.attempt)

            if (after.phase is PreviewPhase.Closed) {
                closes++
                seen.toSet().forEach { old ->
                    inputs.forEach { (name, make) ->
                        val late = PreviewMachine.next(after, make(old, old, old))
                        assertEquals(after, late.state, "$where; late $name($old)"); assertTrue(late.effects.isEmpty(), "$where; late $name($old)")
                    }
                }
                base += 1_000_000
                d = Driver(base)
                seen = mutableListOf(d.state.pending)
                assertTrue(issued.add(d.state.pending), where)
            }
        }
        assertTrue(closes > 100, "only $closes previews closed")
        assertTrue(startedAttempts.size > 1_000, "only ${startedAttempts.size} attempts started")
        assertTrue(checksAnswered > 100, "only $checksAnswered access checks answered")
    }

    private companion object {
        const val MACHINE_SOURCE = "src/main/java/info/dvkr/screenstream/viewer/PreviewMachine.kt"
    }
}
