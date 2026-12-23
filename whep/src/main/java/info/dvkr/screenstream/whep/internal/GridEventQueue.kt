package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.WhepEvent
import info.dvkr.screenstream.whep.grid.GridEvent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import java.util.concurrent.atomic.AtomicInteger

/**
 * The grid's events for one collector at a time, kept while nobody collects. Beyond [limit] undelivered events only
 * [GridEvent.Tile] with [WhepEvent.Answered], [WhepEvent.Playing] or [WhepEvent.AudioReceived] is dropped.
 */
internal class GridEventQueue(private val limit: Int = 256) {

    private val channel = Channel<GridEvent>(Channel.UNLIMITED)
    private val undelivered = AtomicInteger()

    val events: Flow<GridEvent> = channel.receiveAsFlow().onEach { undelivered.decrementAndGet() }

    /** Any thread. False when [event] was dropped. */
    fun offer(event: GridEvent): Boolean {
        val droppable = event is GridEvent.Tile &&
            (event.event is WhepEvent.Answered || event.event is WhepEvent.Playing || event.event is WhepEvent.AudioReceived)
        if (droppable && undelivered.get() >= limit) return false
        undelivered.incrementAndGet()
        return channel.trySend(event).isSuccess
    }
}
