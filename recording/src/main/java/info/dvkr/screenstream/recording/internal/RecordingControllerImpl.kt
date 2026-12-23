package info.dvkr.screenstream.recording.internal

import android.os.SystemClock
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingException
import info.dvkr.screenstream.recording.RecordingFile
import info.dvkr.screenstream.recording.RecordingSession
import info.dvkr.screenstream.recording.RecordingState
import info.dvkr.screenstream.recording.VideoInput
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * State machine over [RecordingBackend]. Every transition happens under [lock]; blocking work (opening the first
 * file, stopping an engine's encoders) runs outside it. A session's `ended` flag decides every race: the first of
 * stop() and an internal failure to set it owns the teardown, the other one returns. The state stays Stopping until
 * the engine's writer reports its files final, or until [abandonSaving]; nothing waits for that.
 */
internal class RecordingControllerImpl(
    private val backend: RecordingBackend,
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val endExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "RecordingEnd").apply { isDaemon = true }
    },
) : RecordingController {

    private val lock = Any()
    private val mutableState = MutableStateFlow<RecordingState>(RecordingState.Idle())
    private val mutableSavingId = MutableStateFlow<Long?>(null)

    // Guarded by lock.
    private var lastSaveId = 0L
    private val finished = MutableSharedFlow<RecordingFile>(extraBufferCapacity = 64)
    private var current: Session? = null

    override val state: StateFlow<RecordingState> = mutableState.asStateFlow()

    override val savingId: StateFlow<Long?> = mutableSavingId.asStateFlow()

    override val finishedFiles: SharedFlow<RecordingFile> = finished.asSharedFlow()

    override val isSupported: Boolean
        get() = backend.isSupported

    override fun startBlocker(): RecordingError? {
        if (backend.isSupported.not()) return RecordingError.UNSUPPORTED
        return runCatching { backend.startBlocker() }.getOrElse { cause ->
            XLog.w(getLog("startBlocker", "Check failed: ${cause.message}"), cause)
            RecordingError.FOLDER_UNAVAILABLE
        }
    }

    override fun markStarting(): Boolean {
        if (mutableState.value !is RecordingState.Idle) {
            XLog.d(getLog("markStarting", "Ignored in ${mutableState.value}"))
            return false
        }
        val blocker = startBlocker()
        synchronized(lock) {
            if (mutableState.value !is RecordingState.Idle) return false
            if (blocker != null) {
                XLog.i(getLog("markStarting", "Blocked: $blocker"))
                mutableState.value = RecordingState.Idle(blocker)
                return false
            }
            mutableState.value = RecordingState.Starting
        }
        XLog.i(getLog("markStarting", "Starting"))
        return true
    }

    override fun beginSession(micAllowed: Boolean, micMuted: Boolean, onEnded: (RecordingError) -> Unit): RecordingSession? {
        if (mutableState.value != RecordingState.Starting) {
            XLog.w(getLog("beginSession", "Ignored in ${mutableState.value}"))
            return null
        }
        val blocker = startBlocker()
        if (blocker != null) {
            XLog.i(getLog("beginSession", "Blocked: $blocker"))
            endStarting(blocker)
            return null
        }

        val session = Session(onEnded)
        val engine = try {
            backend.open(micAllowed, micMuted, session)
        } catch (failure: RecordingFailure) {
            XLog.w(getLog("beginSession", "Cannot start: ${failure.error} ${failure.message}"), failure)
            endStarting(refineStartError(failure.error, failure.cause))
            return null
        } catch (cause: Throwable) {
            XLog.e(getLog("beginSession", "Cannot start: ${cause.message}"), cause)
            endStarting(refineStartError(RecordingError.WRITE, cause))
            return null
        }

        val started = synchronized(lock) {
            session.engine = engine
            val failure = session.failure
            when {
                mutableState.value != RecordingState.Starting -> {
                    XLog.i(getLog("beginSession", "Aborted while opening"))
                    session.ended = true
                    false
                }

                failure != null -> {
                    XLog.w(getLog("beginSession", "Failed while opening: $failure"))
                    session.ended = true
                    mutableState.value = RecordingState.Idle(failure)
                    false
                }

                else -> {
                    current = session
                    mutableState.value = RecordingState.Recording(elapsedRealtimeMs.invoke(), 0, engine.audio)
                    true
                }
            }
        }
        if (started.not()) {
            finishEngine(engine, "beginSession", FinalizeWake(keepAwake())) { XLog.i(getLog("beginSession", "Discarded session finalized: $it")) }
            return null
        }
        XLog.i(getLog("beginSession", "Recording (mic allowed=$micAllowed, muted=$micMuted, audio=${engine.audio})"))
        return session
    }

    override fun abortStarting(error: RecordingError?) {
        endStarting(error)
    }

    override fun clearLastError() {
        synchronized(lock) {
            val idle = mutableState.value as? RecordingState.Idle ?: return
            if (idle.lastError != null) mutableState.value = RecordingState.Idle()
        }
    }

    override fun abandonSaving(saveId: Long) {
        val session = synchronized(lock) {
            if (mutableState.value != RecordingState.Stopping) return
            val session = current ?: return
            if (session.saveId != saveId) {
                XLog.i(getLog("abandonSaving", "Save $saveId is not the current one (${session.saveId})"))
                return
            }
            current = null
            mutableSavingId.value = null
            mutableState.value = RecordingState.Idle(session.abandon())
            session
        }
        XLog.w(getLog("abandonSaving", "Files left to the writer: ${mutableState.value}"))
        session.afterAbandon()
    }

    private fun refineStartError(error: RecordingError, cause: Throwable?): RecordingError {
        val refined = runCatching { backend.refineStartError(error, cause) }.getOrElse {
            XLog.w(getLog("refineStartError", "Check failed: ${it.message}"), it)
            error
        }
        if (refined != error) XLog.i(getLog("refineStartError", "$error -> $refined"))
        return refined
    }

    private fun keepAwake(): AutoCloseable = runCatching { backend.keepAwake() }.getOrElse {
        XLog.w(getLog("keepAwake", "${it.message}"), it)
        AutoCloseable {}
    }

    /** The CPU wake lock from an engine's finish until its files are final or abandoned; released once. */
    private class FinalizeWake(lock: AutoCloseable) {
        private val held = AtomicReference<AutoCloseable?>(lock)

        fun release() {
            held.getAndSet(null)?.let { runCatching { it.close() } }
        }
    }

    /** [onFinalized] runs once, after [wake] is released: from the writer, or here when the engine throws (WRITE). */
    private fun finishEngine(engine: RecordingEngine, tag: String, wake: FinalizeWake, onFinalized: (RecordingError?) -> Unit) {
        val reported = AtomicBoolean()
        val report = { error: RecordingError? ->
            if (reported.compareAndSet(false, true)) {
                wake.release()
                runCatching { onFinalized(error) }.onFailure { XLog.e(getLog(tag, "onFinalized: ${it.message}"), it) }
            }
        }
        runCatching { engine.finish(report) }.onFailure { cause ->
            XLog.e(getLog(tag, "finish: ${cause.message}"), cause)
            report(RecordingError.WRITE)
        }
    }

    private fun endStarting(error: RecordingError?) {
        synchronized(lock) {
            if (mutableState.value != RecordingState.Starting) return
            mutableState.value = RecordingState.Idle(error)
        }
        XLog.i(getLog("endStarting", "Idle($error)"))
    }

    private inner class Session(private val onEnded: (RecordingError) -> Unit) : RecordingSession, EngineEvents {
        // Guarded by lock.
        var engine: RecordingEngine? = null
        var ended: Boolean = false
        var failure: RecordingError? = null
        private var endError: RecordingError? = null
        private var wake: FinalizeWake? = null

        // Guarded by lock; set when the session enters Stopping.
        var saveId: Long = 0L
            private set

        // Set under lock by abandonSaving; read without it by onFileFinished.
        @Volatile
        private var abandoned = false

        private val endReported = AtomicBoolean()

        private fun liveEngine(): RecordingEngine? = synchronized(lock) { if (ended) null else engine }

        override fun openVideo(width: Int, height: Int, fps: Int, repeatPreviousFrame: Boolean): VideoInput {
            val engine = liveEngine()
                ?: throw RecordingException(synchronized(lock) { endError }, "Recording session has ended")
            return engine.openVideo(width, height, fps, repeatPreviousFrame)
        }

        override fun closeVideo() {
            liveEngine()?.closeVideo()
        }

        override fun setMicMuted(muted: Boolean) {
            liveEngine()?.setMicMuted(muted)
        }

        override fun stop(error: RecordingError?) {
            var engine: RecordingEngine? = null
            val owner = synchronized(lock) {
                if (ended) return@synchronized false
                ended = true
                endError = error
                engine = this.engine
                if (current === this) enterStopping()
                true
            }
            if (owner.not()) return
            XLog.i(getLog("stop", "error=$error"))
            finishEngine(checkNotNull(engine), "stop", holdWake()) { finalizeError ->
                synchronized(lock) {
                    if (current === this) {
                        current = null
                        mutableSavingId.value = null
                        mutableState.value = RecordingState.Idle(error ?: finalizeError)
                    }
                }
                XLog.i(getLog("stop", "Done (finalize=$finalizeError)"))
            }
        }

        override fun onFailed(error: RecordingError) {
            synchronized(lock) {
                if (ended) return
                if (current !== this) {
                    // Still inside beginSession: it sees this and does not start.
                    if (failure == null) failure = error
                    return
                }
                ended = true
                failure = error
                endError = error
                enterStopping()
            }
            XLog.w(getLog("onFailed", "$error"))
            endExecutor.execute { endInternally(error) }
        }

        // The encoders stop on the end thread; the rest runs there again once the writer reports the files final.
        private fun endInternally(error: RecordingError) {
            val engine = checkNotNull(synchronized(lock) { engine })
            finishEngine(engine, "endInternally", holdWake()) { finalizeError ->
                endExecutor.execute {
                    XLog.i(getLog("endInternally", "Files finalized: $finalizeError"))
                    synchronized(lock) {
                        if (current === this) {
                            current = null
                            mutableSavingId.value = null
                            mutableState.value = RecordingState.Idle(error)
                        }
                    }
                    reportEnded(error)
                }
            }
        }

        // Under lock. The id first: a collector that sees Stopping finds its save.
        private fun enterStopping() {
            saveId = ++lastSaveId
            mutableSavingId.value = saveId
            mutableState.value = RecordingState.Stopping
        }

        private fun reportEnded(error: RecordingError) {
            if (endReported.compareAndSet(false, true).not()) return
            runCatching { onEnded.invoke(error) }.onFailure { XLog.e(getLog("reportEnded", "onEnded: ${it.message}"), it) }
        }

        /** The wake lock for this session's finalization; released at once when the saving was abandoned meanwhile. */
        private fun holdWake(): FinalizeWake {
            val wake = FinalizeWake(keepAwake())
            val abandonedMeanwhile = synchronized(lock) {
                this.wake = wake
                abandoned
            }
            if (abandonedMeanwhile) wake.release()
            return wake
        }

        /** Under lock, from abandonSaving: the error the session ends with, as a WRITE from the writer would give it. */
        fun abandon(): RecordingError {
            abandoned = true
            return endError ?: RecordingError.WRITE
        }

        /** Outside the lock, after [abandon]: the wake lock goes, and a failure teardown's onEnded runs now, once. */
        fun afterAbandon() {
            synchronized(lock) { wake }?.release()
            val failure = synchronized(lock) { failure }
            if (failure != null) endExecutor.execute { reportEnded(failure) }
        }

        override fun onSegmentStarted(index: Int) {
            updateRecording { it.copy(segmentIndex = index) }
        }

        override fun onAudioChanged(audio: RecordingAudio) {
            updateRecording { it.copy(audio = audio) }
        }

        // Not gated on `ended`: stop() and a failure teardown close the last file. A file finished after its saving was abandoned is not
        // announced: the session ended with an error, and a newer recording may already run.
        override fun onFileFinished(file: RecordingFile) {
            if (abandoned) {
                XLog.w(getLog("onFileFinished", "Saving abandoned, not announced: ${file.name}"))
                return
            }
            if (finished.tryEmit(file).not()) XLog.w(getLog("onFileFinished", "Buffer full, dropped ${file.name}"))
        }

        private inline fun updateRecording(transform: (RecordingState.Recording) -> RecordingState.Recording) {
            synchronized(lock) {
                if (current !== this || ended) return
                val recording = mutableState.value as? RecordingState.Recording ?: return
                mutableState.value = transform(recording)
            }
        }
    }
}
