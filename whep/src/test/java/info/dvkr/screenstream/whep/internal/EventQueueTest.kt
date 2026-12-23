package info.dvkr.screenstream.whep.internal

import android.graphics.SurfaceTexture
import android.view.Surface
import info.dvkr.screenstream.whep.WhepEvent
import info.dvkr.screenstream.whep.WhepMedia
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EventQueueTest {

    private fun EventQueue.next(count: Int): List<WhepEvent> = runBlocking { withTimeout(2_000) { events.take(count).toList() } }

    @Test
    fun eventsEmittedWhileNobodyCollectsReachTheNextCollector() {
        val queue = EventQueue()
        val ending = listOf(
            WhepEvent.Lost(1, "disconnected"), WhepEvent.Rejected(2, 404, false), WhepEvent.CannotDecode(3, "H.265", false),
            WhepEvent.Unavailable(4, "no EGL")
        )
        ending.forEach { assertTrue(queue.offer(it)) }
        assertEquals(ending, queue.next(4))
    }

    @Test
    fun aCollectorThatStopsDoesNotTakeLaterEventsWithIt() {
        val queue = EventQueue()
        queue.offer(WhepEvent.Answered(1, WhepMedia("H.264", true)))
        assertEquals(listOf<WhepEvent>(WhepEvent.Answered(1, WhepMedia("H.264", true))), queue.next(1))
        queue.offer(WhepEvent.Playing(1, 1920, 1080))
        queue.offer(WhepEvent.Lost(1, "connection failed"))
        assertEquals(listOf(WhepEvent.Playing(1, 1920, 1080), WhepEvent.Lost(1, "connection failed")), queue.next(2))
    }

    @Test
    fun beyondTheLimitOnlyEndingEventsAreKept() {
        val queue = EventQueue(limit = 3)
        val accepted = (1..5).map { queue.offer(WhepEvent.Playing(1, it, it)) }
        assertEquals(listOf(true, true, true, false, false), accepted)
        assertFalse(queue.offer(WhepEvent.AudioReceived(1)))
        assertTrue(queue.offer(WhepEvent.CannotDecode(1, "AV1", true)))
        assertTrue(queue.offer(WhepEvent.Rejected(2, null, false)))
        assertEquals(
            listOf(
                WhepEvent.Playing(1, 1, 1), WhepEvent.Playing(1, 2, 2), WhepEvent.Playing(1, 3, 3),
                WhepEvent.CannotDecode(1, "AV1", true), WhepEvent.Rejected(2, null, false)
            ),
            queue.next(5)
        )
        assertTrue(queue.offer(WhepEvent.AudioReceived(3)), "delivered events no longer count against the limit")
    }

    // A host uncovers its surface on it: once per attachment, so never dropped.
    @Test
    fun aFrameDrawnToASurfaceIsKeptBeyondTheLimit() {
        val queue = EventQueue(limit = 1)
        val surface = Surface(SurfaceTexture(0))
        assertTrue(queue.offer(WhepEvent.Playing(1, 2, 2)))
        assertTrue(queue.offer(WhepEvent.FrameDrawn(1, surface)))
        assertEquals(listOf(WhepEvent.Playing(1, 2, 2), WhepEvent.FrameDrawn(1, surface)), queue.next(2))
    }
}
