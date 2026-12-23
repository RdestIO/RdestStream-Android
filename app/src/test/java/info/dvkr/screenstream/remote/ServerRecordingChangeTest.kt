package info.dvkr.screenstream.remote

import info.dvkr.screenstream.remote.ServerRecordingChange.Notify
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerRecordingChangeTest {

    /** Drives a real switch the way ServerRecordingController does: the rule sees each step it applies. */
    private class Run(var streaming: Boolean = true) {
        val switch = ServerRecordingSwitch()

        fun step(action: ServerRecordingSwitch.() -> Unit): Notify? {
            val before = switch.state
            switch.action()
            return ServerRecordingChange.of(before, switch.state, streaming)
        }

        fun read(value: Boolean?): Notify? = step { onRead(beginRead(), value) }
    }

    @Test
    fun theFirstValueIsNotAChange() {
        assertNull(ServerRecordingChange.of(previous = null, current = true, byThisPhone = false, streaming = true))
        val run = Run()
        assertNull(run.read(true))
        // A pairing change forgets the value: the first read for the new pairing is a first value again.
        assertNull(run.step { reset() })
        assertNull(run.read(false))
    }

    @Test
    fun theSameValueIsNotAChange() {
        assertNull(ServerRecordingChange.of(previous = true, current = true, byThisPhone = false, streaming = true))
        val run = Run()
        run.read(true)
        assertNull(run.read(true))
    }

    @Test
    fun thisPhonesOwnChangeIsNotSignalled() {
        assertNull(ServerRecordingChange.of(previous = false, current = true, byThisPhone = true, streaming = true))
        val run = Run()
        run.read(false)
        assertNull(run.step { beginWrite() })
        assertNull(run.step { onWritten(true) })
        assertNull(run.read(true))
    }

    @Test
    fun aChangeOutsideAStreamIsNotSignalled() {
        assertNull(ServerRecordingChange.of(previous = false, current = true, byThisPhone = false, streaming = false))
        val run = Run(streaming = false)
        run.read(false)
        assertNull(run.read(true))
        run.streaming = true
        assertNull(run.read(true))
    }

    @Test
    fun aChangeMadeElsewhereDuringAStreamIsSignalled() {
        assertEquals(Notify(true), ServerRecordingChange.of(previous = false, current = true, byThisPhone = false, streaming = true))
        assertEquals(Notify(false), ServerRecordingChange.of(previous = true, current = false, byThisPhone = false, streaming = true))
    }

    @Test
    fun twoChangesMadeElsewhereAreSignalledInTurn() {
        val run = Run()
        assertNull(run.read(false))
        assertEquals(Notify(true), run.read(true))
        assertEquals(Notify(false), run.read(false))
    }

    @Test
    fun aChangeDuringThisPhonesWriteIsSignalledOnlyWhenTheFinalValueDiffersFromTheWrittenOne() {
        // The phone writes true while the panel sets false.
        fun writeTrueWhileThePanelSetsFalse(run: Run) {
            run.read(false)
            run.step { beginWrite() }
            val begunDuringTheWrite = run.switch.beginRead()
            assertNull(run.read(false))
            assertNull(run.step { onWritten(true) })
            assertNull(run.step { onRead(begunDuringTheWrite, false) })
        }

        // The panel's change reached the server after the phone's.
        val panelLast = Run()
        writeTrueWhileThePanelSetsFalse(panelLast)
        assertEquals(Notify(false), panelLast.read(false))

        // The phone's change reached the server after the panel's.
        val phoneLast = Run()
        writeTrueWhileThePanelSetsFalse(phoneLast)
        assertNull(phoneLast.read(true))
    }

    @Test
    fun valuesThatBecomeUnknownAreNotSignalled() {
        val run = Run()
        run.read(true)
        assertNull(run.read(null))
        val written = Run()
        written.read(true)
        written.step { beginWrite() }
        assertNull(written.step { onWriteNotSupported() })
    }

    @Test
    fun theDotShowsOnlyWhileStreamingAndTheServerRecords() {
        assertTrue(ServerRecordingState(enabled = true).recordsStream(streaming = true))
        assertTrue(ServerRecordingState(enabled = true, pending = true).recordsStream(streaming = true))
        assertFalse(ServerRecordingState(enabled = true).recordsStream(streaming = false))
        assertFalse(ServerRecordingState(enabled = false).recordsStream(streaming = true))
        assertFalse(ServerRecordingState().recordsStream(streaming = true))
        assertFalse(ServerRecordingState(supported = false, enabled = true).recordsStream(streaming = true))
    }
}
