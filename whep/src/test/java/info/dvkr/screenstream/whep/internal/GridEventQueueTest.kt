package info.dvkr.screenstream.whep.internal

import android.graphics.SurfaceTexture
import android.view.Surface
import info.dvkr.screenstream.whep.WhepEvent
import info.dvkr.screenstream.whep.WhepMedia
import info.dvkr.screenstream.whep.grid.GridEvent
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GridEventQueueTest {

    private fun GridEventQueue.next(count: Int): List<GridEvent> = runBlocking { withTimeout(2_000) { events.take(count).toList() } }

    @Test
    fun eventsWaitForTheCollector() {
        val queue = GridEventQueue()
        val sent = listOf(
            GridEvent.Tile(1, WhepEvent.Answered(11, WhepMedia("H.264", true))), GridEvent.Rate(1, 11, 30), GridEvent.Overloaded(0),
            GridEvent.NoDecoder(2, 21, dropped = true), GridEvent.Tile(2, WhepEvent.Lost(21, "disconnected"))
        )
        sent.forEach { assertTrue(queue.offer(it)) }
        assertEquals(sent.take(2), queue.next(2))
        assertEquals(sent.drop(2), queue.next(3))
    }

    @Test
    fun beyondTheLimitOnlyPictureAndSoundNewsIsDropped() {
        val queue = GridEventQueue(limit = 2)
        val surface = Surface(SurfaceTexture(0))
        assertTrue(queue.offer(GridEvent.Tile(1, WhepEvent.Playing(11, 1920, 1080))))
        assertTrue(queue.offer(GridEvent.Tile(2, WhepEvent.Playing(21, 1920, 1080))))
        assertFalse(queue.offer(GridEvent.Tile(1, WhepEvent.Playing(11, 1280, 720))))
        assertFalse(queue.offer(GridEvent.Tile(1, WhepEvent.AudioReceived(11))))
        assertFalse(queue.offer(GridEvent.Tile(1, WhepEvent.Answered(12, WhepMedia("H.264", false)))))
        val kept = listOf(
            GridEvent.Tile(1, WhepEvent.Lost(11, "connection failed")), GridEvent.NoDecoder(2, 21, dropped = true), GridEvent.Overloaded(0),
            GridEvent.Rate(2, 21, 60), GridEvent.FrameDrawn(2, 21, surface, 1920, 1080),
            GridEvent.Tile(2, WhepEvent.SurfaceFailed(21, surface, "render thread failed: RuntimeException"))
        )
        kept.forEach { assertTrue(queue.offer(it), "$it must be kept") }
        assertEquals(listOf(GridEvent.Tile(1, WhepEvent.Playing(11, 1920, 1080)), GridEvent.Tile(2, WhepEvent.Playing(21, 1920, 1080))) + kept, queue.next(8))
        assertTrue(queue.offer(GridEvent.Tile(1, WhepEvent.AudioReceived(11))), "delivered events no longer count against the limit")
    }

    @Test
    fun theDefaultLimitIs256() {
        val queue = GridEventQueue()
        val accepted = (1..257).map { queue.offer(GridEvent.Tile(1, WhepEvent.Playing(11, it, it))) }
        assertEquals(List(256) { true } + false, accepted)
    }
}
