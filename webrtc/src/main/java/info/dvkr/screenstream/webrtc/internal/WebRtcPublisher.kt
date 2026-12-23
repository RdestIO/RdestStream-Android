package info.dvkr.screenstream.webrtc.internal

import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnection.IceServer
import org.webrtc.PeerConnection.RTCConfiguration
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpCapabilities
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.RtpTransceiver.RtpTransceiverInit
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A single WHIP publisher peer. Wraps one send-only [PeerConnection]:
 *   createOffer -> setLocalDescription -> (wait full ICE gathering) -> WHIP POST offer ->
 *   setRemoteDescription(answer) -> CONNECTED.
 *
 * Simplified from the reference multi-peer/socket.io WebRtcClient to exactly one non-trickle peer.
 */
internal class WebRtcPublisher(
    private val factory: PeerConnectionFactory,
    private val videoCodecs: List<RtpCapabilities.CodecCapability>,
    private val audioCodecs: List<RtpCapabilities.CodecCapability>,
    private val whipClient: WhipClient,
    private val coroutineScope: CoroutineScope,
    private val videoBitrateBits: Int,
    private val videoFps: Int,
    private val videoResizeFactor: Float,
    private val enableAudio: Boolean,
    private val attemptId: Long,
    private val iceConnectTimeoutMs: Long = 12_000,
    private val onConnected: () -> Unit,
    private val onDisconnected: () -> Unit,
    private val onFailed: (Throwable) -> Unit
) {

    private companion object {
        // No STUN: WHIP publishes to a server that advertises a public host ICE candidate
        // (webrtcAdditionalHosts), so the phone connects via outbound checks to that candidate and
        // does NOT need its own srflx. A STUN server only made gathering wait for a reflexive
        // candidate — up to ~40 s when STUN is unreachable — which is the WHIP slow-start.
        private val DEFAULT_ICE_SERVERS = emptyList<IceServer>()

        // Safety net: even without STUN, POST the offer if gathering has not completed by this point,
        // so start is bounded regardless of the network. onIceGatheringChange(COMPLETE) normally
        // fires within a few hundred ms (host candidates only) and wins the idempotency race.
        private val MAX_GATHERING_WAIT = kotlin.time.Duration.parse("1500ms")

        // Teardown of a dead publisher must never block the module HandlerThread: DELETE + close run
        // here, outside the service scope, so stop() returns immediately and the next attempt can start.
        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    private val rtcConfig = RTCConfiguration(DEFAULT_ICE_SERVERS).apply {
        // ENABLED: the server publishes 8189/tcp, so on a UDP-blocking network host-TCP candidates
        // still connect instead of leaving the reconnect loop in a forever-amber state. Host TCP
        // candidates gather immediately, so the 1.5 s MAX_GATHERING_WAIT window does not grow.
        tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
    }

    private var peerConnection: PeerConnection? = null
    private var videoSender: org.webrtc.RtpSender? = null
    private val negotiationStarted = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)
    // Both jobs are confined to WEBRTC-HT: they are assigned only from inside coroutineScope (the module
    // HandlerThread dispatcher) — negotiateWithServer() is reachable only from there, see
    // onIceGatheringChange — and cancelled by stop(), which the service calls on that same thread. That
    // confinement, not @Volatile, is what makes them safe: a write from the libwebrtc signaling thread
    // would have no happens-before with stop(), which could then read null, never cancel the in-flight
    // WHIP POST, and let that POST create a WHIP resource AFTER the bounded delete() has already seen
    // resourceUrl == null — an orphan on the server until its own timeout, on the reconnect hot path.
    private var negotiateJob: Job? = null
    private var iceTimeoutJob: Job? = null

    // Written from the libwebrtc signaling thread, read from the ICE watchdog coroutine on WEBRTC-HT.
    @Volatile private var connectedOnce = false

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            // XLog.i (not v): T9 measures DISCONNECTED -> CONNECTED timing from these lines.
            XLog.i(getLog("onIceConnectionChange", "attempt=$attemptId $state"))
        }

        override fun onStandardizedIceConnectionChange(newState: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
            XLog.d(getLog("onIceGatheringChange", "$state"))
            if (state != PeerConnection.IceGatheringState.COMPLETE) return
            // Gate on finished, then hop to WEBRTC-HT, exactly like every SdpObserver in start() and
            // the MAX_GATHERING_WAIT timer: this callback arrives on the libwebrtc signaling thread and
            // negotiateWithServer() re-reads peerConnection and JNI-calls pc.localDescription, while
            // stop() frees that native PeerConnection with dispose() on WEBRTC-HT. Without the hop the
            // dispose can interleave between the flag check and the native call, which is a SIGSEGV no
            // Kotlin catch can contain. COMPLETE is the NORMAL path (it beats MAX_GATHERING_WAIT), so an
            // unlimited reconnect loop would take that race on every attempt.
            if (finished.get()) return
            coroutineScope.launch {
                if (finished.get()) return@launch
                negotiateWithServer()
            }
        }

        override fun onIceCandidate(candidate: IceCandidate?) {} // Non-trickle: candidates are embedded in the offer.
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onIceCandidateError(event: org.webrtc.IceCandidateErrorEvent?) {}
        override fun onSelectedCandidatePairChanged(event: org.webrtc.CandidatePairChangeEvent?) {}
        override fun onAddStream(stream: org.webrtc.MediaStream?) {}
        override fun onRemoveStream(stream: org.webrtc.MediaStream?) {}
        override fun onDataChannel(dataChannel: org.webrtc.DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: org.webrtc.RtpReceiver?, streams: Array<out org.webrtc.MediaStream>?) {}
        override fun onTrack(transceiver: RtpTransceiver?) {}

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            if (finished.get()) return
            XLog.i(getLog("onConnectionChange", "attempt=$attemptId $newState"))
            when (newState) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    connectedOnce = true
                    onConnected()
                }

                PeerConnection.PeerConnectionState.DISCONNECTED -> onDisconnected()
                PeerConnection.PeerConnectionState.FAILED -> fail(IllegalStateException("PeerConnection FAILED"))
                PeerConnection.PeerConnectionState.CLOSED -> Unit
                else -> Unit
            }
        }
    }

    internal fun start(localMediaStream: LocalMediaStream) {
        XLog.d(getLog("start", "attempt=$attemptId"))
        val pc = factory.createPeerConnection(rtcConfig, observer)
            ?: throw IllegalStateException("Failed to create PeerConnection")
        peerConnection = pc
        if (CaptureStats.enabled) statsJob = coroutineScope.launch { logStreamStats() }

        val videoTransceiver = pc.addTransceiver(
            localMediaStream.videoTrack,
            RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
        )
        videoTransceiver.setCodecPreferences(videoCodecs)
        videoSender = videoTransceiver.sender
        applyVideoEncodingParams(videoTransceiver.sender)

        if (enableAudio) {
            val audioTransceiver = pc.addTransceiver(
                localMediaStream.audioTrack,
                RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
            )
            audioTransceiver.setCodecPreferences(audioCodecs)
        }

        val offerConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
        }

        // Every SdpObserver callback and the gathering timer: bail out on finished, then re-read
        // peerConnection into a local and run the body on coroutineScope (the module HandlerThread
        // dispatcher). stop() disposes the native PeerConnection on that same thread, so this
        // serializes callbacks against dispose and removes the use-after-free window that the
        // reconnect loop would otherwise hit on every attempt.
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                if (finished.get()) return
                coroutineScope.launch {
                    if (finished.get()) return@launch
                    val livePc = peerConnection ?: return@launch
                    livePc.setLocalDescription(object : SdpObserver {
                        override fun onSetSuccess() {
                            if (finished.get()) return
                            XLog.d(getLog("setLocalDescription", "attempt=$attemptId OK; awaiting ICE gathering (bounded)"))
                            coroutineScope.launch {
                                delay(MAX_GATHERING_WAIT)
                                if (finished.get()) return@launch
                                if (!negotiationStarted.get()) {
                                    XLog.d(getLog("setLocalDescription", "attempt=$attemptId Gathering timeout; POSTing offer with candidates so far"))
                                    negotiateWithServer()
                                }
                            }
                        }

                        override fun onSetFailure(error: String?) {
                            if (finished.get()) return
                            fail(IllegalStateException("setLocalDescription failed: $error"))
                        }

                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onCreateFailure(p0: String?) {}
                    }, sdp)
                }
            }

            override fun onCreateFailure(error: String?) {
                if (finished.get()) return
                fail(IllegalStateException("createOffer failed: $error"))
            }

            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        }, offerConstraints)
    }

    private fun applyVideoEncodingParams(sender: org.webrtc.RtpSender) {
        runCatching {
            val params = sender.parameters ?: return
            // Resolution is reduced at CAPTURE (WebRtcProjectionManager), NOT here: scaleResolutionDownBy
            // is unreliable (WebRTC resets it on renegotiation → encoder reverts to full screen res).
            // Here we only cap bitrate and frame rate.
            params.encodings.forEach { encoding ->
                if (videoBitrateBits > 0) encoding.maxBitrateBps = videoBitrateBits
                if (videoFps > 0) encoding.maxFramerate = videoFps
            }
            // MAINTAIN_FRAMERATE: latency is the product's top priority — under congestion WebRTC
            // drops RESOLUTION and keeps the frame cadence, so glass-to-glass delay stays minimal
            // even when the picture gets soft. (BALANCED also cut fps, which reads as added delay;
            // MAINTAIN_RESOLUTION was worst — full res, slashed fps, heavy stutter.)
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            sender.parameters = params
        }.onFailure { XLog.w(getLog("applyVideoEncodingParams", "Failed: ${it.message}")) }
    }

    // MUST run on WEBRTC-HT (i.e. inside coroutineScope): it reads peerConnection and calls into the
    // native PeerConnection that stop() disposes on that thread, and it writes negotiateJob, which stop()
    // reads there. Both call sites satisfy this — the MAX_GATHERING_WAIT timer and onIceGatheringChange's
    // hop are coroutineScope.launch bodies.
    private fun negotiateWithServer() {
        if (finished.get()) return
        if (!negotiationStarted.compareAndSet(false, true)) return
        val pc = peerConnection ?: return
        val localSdp = pc.localDescription?.description ?: run {
            fail(IllegalStateException("localDescription is null after ICE gathering"))
            return
        }

        negotiateJob = coroutineScope.launch {
            val answerSdp = try {
                whipClient.sendOffer(localSdp)
            } catch (cause: Throwable) {
                // A cancelled stale attempt surfaces here as WhipException wrapping
                // CancellationException: finished is already true, so it is dropped, not reported.
                if (!finished.get()) fail(cause)
                return@launch
            }
            // The POST window is 6-15 s wide and the reconnect loop makes it common, so re-check
            // before touching the native PeerConnection.
            if (finished.get()) return@launch
            val livePc = peerConnection ?: return@launch
            livePc.setRemoteDescription(object : SdpObserver {
                override fun onSetSuccess() {
                    if (finished.get()) return
                    XLog.i(getLog("negotiateWithServer", "attempt=$attemptId Remote answer applied"))
                    coroutineScope.launch {
                        if (finished.get()) return@launch
                        // Re-apply encoding limits: setRemoteDescription(answer) renegotiates and resets the
                        // sender's RtpParameters back to defaults (full resolution, no bitrate/fps cap), so our
                        // maxBitrate/maxFramerate must be set AGAIN here or the encoder reverts and stutters.
                        videoSender?.let { applyVideoEncodingParams(it) }

                        // MediaMTX gives up at webrtcHandshakeTimeout (10 s by default); without our own
                        // watchdog we would wait for libwebrtc FAILED (~30 s consent timeout) instead.
                        iceTimeoutJob?.cancel()
                        iceTimeoutJob = coroutineScope.launch {
                            delay(iceConnectTimeoutMs)
                            if (!connectedOnce && !finished.get()) fail(IllegalStateException("ICE connect timeout"))
                        }
                    }
                }

                override fun onSetFailure(error: String?) {
                    if (finished.get()) return
                    fail(IllegalStateException("setRemoteDescription failed: $error"))
                }

                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onCreateFailure(p0: String?) {}
            }, SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
        }
    }

    private fun fail(cause: Throwable) {
        if (!finished.compareAndSet(false, true)) return
        XLog.w(getLog("fail", cause.message), cause)
        onFailed(cause)
    }

    /**
     * Non-blocking, non-suspending teardown: safe to call from the module HandlerThread.
     * DELETE goes out on the LIVE client and only then is the client closed — today's order
     * (close first) meant the DELETE never reached the server and the zombie publisher lingered.
     */
    internal fun stop() {
        XLog.d(getLog("stop", "attempt=$attemptId"))
        finished.set(true)
        negotiateJob?.cancel()
        iceTimeoutJob?.cancel()
        statsJob?.cancel()
        val client = whipClient
        ioScope.launch {
            client.delete(2_000)
            client.close()
        }
        runCatching { peerConnection?.dispose() }
        peerConnection = null
        videoSender = null
    }

    // Diagnostic switch on (CaptureStats.enabled, DiagnosticStats): the sent video every 2 s as one STREAMSTAT line. WEBRTC-HT, like stop().
    private var statsJob: Job? = null
    @Volatile private var lastStatsNs = 0L
    @Volatile private var lastFramesEncoded = 0L
    @Volatile private var lastFramesSent = 0L

    private suspend fun logStreamStats() {
        while (finished.get().not()) {
            delay(2_000)
            val pc = peerConnection ?: continue
            pc.getStats { report ->
                val m = report.statsMap.values.firstOrNull { it.type == "outbound-rtp" && it.members["kind"] == "video" }?.members
                    ?: return@getStats
                val now = System.nanoTime()
                val encoded = (m["framesEncoded"] as? Number)?.toLong() ?: 0L
                val sent = (m["framesSent"] as? Number)?.toLong() ?: 0L
                if (lastStatsNs != 0L) {
                    val sec = (now - lastStatsNs) / 1e9
                    XLog.d(
                        getLog(
                            "logStreamStats",
                            "STREAMSTAT encoded=%.1f fps sent=%.1f fps size=${m["frameWidth"]}x${m["frameHeight"]} statFps=${m["framesPerSecond"]} limit=${m["qualityLimitationReason"]}"
                                .format((encoded - lastFramesEncoded) / sec, (sent - lastFramesSent) / sec)
                        )
                    )
                }
                lastStatsNs = now
                lastFramesEncoded = encoded
                lastFramesSent = sent
            }
        }
    }

    // Convenience: whether the video sender exists (for keyframe requests, etc.).
    internal fun hasVideo(): Boolean = videoSender != null
}
