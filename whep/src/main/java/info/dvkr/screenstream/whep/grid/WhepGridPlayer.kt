package info.dvkr.screenstream.whep.grid

import android.content.Context
import android.view.Surface
import info.dvkr.screenstream.whep.WhepSignaling
import info.dvkr.screenstream.whep.internal.GridEngine
import kotlinx.coroutines.flow.Flow

/** Receive-only WHEP grid player; its factory, EGL context, audio module and thread are its own, shared with nothing else. */
public class WhepGridPlayer(context: Context) : GridPlayer {

    private val engine = GridEngine(context.applicationContext ?: context)

    override val events: Flow<GridEvent> = engine.events

    override fun play(tile: Long, attempt: Long, signaling: WhepSignaling): Unit = engine.play(tile, attempt, signaling)

    override fun stop(tile: Long): Unit = engine.stop(tile)

    override fun setSoundTile(tile: Long?): Unit = engine.setSoundTile(tile)

    override fun attachSurface(tile: Long, surface: Surface): Unit = engine.attachSurface(tile, surface)

    override fun detachSurface(tile: Long, surface: Surface, released: () -> Unit): Unit = engine.detachSurface(tile, surface, released)

    override fun resetLoad(): Unit = engine.resetLoad()

    override fun release(released: () -> Unit): Unit = engine.release(released)
}
