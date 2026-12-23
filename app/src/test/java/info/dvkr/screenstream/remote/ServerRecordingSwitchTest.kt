package info.dvkr.screenstream.remote

import info.dvkr.screenstream.pairing.ServerRecordingResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerRecordingSwitchTest {

    private val s = ServerRecordingSwitch()
    private fun read(value: Boolean?) = s.onRead(s.beginRead(), value)

    @Test
    fun aReadSetsTheState() {
        read(true)
        assertEquals(ServerRecordingState(enabled = true), s.state)
    }

    @Test
    fun aServerWithoutTheFieldHidesTheSwitchUntilReset() {
        read(null)
        assertFalse(s.state.supported)
        read(true)
        assertFalse(s.state.supported)
        s.reset()
        assertEquals(ServerRecordingState(), s.state)
    }

    @Test
    fun noWriteWhileUnknownOrPending() {
        assertFalse(s.beginWrite())
        read(false)
        assertTrue(s.beginWrite())
        assertFalse(s.beginWrite())
    }

    @Test
    fun theNewValueShowsOnlyAfterTheServerAnswers() {
        read(false)
        s.beginWrite()
        assertEquals(ServerRecordingState(enabled = false, pending = true), s.state)
        s.onWritten(true)
        assertEquals(ServerRecordingState(enabled = true), s.state)
    }

    @Test
    fun aFailedWriteKeepsTheOldValueAndFlagsIt() {
        read(false)
        s.beginWrite()
        s.onWriteFailed()
        assertEquals(ServerRecordingState(enabled = false, failed = true), s.state)
        s.clearFailure()
        assertFalse(s.state.failed)
    }

    @Test
    fun aNewWriteClearsTheLastFailure() {
        read(false)
        s.beginWrite()
        s.onWriteFailed()
        assertTrue(s.beginWrite())
        assertEquals(ServerRecordingState(enabled = false, pending = true), s.state)
    }

    @Test
    fun notSupportedHidesForTheSession() {
        read(true)
        s.beginWrite()
        s.onWriteNotSupported()
        assertFalse(s.state.supported)
        assertFalse(s.state.pending)
        read(true)
        assertFalse(s.state.supported)
        assertFalse(s.beginWrite())
    }

    @Test
    fun anUnexpectedWriteErrorIsAFailedWrite() {
        read(false)
        s.beginWrite()
        s.onWriteFinished(Result.failure(IllegalStateException("unexpected")))
        assertEquals(ServerRecordingState(enabled = false, failed = true), s.state)
        assertTrue(s.beginWrite())
    }

    @Test
    fun aWriteOutcomeAppliesTheServersAnswer() {
        read(false)
        s.beginWrite()
        s.onWriteFinished(Result.success(ServerRecordingResult.Applied(true)))
        assertEquals(ServerRecordingState(enabled = true), s.state)
        s.beginWrite()
        s.onWriteFinished(Result.success(ServerRecordingResult.NotSupported))
        assertFalse(s.state.supported)
        assertFalse(s.state.pending)
    }

    @Test
    fun aReadBegunBeforeAResetIsDropped() {
        read(true)
        val oldValue = s.beginRead()
        val oldServerWithoutTheField = s.beginRead()
        s.reset()
        s.onRead(oldValue, true)
        s.onRead(oldServerWithoutTheField, null)
        assertEquals(ServerRecordingState(), s.state)
        read(false)
        assertEquals(ServerRecordingState(enabled = false), s.state)
    }

    @Test
    fun aWriteAnsweredAfterAResetIsDropped() {
        read(false)
        s.beginWrite()
        s.reset()
        s.onWritten(true)
        assertEquals(ServerRecordingState(), s.state)
    }

    @Test
    fun aReadStartedBeforeOrDuringAWriteDoesNotUndoIt() {
        read(false)
        val before = s.beginRead()
        s.beginWrite()
        val during = s.beginRead()
        s.onWritten(true)
        s.onRead(before, false)
        s.onRead(during, false)
        assertEquals(true, s.state.enabled)
        read(false)
        assertEquals(false, s.state.enabled)
    }
}
