package info.dvkr.screenstream.common.remote

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The bug these pin: `RemoteStopController` used to take its baseline on the first SUCCESSFUL poll of
 * a run, so a session that started (or an `isStreaming` flap that restarted the loop) while the phone
 * could not reach the server adopted the operator's Stop as its own baseline and compared that value
 * against itself forever - the remote kill switch dead for the rest of a session that auto-reconnect
 * now keeps alive indefinitely.
 */
class RemoteStopMarkerTrackerTest {

    @Test
    fun theFirstObservedMarkerIsOnlyABaseline() {
        val tracker = RemoteStopMarkerTracker()
        assertFalse(tracker.onMarkerObserved("2026-09-20T10:00:00Z"), "the first observation must never act")
    }

    @Test
    fun aChangedMarkerIsAFreshRemoteStop() {
        val tracker = RemoteStopMarkerTracker()
        assertFalse(tracker.onMarkerObserved(null))
        assertTrue(tracker.onMarkerObserved("2026-09-20T10:00:00Z"))
    }

    @Test
    fun theSameMarkerNeverStopsTwice() {
        val tracker = RemoteStopMarkerTracker()
        assertFalse(tracker.onMarkerObserved(null))
        assertTrue(tracker.onMarkerObserved("2026-09-20T10:00:00Z"))
        // Idempotency: the command that already stopped one session must not stop the next one, which
        // is why the marker is recorded on the acting path too.
        assertFalse(tracker.onMarkerObserved("2026-09-20T10:00:00Z"))
        assertFalse(tracker.onMarkerObserved("2026-09-20T10:00:00Z"))
        assertTrue(tracker.onMarkerObserved("2026-09-20T10:05:00Z"), "a later press is a new command")
    }

    // The regression this fix exists for.
    @Test
    fun aStopPressedWhileOfflineIsActedOnByTheFirstSuccessfulPollAfterTheOutage() {
        val tracker = RemoteStopMarkerTracker()
        // Session 1, online: nothing requested yet.
        assertFalse(tracker.onMarkerObserved(null))
        assertFalse(tracker.onMarkerObserved(null))
        // The link dies. Every poll throws, so the tracker is NOT fed at all (the caller only feeds
        // successful polls) - and an isStreaming flap restarts the loop without resetting the memory.
        // The operator presses Stop during the outage; connectivity returns.
        assertTrue(
            tracker.onMarkerObserved("2026-09-20T10:00:00Z"),
            "the first successful poll after the outage must see the press, not adopt it as a baseline"
        )
    }

    @Test
    fun aFlapDoesNotReBaselineAndDoesNotReStop() {
        val tracker = RemoteStopMarkerTracker()
        assertFalse(tracker.onMarkerObserved("2026-09-20T09:00:00Z"))   // an old, already applied command
        // Microphone toggle / restart: the poll loop is cancelled and re-launched, same process.
        assertFalse(tracker.onMarkerObserved("2026-09-20T09:00:00Z"), "a restart must not replay an old command")
        assertTrue(tracker.onMarkerObserved("2026-09-20T09:30:00Z"))
    }

    @Test
    fun aMarkerGoingBackToNullIsNotAStop() {
        val tracker = RemoteStopMarkerTracker()
        assertFalse(tracker.onMarkerObserved("2026-09-20T10:00:00Z"))
        // Defensive: the server never clears stop_requested_at, but a null must never be read as a
        // fresh command, or a stream would stop on a server/database reset.
        assertFalse(tracker.onMarkerObserved(null))
        assertTrue(tracker.onMarkerObserved("2026-09-20T10:00:00Z"), "the same value after a null is a change again")
    }
}
