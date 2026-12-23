package info.dvkr.screenstream.viewer

import android.view.Surface
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.network.ServerHttpClients
import info.dvkr.screenstream.ui.preview.FullScreenOrientation
import info.dvkr.screenstream.whep.StreamPlayer
import info.dvkr.screenstream.whep.WhepEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Keeps the app alive for the preview while the user is in another app. */
internal interface PreviewHost {
    fun start()
    fun stop()
}

/**
 * The one stream preview of the app, from the tap on a stream to its close: it owns the one [StreamPlayer], is the only collector of its
 * events, runs [PreviewMachine] and keeps the surfaces its hosts attach, so a host only attaches and detaches a [Surface] and the
 * playback goes on between hosts. Its coroutines run on [dispatcher] under a scope of its own; a failure ends the preview, never more.
 *
 * Every call but [attachSurface] and [detachSurface] is carried out on [dispatcher], in call order; those two reach the player before
 * they return. Nothing runs before the first [open]. The client for a WHEP host is built on [clientDispatcher], before the first attempt needs it.
 */
internal class StreamPreviewController(
    private val playback: suspend (streamId: String) -> Playback,
    private val streams: suspend () -> List<ViewerStream>,
    private val loggedIn: Flow<Boolean>,
    private val newPlayer: () -> StreamPlayer,
    private val host: PreviewHost,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val delay: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    private val whepClients: Lazy<ServerHttpClients> = lazy { WhepHttpSignaling.newClients() },
    private val clientDispatcher: CoroutineDispatcher = Dispatchers.IO
) : FullScreenOrientation {

    private val _ui = MutableStateFlow<PreviewUi?>(null)

    /** The open preview; a preview closed with a message stays here as [PreviewPhase.Closed] for [CLOSE_MESSAGE_MS]. */
    val ui: StateFlow<PreviewUi?> = _ui.asStateFlow()

    private val _fullScreen = MutableStateFlow(false)
    val fullScreen: StateFlow<Boolean> = _fullScreen.asStateFlow()

    private val _closeMessage = MutableStateFlow<CloseMessage?>(null)

    /** Why the last preview closed, until [consumeCloseMessage] or the next [open]. */
    val closeMessage: StateFlow<CloseMessage?> = _closeMessage.asStateFlow()

    private val _listRefreshRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val listRefreshRequests: SharedFlow<Unit> = _listRefreshRequests.asSharedFlow()

    private val _failedSurfaces = MutableStateFlow<Set<Surface>>(emptySet())

    /** Attached surfaces the player could not draw to; a surface leaves the set when it is detached or attached again. */
    val failedSurfaces: StateFlow<Set<Surface>> = _failedSurfaces.asStateFlow()

    private val _attachedSurfaces = MutableStateFlow<Set<Surface>>(emptySet())

    /** The surfaces the hosts have attached, without those in [failedSurfaces]. */
    val attachedSurfaces: StateFlow<Set<Surface>> = _attachedSurfaces.asStateFlow()

    private val _drawnSurfaces = MutableStateFlow<Set<Surface>>(emptySet())

    /** Attached surfaces the player has drawn a frame to since they were attached; until then a surface shows nothing of this player. */
    val drawnSurfaces: StateFlow<Set<Surface>> = _drawnSurfaces.asStateFlow()

    @Volatile
    override var orientationBeforeFullScreen: Int? = null

    // Built on first use, so creating the controller touches no dispatcher.
    private val scope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, cause ->
            XLog.e(getLog("scope", "Unhandled ${cause.javaClass.simpleName}. Closing the preview."), cause)
            close()
        })
    }

    private val surfaceLock = Any()
    private val surfaces = LinkedHashSet<Surface>() // surfaceLock
    private var player: StreamPlayer? = null // Written on the dispatcher under surfaceLock

    // The dispatcher's thread only.
    private var playerEvents: Job? = null
    private var preview: Preview? = null
    private var closing: Job? = null // The close message's time on screen
    private var usedId = 0L

    /** [scope]: its requests, timers and session watch, a child of the controller's scope that ends with this preview. */
    private class Preview(val stream: ViewerStream, val scope: CoroutineScope, var state: PreviewState) {
        var playback: Playback? = null
        var pending: Job? = null // The request, wait, poll, watch or access check that [state] awaits
        var hadFrame = false
        var videoWidth = 0
        var videoHeight = 0
        var audioAvailable = false
        var audioEnabled = false
        var audioAbsent = false
        var soundWait: Job? = null // The running attempt's time to play without audio before it counts as absent
    }

    /** Replaces the open preview, if any, with [stream]'s, on full screen and muted. */
    fun open(stream: ViewerStream): Unit = post {
        XLog.d(getLog("open", "stream=${stream.id}"))
        preview?.let { replaced ->
            replaced.scope.cancel()
            preview = null
            player?.stopPlayback()
        }
        closing?.cancel()
        closing = null

        val start = PreviewMachine.start(baseAfter(usedId))
        usedId = maxOf(usedId, start.state.seq)
        val next = Preview(stream, CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job)), start.state)
        preview = next
        _closeMessage.value = null
        _fullScreen.value = true

        val current = player ?: createPlayer()
        if (current == null) {
            next.state = next.state.copy(phase = PreviewPhase.Closed(CloseMessage.PlayerUnavailable), attempt = PreviewMachine.NONE, pending = PreviewMachine.NONE)
            finish(next)
            return@post
        }
        current.setAudioEnabled(false)
        host.start()
        launchIn(next) { loggedIn.collect { if (!it) feed(next, PreviewInput.Close) } }
        carryOut(next, start.effects)
        if (preview === next) publish(next)
    }

    /** Ends the open preview, or the close message on screen. Does nothing without one. */
    fun close(): Unit = post {
        val current = preview
        if (current != null) {
            feed(current, PreviewInput.Close)
        } else {
            closing?.let {
                it.cancel()
                end()
            }
        }
    }

    /** Ends the open preview with [CloseMessage.PlayerUnavailable]: no host can show it. Does nothing without one. */
    fun closeUnavailable(): Unit = post {
        val current = preview ?: return@post
        current.state = current.state.copy(phase = PreviewPhase.Closed(CloseMessage.PlayerUnavailable), attempt = PreviewMachine.NONE, pending = PreviewMachine.NONE)
        finish(current)
    }

    /** Sound on only while audio reaches the running attempt; off at any time. Kept across reconnects and hosts. */
    fun setAudioEnabled(enabled: Boolean): Unit = post {
        val current = preview ?: return@post
        if (enabled && !current.audioAvailable) return@post
        current.audioEnabled = enabled
        player?.setAudioEnabled(enabled)
        publish(current)
    }

    fun showFullScreen(): Unit = post {
        if (preview != null || closing != null) _fullScreen.value = true
    }

    /** The preview goes on without the full screen. */
    fun leaveFullScreen(): Unit = post {
        _fullScreen.value = false
    }

    fun consumeCloseMessage(): Unit = post {
        _closeMessage.value = null
    }

    /** From `surfaceCreated`. The surface stays attached, to this player and to every later one, until [detachSurface]. */
    fun attachSurface(surface: Surface) {
        val current = synchronized(surfaceLock) {
            _failedSurfaces.update { it - surface }
            if (!surfaces.add(surface)) return
            _attachedSurfaces.value = surfaces.toSet()
            _drawnSurfaces.update { it - surface }
            player
        }
        if (current != null) guarded("attachSurface") { current.attachSurface(surface) }
    }

    /** From `surfaceDestroyed`; the player lets go of [surface] before this returns. */
    fun detachSurface(surface: Surface) {
        val current = synchronized(surfaceLock) {
            _failedSurfaces.update { it - surface }
            if (!surfaces.remove(surface)) return
            _attachedSurfaces.value = surfaces.toSet()
            _drawnSurfaces.update { it - surface }
            player
        }
        if (current != null) guarded("detachSurface") { current.detachSurface(surface) }
    }

    private fun post(block: () -> Unit) {
        scope.launch { block() }
    }

    private fun createPlayer(): StreamPlayer? {
        val created = try {
            newPlayer()
        } catch (cause: Exception) {
            XLog.e(getLog("createPlayer", "Failed: ${cause.javaClass.simpleName}"), cause)
            return null
        }
        synchronized(surfaceLock) {
            player = created
            surfaces.forEach { surface -> guarded("attachSurface") { created.attachSurface(surface) } }
        }
        playerEvents = scope.launch { created.events.collect { event -> onEvent(created, event) } }
        return created
    }

    private fun releasePlayer() {
        val released = synchronized(surfaceLock) {
            _drawnSurfaces.value = emptySet()
            player.also { player = null }
        } ?: return
        playerEvents?.cancel()
        playerEvents = null
        guarded("release") { released.release() }
    }

    private fun onEvent(source: StreamPlayer, event: WhepEvent) {
        if (source !== player) return
        XLog.d(getLog("onEvent", "$event"))
        if (event is WhepEvent.SurfaceFailed) return surfaceFailed(source, event.surface)
        if (event is WhepEvent.FrameDrawn) return surfaceDrawn(event.surface)
        val current = preview ?: return
        when (event) {
            is WhepEvent.Answered -> Unit
            is WhepEvent.Playing -> if (runs(current, event.attempt)) {
                current.hadFrame = true
                current.videoWidth = event.width
                current.videoHeight = event.height
                feed(current, PreviewInput.Connected(event.attempt))
                awaitSound(current, event.attempt)
            }

            is WhepEvent.AudioReceived -> if (runs(current, event.attempt)) {
                current.audioAvailable = true
                current.audioAbsent = false
                current.soundWait?.cancel()
                publish(current)
            }

            is WhepEvent.Lost -> feed(current, PreviewInput.Lost(event.attempt))
            is WhepEvent.Rejected -> feed(current, PreviewInput.WhepRejected(event.attempt, event.status, event.codecMismatch))
            is WhepEvent.CannotDecode -> feed(current, PreviewInput.CannotDecode(event.attempt, event.codec, event.overloaded))
            is WhepEvent.Unavailable -> feed(current, PreviewInput.Unavailable(event.attempt))
            is WhepEvent.SurfaceFailed, is WhepEvent.FrameDrawn -> Unit
        }
    }

    private fun runs(current: Preview, attempt: Long): Boolean = attempt != PreviewMachine.NONE && attempt == current.state.attempt

    // "No sound" only once the attempt has played a while without audio: never while it connects or reconnects.
    private fun awaitSound(current: Preview, attempt: Long) {
        if (preview !== current || !runs(current, attempt)) return
        if (current.audioAvailable || current.audioAbsent || current.soundWait?.isActive == true) return
        val job = launchIn(current) {
            delay(NO_SOUND_AFTER_MS)
            if (preview === current && runs(current, attempt) && !current.audioAvailable) {
                current.audioAbsent = true
                publish(current)
            }
        }
        if (job.isActive) current.soundWait = job
    }

    // A surface outlives attempts: dropped whatever the event's attempt, until its host attaches it again.
    private fun surfaceFailed(source: StreamPlayer, surface: Surface) {
        val dropped = synchronized(surfaceLock) {
            surfaces.remove(surface).also { removed ->
                if (removed) _attachedSurfaces.value = surfaces.toSet()
                _drawnSurfaces.update { it - surface }
            }
        }
        if (!dropped) return
        _failedSurfaces.update { it + surface }
        guarded("detachSurface") { source.detachSurface(surface) }
    }

    // As a failure, a drawn frame concerns its surface whatever the event's attempt.
    private fun surfaceDrawn(surface: Surface) = synchronized(surfaceLock) {
        if (surface in surfaces) _drawnSurfaces.update { it + surface }
    }

    private fun feed(current: Preview, input: PreviewInput) {
        if (preview !== current) return
        val step = PreviewMachine.next(current.state, input)
        val before = current.state
        current.state = step.state
        usedId = maxOf(usedId, step.state.seq)
        if (step.state.pending != before.pending || step.state.check != before.check) {
            current.pending?.cancel()
            current.pending = null
        }
        // Sound is offered per attempt: only its own AudioReceived enables the button again.
        if (step.state.attempt != before.attempt) {
            current.audioAvailable = false
            current.audioAbsent = false
            current.soundWait?.cancel()
            current.soundWait = null
        }
        carryOut(current, step.effects)
        // On Main.immediate an effect's coroutine can run in place and step the machine again before this returns, even close it.
        if (preview !== current) return
        if (current.state.phase is PreviewPhase.Closed) finish(current) else publish(current)
    }

    private fun carryOut(current: Preview, effects: List<PreviewEffect>) {
        for (effect in effects) if (preview === current) when (effect) {
            is PreviewEffect.RequestPlayback -> awaitAnswer(current, effect.id) { requestPlayback(current, effect.id) }
            is PreviewEffect.StartWhep -> startWhep(current, effect.attempt)
            PreviewEffect.StopWhep -> player?.stopPlayback()
            is PreviewEffect.Wait -> awaitAnswer(current, effect.id) {
                delay(effect.delayMs)
                feed(current, PreviewInput.TimerFired(effect.id))
            }

            is PreviewEffect.Poll -> awaitAnswer(current, effect.id) {
                delay(effect.delayMs)
                readList(current, "poll", { PreviewInput.Polled(effect.id, it) }, { PreviewInput.PollFailed(effect.id, it) })
            }

            is PreviewEffect.WatchConnection -> awaitAnswer(current, effect.id) {
                delay(effect.delayMs)
                feed(current, PreviewInput.ConnectedFor10s(effect.id))
            }

            is PreviewEffect.CheckAccess -> awaitAnswer(current, effect.id) {
                delay(effect.delayMs)
                readList(current, "checkAccess", { PreviewInput.AccessChecked(effect.id, it) }, { PreviewInput.AccessCheckFailed(effect.id, it) })
            }

            PreviewEffect.RefreshList -> _listRefreshRequests.tryEmit(Unit)
        }
    }

    // A cancellation from inside the request while this preview still waits for it is a failed request, so the machine hears back.
    private suspend fun requestPlayback(current: Preview, id: Long) {
        val issued = try {
            playback(current.stream.id).also { prepareClient(it.whepUrl) }
        } catch (cause: ViewerApiError) {
            return feed(current, PreviewInput.PlaybackFailed(id, cause))
        } catch (cause: CancellationException) {
            currentCoroutineContext().ensureActive()
            return feed(current, PreviewInput.PlaybackFailed(id, ViewerApiError.Network(cause)))
        }
        if (!WhepHttpSignaling.accepts(issued.whepUrl)) {
            XLog.w(getLog("requestPlayback", "A WHEP address the player cannot send to"))
            return feed(current, PreviewInput.PlaybackUnusable(id))
        }
        if (current.state.pending == id) current.playback = issued
        feed(current, PreviewInput.PlaybackIssued(id))
    }

    // The stream list, read through the session; as for a playback request, a cancellation from inside the read is a failed read.
    private suspend fun readList(current: Preview, what: String, listed: (ViewerStream?) -> PreviewInput, failed: (ViewerApiError?) -> PreviewInput) {
        val streams = try {
            streams()
        } catch (cause: ViewerApiError) {
            return feed(current, failed(cause))
        } catch (cause: CancellationException) {
            currentCoroutineContext().ensureActive()
            return feed(current, failed(null))
        } catch (cause: Exception) {
            XLog.w(getLog(what, "Failed: ${cause.javaClass.simpleName}"))
            return feed(current, failed(null))
        }
        feed(current, listed(streams.find { it.id == current.stream.id }))
    }

    // The client for the WHEP host is built on clientDispatcher, before the first attempt needs it; an address WhepHttpSignaling refuses
    // gets none, and the caller reports it unusable.
    private suspend fun prepareClient(whepUrl: String) {
        if (WhepHttpSignaling.accepts(whepUrl)) withContext(clientDispatcher) { whepClients.value.forUrl(whepUrl) }
    }

    private fun startWhep(current: Preview, attempt: Long) {
        val issued = checkNotNull(current.playback) { "No playback for attempt $attempt" }
        val running = checkNotNull(player) { "No player for attempt $attempt" }
        running.play(attempt, WhepHttpSignaling(issued, whepClients.value.forUrl(issued.whepUrl)))
    }

    // Kept as the pending job only while the machine still awaits [id]: run in place, the job may have been answered already.
    private fun awaitAnswer(current: Preview, id: Long, block: suspend () -> Unit) {
        val job = launchIn(current, block)
        if (job.isActive && (current.state.pending == id || current.state.check == id)) current.pending = job
    }

    // A failure inside [block] closes [current] and nothing else.
    private fun launchIn(current: Preview, block: suspend () -> Unit): Job = current.scope.launch {
        try {
            block()
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            XLog.e(getLog("preview", "Failed: ${cause.javaClass.simpleName}. Closing."), cause)
            feed(current, PreviewInput.Close)
        }
    }

    private fun finish(current: Preview) {
        if (preview !== current) return
        preview = null
        current.scope.cancel()
        releasePlayer()
        val message = (current.state.phase as? PreviewPhase.Closed)?.message
        _closeMessage.value = message
        XLog.d(getLog("finish", "stream=${current.stream.id} message=$message"))
        if (message == null) return end()
        publish(current)
        val shown = scope.launch {
            delay(CLOSE_MESSAGE_MS)
            end()
        }
        if (shown.isActive) closing = shown
    }

    private fun end() {
        closing = null
        _ui.value = null
        _fullScreen.value = false
        host.stop()
    }

    private fun publish(current: Preview) {
        _ui.value = PreviewUi(
            streamId = current.stream.id,
            name = current.stream.name,
            phase = current.state.phase,
            hadFrame = current.hadFrame,
            videoWidth = current.videoWidth,
            videoHeight = current.videoHeight,
            audioAvailable = current.audioAvailable,
            audioEnabled = current.audioEnabled,
            audioAbsent = current.audioAbsent
        )
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (cause: Exception) {
            XLog.w(getLog(what, "Failed: ${cause.javaClass.simpleName}"), cause)
        }
    }

    companion object {
        const val CLOSE_MESSAGE_MS: Long = 3_000L
        const val NO_SOUND_AFTER_MS: Long = 3_000L
        const val OPEN_ID_STEP: Long = 1_000_000L

        /** The next multiple of [OPEN_ID_STEP] above [usedId], so a new preview's ids are above every id an earlier one used. */
        fun baseAfter(usedId: Long): Long = (usedId.coerceAtLeast(0L) / OPEN_ID_STEP + 1) * OPEN_ID_STEP
    }
}
