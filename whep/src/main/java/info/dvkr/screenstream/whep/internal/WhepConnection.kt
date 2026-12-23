package info.dvkr.screenstream.whep.internal

import android.os.SystemClock
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.whep.WhepEvent
import info.dvkr.screenstream.whep.WhepSignaling
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpTransceiver.RtpTransceiverDirection
import org.webrtc.RtpTransceiver.RtpTransceiverInit
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One receive-only PeerConnection per `play`: offer with every library video codec but H.265, wait for ICE gathering
 * (at most 1.5 s), exchange the SDP through a [WhepSession] (at most 20 s), apply the answer, watch the connection and
 * the stats until [close].
 *
 * Everything except the [finished] gate runs on the engine's thread (WHEP-HT for the single player, WHEP-GRID for the
 * grid; "WHEP-HT" below means either), the thread that also disposes the PeerConnection, so no native
 * call can reach a disposed object (the pattern and the use-after-free it avoids: `WebRtcPublisher` in `:webrtc`).
 * Reports exactly one ending event ([WhepEvent.Lost], [WhepEvent.Rejected] or [WhepEvent.CannotDecode]) unless
 * [close] comes first, and tears itself down after it.
 *
 * The grid passes `judgesDecoding = false` (it judges load for the whole page from [onSample], which sees every stats
 * sample before the monitor), `waitsForSurface = false` (a tile's size prices it, surface or not) and the tile as
 * [statsLabel] (attempt numbers repeat across tiles).
 */
internal class WhepConnection(
    private val attempt: Long,
    private val factory: PeerConnectionFactory,
    signaling: WhepSignaling,
    engineScope: CoroutineScope,
    private var audioEnabled: Boolean,
    private val debug: Boolean,
    private val emit: (WhepEvent) -> Unit,
    judgesDecoding: Boolean = true,
    private val onSample: (ReceiveSample) -> Unit = {},
    private val waitsForSurface: Boolean = true,
    private val statsLabel: String = ""
) {
    private companion object {
        private const val GATHERING_WAIT_MS = 1_500L
        private const val ICE_CONNECT_TIMEOUT_MS = 12_000L
        private const val DISCONNECTED_GRACE_MS = 3_000L
        private const val STATS_INTERVAL_MS = 2_000L
    }

    private val session = WhepSession(signaling)

    private val finished = AtomicBoolean(false)
    private val job = SupervisorJob(engineScope.coroutineContext[Job])
    private val scope = CoroutineScope(
        engineScope.coroutineContext + job + CoroutineExceptionHandler { _, cause ->
            XLog.w(getLog("WHEP-HT", "attempt=$attempt ${cause.javaClass.simpleName}: ${cause.message}"), cause)
            fail(WhepEvent.Lost(attempt, "receiver error: ${cause.javaClass.simpleName}"))
        }
    )

    // WHEP-HT only.
    private var peerConnection: PeerConnection? = null
    private var videoTrack: VideoTrack? = null
    private var audioTrack: AudioTrack? = null
    private val sinks = LinkedHashSet<SurfaceSink>()
    private var negotiationStarted = false
    private var connectedOnce = false
    private var disconnectedJob: Job? = null
    private val monitor = ReceiveMonitor(attempt, judgesDecoding = judgesDecoding)
    private val pictureGate = PictureGate()
    private var lastSample: ReceiveSample? = null
    private var tornDown = false

    /**
     * Every libwebrtc callback body is this call. The callback runs on a library thread while WHEP-HT may be disposing
     * the PeerConnection, and an exception thrown back into the library aborts the process: so gate on [finished], hop
     * to WHEP-HT, gate again there, never throw.
     */
    private fun fromLibrary(block: () -> Unit) {
        try {
            if (finished.get()) return
            scope.launch { if (!finished.get()) block() }
        } catch (cause: Throwable) {
            XLog.w(getLog("fromLibrary", "attempt=$attempt ${cause.javaClass.simpleName}"))
        }
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) = fromLibrary { onGathering(newState) }
        override fun onIceCandidate(candidate: IceCandidate?) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(dataChannel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) = fromLibrary { onConnection(newState) }
    }

    private open inner class Sdp : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) = fromLibrary { fail(WhepEvent.Lost(attempt, "SDP failed: $error")) }
        override fun onSetFailure(error: String?) = fromLibrary { fail(WhepEvent.Lost(attempt, "SDP failed: $error")) }
    }

    /** WHEP-HT. */
    fun start(initialSinks: Collection<SurfaceSink>) {
        try {
            val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
                tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            }
            val pc = factory.createPeerConnection(rtcConfig, observer)
                ?: return fail(WhepEvent.Lost(attempt, "PeerConnection not created"))
            peerConnection = pc

            val video = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, RtpTransceiverInit(RtpTransceiverDirection.RECV_ONLY))
            try {
                val codecs = factory.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
                video.setCodecPreferences(codecs.filter { CodecPolicy.offerable(it.name) })
            } catch (cause: Exception) {
                // negotiate() still refuses to send an offer that names H.265.
                XLog.w(getLog("start", "attempt=$attempt setCodecPreferences: ${cause.javaClass.simpleName}: ${cause.message}"))
            }
            val audio = pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, RtpTransceiverInit(RtpTransceiverDirection.RECV_ONLY))

            // The tracks of these transceivers, not the ones onTrack delivers: those are second Java wrappers of the same
            // native tracks, owned and disposed by the library, and a sink added through one is removed only through it.
            // PeerConnection.dispose() disposes these.
            videoTrack = video.receiver.track() as? VideoTrack
            audioTrack = (audio.receiver.track() as? AudioTrack)?.also { it.setEnabled(audioEnabled) }
            initialSinks.forEach(::addSink)

            pc.createOffer(object : Sdp() {
                override fun onCreateSuccess(description: SessionDescription?) = fromLibrary { setLocal(description) }
            }, MediaConstraints())
        } catch (cause: Throwable) {
            XLog.w(getLog("start", "attempt=$attempt ${cause.javaClass.simpleName}: ${cause.message}"), cause)
            fail(WhepEvent.Lost(attempt, "receiver setup failed: ${cause.javaClass.simpleName}"))
        }
    }

    private fun setLocal(offer: SessionDescription?) {
        val pc = peerConnection ?: return
        if (offer == null) return fail(WhepEvent.Lost(attempt, "SDP failed: no offer"))
        pc.setLocalDescription(object : Sdp() {
            override fun onSetSuccess() = fromLibrary { scope.launch { delay(GATHERING_WAIT_MS); negotiate() } }
        }, offer)
    }

    private fun onGathering(state: PeerConnection.IceGatheringState?) {
        if (state == PeerConnection.IceGatheringState.COMPLETE) negotiate()
    }

    private fun negotiate() {
        if (finished.get() || negotiationStarted) return
        val pc = peerConnection ?: return
        negotiationStarted = true
        val offer = pc.localDescription?.description ?: return fail(WhepEvent.Lost(attempt, "SDP failed: no local description"))
        val sent = Negotiation.offerToSend(offer) ?: run {
            XLog.w(getLog("negotiate", "attempt=$attempt no video codec left to offer: ${CodecPolicy.refusedVideoPayloads(offer)}"))
            return fail(WhepEvent.CannotDecode(attempt, null, overloaded = false))
        }
        if (sent != offer) XLog.i(getLog("negotiate", "attempt=$attempt left out of the offer: ${CodecPolicy.refusedVideoPayloads(offer)}"))
        scope.launch { exchange(sent) }
    }

    private suspend fun exchange(offer: String) {
        val answer = when (val outcome = session.exchange(offer)) {
            is WhepSession.Outcome.Answer -> outcome.sdp
            is WhepSession.Outcome.Refused -> {
                if (finished.get()) return
                XLog.i(getLog("exchange", "attempt=$attempt refused: ${outcome.reason}"))
                return fail(WhepEvent.Rejected(attempt, outcome.status, outcome.codecMismatch))
            }
        }
        if (finished.get()) return
        val pc = peerConnection ?: return

        Negotiation.refusal(attempt, answer)?.let {
            XLog.w(getLog("exchange", "attempt=$attempt answer not applied: $it"))
            return fail(it)
        }

        emit(WhepEvent.Answered(attempt, SdpAnswer.media(answer)))
        pc.setRemoteDescription(object : Sdp() {
            override fun onSetSuccess() = fromLibrary { onAnswerApplied() }
        }, SessionDescription(SessionDescription.Type.ANSWER, answer))
    }

    private fun onAnswerApplied() {
        scope.launch {
            delay(ICE_CONNECT_TIMEOUT_MS)
            if (!connectedOnce) fail(WhepEvent.Lost(attempt, "ICE connect timeout"))
        }
        scope.launch {
            while (true) {
                delay(STATS_INTERVAL_MS)
                val pc = peerConnection ?: return@launch
                pc.getStats { report -> fromLibrary { onStats(report) } }
            }
        }
    }

    private fun onConnection(state: PeerConnection.PeerConnectionState?) {
        when (state) {
            PeerConnection.PeerConnectionState.CONNECTED -> {
                connectedOnce = true
                disconnectedJob?.cancel()
                disconnectedJob = null
            }

            PeerConnection.PeerConnectionState.DISCONNECTED -> if (disconnectedJob == null) {
                disconnectedJob = scope.launch {
                    delay(DISCONNECTED_GRACE_MS)
                    fail(WhepEvent.Lost(attempt, "disconnected"))
                }
            }

            PeerConnection.PeerConnectionState.FAILED -> fail(WhepEvent.Lost(attempt, "connection failed"))
            PeerConnection.PeerConnectionState.CLOSED -> fail(WhepEvent.Lost(attempt, "connection closed"))
            else -> Unit
        }
    }

    private fun onStats(report: RTCStatsReport) {
        val sample = ReceiveSample.of(SystemClock.elapsedRealtime(), report.statsMap)
        if (debug) logStats(sample)
        onSample(sample)
        for (event in monitor.next(sample)) {
            if (event is WhepEvent.CannotDecode) return fail(event)
            if (finished.get()) return
            if (event is WhepEvent.Playing && waitsForSurface) pictureGate.playing(event)?.let(emit) else emit(event)
        }
    }

    /** WHEP-HT. */
    fun addSink(sink: SurfaceSink) {
        val track = videoTrack ?: return
        if (!sinks.add(sink)) return
        track.addSink(sink.renderer)
        if (!finished.get()) pictureGate.surfaces(sinks.size)?.let(emit)
    }

    /** WHEP-HT. */
    fun removeSink(sink: SurfaceSink) {
        val track = videoTrack ?: return
        if (!sinks.remove(sink)) return
        track.removeSink(sink.renderer)
        pictureGate.surfaces(sinks.size)
    }

    /** WHEP-HT. */
    fun setAudioEnabled(enabled: Boolean) {
        audioEnabled = enabled
        audioTrack?.setEnabled(enabled)
    }

    /** WHEP-HT. Ends the attempt without an event. */
    fun close() {
        finished.set(true)
        teardown()
    }

    private fun fail(event: WhepEvent) {
        if (!finished.compareAndSet(false, true)) return
        XLog.i(getLog("fail", "$event"))
        emit(event)
        teardown()
    }

    // WHEP-HT, once: stop the coroutines, end the server session off this thread, take the sinks off the track, then
    // dispose the PeerConnection, which disposes the transceivers and their tracks. Nothing here touches them again.
    private fun teardown() {
        if (tornDown) return
        tornDown = true
        job.cancel()
        session.close()
        val track = videoTrack
        sinks.forEach { sink -> runCatching { track?.removeSink(sink.renderer) } }
        sinks.clear()
        videoTrack = null
        audioTrack = null
        val pc = peerConnection
        peerConnection = null
        runCatching { pc?.dispose() }.onFailure { XLog.w(getLog("teardown", "attempt=$attempt dispose: ${it.javaClass.simpleName}")) }
    }

    private fun logStats(sample: ReceiveSample) {
        val previous = lastSample
        lastSample = sample
        if (previous == null || sample.atMs <= previous.atMs) return
        val seconds = (sample.atMs - previous.atMs) / 1_000.0
        XLog.d(
            getLog(
                "stats",
                String.format(
                    Locale.ROOT,
                    "PREVIEWSTAT %sattempt=%d codec=%s decoder=%s hw=%s size=%dx%d rx=%.1f dec=%.1f dropped=%d kbps=%.0f audioTrack=%s audio=%s",
                    statsLabel, attempt, sample.codec?.let(CodecNames::display), sample.decoder, sample.powerEfficient ?: "?",
                    sample.width, sample.height,
                    (sample.framesReceived - previous.framesReceived) / seconds,
                    (sample.framesDecoded - previous.framesDecoded) / seconds,
                    sample.framesDropped,
                    (sample.bytesReceived - previous.bytesReceived) * 8 / 1_000.0 / seconds,
                    if (sample.audioPackets > 0) "present" else "absent",
                    if (audioEnabled) "on" else "muted"
                )
            )
        )
    }
}
