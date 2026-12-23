package info.dvkr.screenstream.viewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The service's stop handshake against a system that stops a service only for the last start it sent. */
class StreamPreviewServiceStopTest {

    private class System {
        var sent = 0
        val stopsAsked = mutableListOf<Int>()

        fun start(): Int = ++sent

        fun stopSelfResult(startId: Int): Boolean {
            stopsAsked += startId
            return startId == sent
        }
    }

    private val system = System()
    private val stop = StreamPreviewServiceStop()

    @Test fun nothingStopsBeforeTheServiceIsForeground() {
        stop.started(system.start())
        assertFalse(stop.stopIfEnded({ true }, system::stopSelfResult))
        assertTrue(system.stopsAsked.isEmpty())
        assertTrue(stop.closesPreviewOnDestroy)
    }

    // The preview closed before onCreate: the stop in onCreate names no start yet, the one in onStartCommand does.
    @Test fun aCloseBeforeTheServiceIsCreatedStopsItAtItsStart() {
        val startId = system.start()
        stop.wentForeground()
        assertFalse(stop.stopIfEnded({ true }, system::stopSelfResult))
        stop.started(startId)
        assertTrue(stop.stopIfEnded({ true }, system::stopSelfResult))
        assertEquals(listOf(0, 1), system.stopsAsked)
        assertFalse(stop.closesPreviewOnDestroy)
    }

    @Test fun aCloseBetweenCreateAndStartStopsItAtItsStart() {
        val startId = system.start()
        stop.wentForeground()
        assertFalse(stop.stopIfEnded({ false }, system::stopSelfResult))
        assertFalse(stop.stopIfEnded({ true }, system::stopSelfResult))
        stop.started(startId)
        assertTrue(stop.stopIfEnded({ true }, system::stopSelfResult))
        assertFalse(stop.closesPreviewOnDestroy)
    }

    // A preview opened while the last one was ending sends a start this instance has not seen: it keeps running for it.
    @Test fun aStartSentSinceKeepsTheService() {
        stop.wentForeground()
        stop.started(system.start())
        system.start()
        assertFalse(stop.stopIfEnded({ true }, system::stopSelfResult))
        assertTrue(stop.closesPreviewOnDestroy)
        stop.started(system.sent)
        assertFalse(stop.stopIfEnded({ false }, system::stopSelfResult))
        assertTrue(stop.stopIfEnded({ true }, system::stopSelfResult))
    }

    // Reopened after the stop and before onDestroy: the next instance plays the new preview, which this one must not close.
    @Test fun aServiceThatStoppedItselfStopsOnceAndClosesNothingOnDestroy() {
        stop.wentForeground()
        stop.started(system.start())
        assertTrue(stop.stopIfEnded({ true }, system::stopSelfResult))
        system.start()
        assertFalse(stop.stopIfEnded({ true }, system::stopSelfResult))
        assertEquals(listOf(1), system.stopsAsked)
        assertFalse(stop.closesPreviewOnDestroy)
    }

    @Test fun anOpenPreviewKeepsTheServiceAndIsClosedWhenTheSystemEndsIt() {
        stop.wentForeground()
        stop.started(system.start())
        var asked = 0
        assertFalse(stop.stopIfEnded({ asked++; false }, system::stopSelfResult))
        assertEquals(1, asked)
        assertTrue(system.stopsAsked.isEmpty())
        assertTrue(stop.closesPreviewOnDestroy)
    }
}
