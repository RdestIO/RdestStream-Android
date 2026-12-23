package info.dvkr.screenstream.whep

import android.content.Context
import android.view.Surface
import info.dvkr.screenstream.whep.internal.WhepEngine
import kotlinx.coroutines.flow.Flow

/**
 * Receive-only WHEP player. Its peer connection factory, EGL context, audio device module and thread are its own,
 * none shared with the app's WebRTC publish.
 */
public class WhepPlayer(context: Context) : StreamPlayer {

    private val engine = WhepEngine(context.applicationContext ?: context)

    override val events: Flow<WhepEvent> = engine.events

    override fun play(attempt: Long, signaling: WhepSignaling): Unit = engine.play(attempt, signaling)

    override fun stopPlayback(): Unit = engine.stopPlayback()

    override fun setAudioEnabled(enabled: Boolean): Unit = engine.setAudioEnabled(enabled)

    override fun attachSurface(surface: Surface): Unit = engine.attachSurface(surface)

    override fun detachSurface(surface: Surface): Unit = engine.detachSurface(surface)

    override fun release(): Unit = engine.release()
}
