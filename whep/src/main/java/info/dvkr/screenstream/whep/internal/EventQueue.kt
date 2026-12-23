package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.WhepEvent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import java.util.concurrent.atomic.AtomicInteger

/**
 * The player's events for one collector at a time, kept while nobody collects. Beyond [limit] undelivered events only
 * [WhepEvent.Answered], [WhepEvent.Playing] and [WhepEvent.AudioReceived] are dropped; every other event is kept.
 */
internal class EventQueue(private val limit: Int = 64) {

    private val channel = Channel<WhepEvent>(Channel.UNLIMITED)
    private val undelivered = AtomicInteger()

    val events: Flow<WhepEvent> = channel.receiveAsFlow().onEach { undelivered.decrementAndGet() }

    /** Any thread. False when [event] was dropped. */
    fun offer(event: WhepEvent): Boolean {
        val droppable = event is WhepEvent.Answered || event is WhepEvent.Playing || event is WhepEvent.AudioReceived
        if (droppable && undelivered.get() >= limit) return false
        undelivered.incrementAndGet()
        return channel.trySend(event).isSuccess
    }
}
