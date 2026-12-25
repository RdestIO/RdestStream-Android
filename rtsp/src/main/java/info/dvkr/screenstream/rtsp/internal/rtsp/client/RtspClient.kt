/*
 * Based on
 * - rtsp/src/main/java/com/pedro/rtsp/rtsp/RtspSender.kt,
 * - common/src/main/java/com/pedro/common/base/BaseSender.kt
 * of RootEncoder 2.5.9 (https://github.com/pedroSG94/RootEncoder), changed for this app.
 *
 * Copyright (C) 2024 pedroSG94.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package info.dvkr.screenstream.rtsp.internal.rtsp.client

import android.os.SystemClock
import androidx.annotation.AnyThread
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.reconnect.ReconnectPolicy
import info.dvkr.screenstream.rtsp.internal.AudioParams
import info.dvkr.screenstream.rtsp.internal.Codec
import info.dvkr.screenstream.rtsp.internal.MediaFrame
import info.dvkr.screenstream.rtsp.internal.Protocol
import info.dvkr.screenstream.rtsp.internal.RtpFrame
import info.dvkr.screenstream.rtsp.internal.RtspStreamingService
import info.dvkr.screenstream.rtsp.internal.VideoParams
import info.dvkr.screenstream.rtsp.internal.interleavedHeader
import info.dvkr.screenstream.rtsp.internal.rtsp.BitrateCalculator
import info.dvkr.screenstream.rtsp.internal.rtsp.RtcpReporter
import info.dvkr.screenstream.rtsp.internal.rtsp.RtspMessage
import info.dvkr.screenstream.rtsp.internal.rtsp.RtspUrl
import info.dvkr.screenstream.rtsp.internal.rtsp.mediaTransport
import info.dvkr.screenstream.rtsp.internal.rtsp.core.RtspBaseMessageHandler
import info.dvkr.screenstream.rtsp.internal.rtsp.packets.AacPacket
import info.dvkr.screenstream.rtsp.internal.rtsp.packets.Av1Packet
import info.dvkr.screenstream.rtsp.internal.rtsp.packets.G711Packet
import info.dvkr.screenstream.rtsp.internal.rtsp.packets.H264Packet
import info.dvkr.screenstream.rtsp.internal.rtsp.packets.H265Packet
import info.dvkr.screenstream.rtsp.internal.rtsp.packets.OpusPacket
import info.dvkr.screenstream.rtsp.internal.rtsp.packets.RtpBufferInaccessibleException
import info.dvkr.screenstream.rtsp.internal.rtsp.sockets.TcpStreamSocket
import info.dvkr.screenstream.rtsp.internal.rtsp.sockets.UdpStreamSocket
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.rtsp.ui.RtspError
import io.ktor.network.selector.SelectorManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.channels.onSuccess
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.channels.UnresolvedAddressException
import java.security.cert.CertificateException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.X509TrustManager
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

internal class RtspClient(
    appVersion: String,
    private val generation: Long,
    private val rtspUrl: RtspUrl,
    // What the settings ask for; an RTSPS session uses TCP whatever it says (protocolPolicy below).
    requestedProtocol: RtspSettings.Values.ProtocolPolicy,
    private val onlyVideo: Boolean,
    private val timeouts: Timeouts = Timeouts.INITIAL,
    // Replaces Android's trust store for the RTSPS chain (TcpStreamSocket); only tests pass one.
    private val trustManager: X509TrustManager? = null,
    // Defect D-1, second door. `scope` hosts connect()'s coroutine and - through
    // scope.coroutineContext - the ktor SelectorManager, BitrateCalculator and RtcpReporter. Anything
    // thrown outside a local try reaches nobody: canonically sendingLoop's setup section (the four
    // `UdpStreamSocket(...).apply { connect() }` calls, whose blocking InetAddress.getByName + bind
    // raise UnknownHostException / BindException / SocketException(ENETUNREACH)) sits ABOVE the only
    // try in that function, so the failure cancels connect() with that IOException as the cause;
    // connect()'s catch maps it to `e is CancellationException -> Unit`, a bare SupervisorJob returns
    // false from childCancelled, and StandaloneCoroutine.handleJobException then hands it to the
    // thread's default uncaught handler -> FATAL EXCEPTION on a Dispatchers.IO worker, i.e. process
    // death, which also destroys the cached MediaProjection consent this feature exists to preserve.
    // connect()'s finally has already emitted OnDisconnect (error == null), which
    // RtspStreamingService routes into handleTransportFailure, so the reconnect loop keeps its exact
    // behaviour and the handler only has to record the cause. Must not call getLog(): this is a
    // constructor default-argument expression, so there is no instance yet.
    private val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
                CoroutineExceptionHandler { _, e -> XLog.w("RtspClient [scope] Swallowed uncaught failure: $e", e) }
    ),
    private val onEvent: (RtspStreamingService.InternalEvent) -> Unit
) {

    private enum class State { IDLE, CONNECTING, STREAMING }

    private val protocolPolicy = mediaTransport(rtspUrl.tlsEnabled, requestedProtocol)

    internal data class Timeouts(
        val connectMs: Long, val responseMs: Long, val handshakeBudgetMs: Long,
        val keepAliveIntervalMs: Long, val keepAliveResponseMs: Long, val writeStallMs: Long
    ) {
        internal companion object {
            internal val INITIAL = Timeouts(10_000, 15_000, 90_000, 5_000, 5_000, 5_000)

            // 8 s connect, not 5 s: DNS + TCP + TLS 1.3 share one withTimeout and on a 1-2 s RTT
            // link five seconds is not enough.
            internal val RECONNECT = Timeouts(8_000, 5_000, 20_000, 5_000, 5_000, 5_000)
        }
    }

    private sealed class QueuedItem {
        class Frame(val frame: MediaFrame, val videoGeneration: Int?) : QueuedItem()
        class NewVideoParams(val videoParams: VideoParams, val videoGeneration: Int) : QueuedItem()
    }

    // Capacity bounds worst-case queued latency: at 30 fps, 10 frames ~= 330 ms.
    // (Was 32 ~= 1 s — too much for the latency-first product goal.)
    private class MediaFramesBuffer(val capacity: Int = 10) {
        private var itemsChannel = Channel<QueuedItem>(capacity = capacity) { item ->
            if (item is QueuedItem.Frame) {
                XLog.v(getLog("onUndeliveredElement", "Releasing frame: ${item.frame}"))
                item.frame.release()
            }
        }

        private val bufferedFrameCount = AtomicInteger(0)
        private val sendVideoFrames = AtomicLong(0)
        private val sendAudioFrames = AtomicLong(0)
        private val droppedVideoFrames = AtomicLong(0)
        private val droppedAudioFrames = AtomicLong(0)

        // Guarded by rtspLock
        fun trySendFrame(frame: MediaFrame, videoGeneration: Int?): ChannelResult<Unit> =
            itemsChannel.trySend(QueuedItem.Frame(frame, videoGeneration))
                .onSuccess { bufferedFrameCount.incrementAndGet() }
                .onFailure {
                    XLog.w(getLog("trySendFrame", "Frame discarded"))
                    frame.release()
                    when (frame) {
                        is MediaFrame.VideoFrame -> droppedVideoFrames.incrementAndGet()
                        is MediaFrame.AudioFrame -> droppedAudioFrames.incrementAndGet()
                    }
                }

        fun trySendNewVideoParams(videoParams: VideoParams, videoGeneration: Int): ChannelResult<Unit> =
            itemsChannel.trySend(QueuedItem.NewVideoParams(videoParams, videoGeneration))
                .onFailure { XLog.w(getLog("trySendNewVideoParams", "NewVideoParams discarded")) }

        suspend fun receiveItemWithTimeoutOrNull(timeMillis: Long = 100): QueuedItem? {
            val item = withTimeoutOrNull(timeMillis.milliseconds) { itemsChannel.receive() } ?: return null
            if (item is QueuedItem.Frame) {
                bufferedFrameCount.decrementAndGet()
                when (item.frame) {
                    is MediaFrame.VideoFrame -> sendVideoFrames.incrementAndGet()
                    is MediaFrame.AudioFrame -> sendAudioFrames.incrementAndGet()
                }
            }
            return item
        }

        fun hasCongestion(percentUsed: Float = 20f): Boolean {
            require(percentUsed in 0f..100f)
            val currentSize = bufferedFrameCount.get().toFloat()
            val totalCapacity = capacity.toFloat()
            return currentSize >= totalCapacity * (percentUsed / 100f)
        }

        // Fraction (0..1) of the send buffer currently occupied. Primary ABR congestion signal.
        fun queueFillFraction(): Float = (bufferedFrameCount.get().toFloat() / capacity.toFloat()).coerceIn(0f, 1f)

        // Cumulative dropped (video + audio) frames; ABR reads the delta between evaluations.
        fun totalDroppedFrames(): Long = droppedVideoFrames.get() + droppedAudioFrames.get()

        // Guarded by rtspLock
        fun clear() {
            itemsChannel.close()
            itemsChannel = Channel<QueuedItem>(capacity = capacity) { item ->
                if (item is QueuedItem.Frame) {
                    XLog.v(getLog("onUndeliveredElement", "Releasing frame: ${item.frame}"))
                    item.frame.release()
                }
            }
            bufferedFrameCount.set(0)
            sendVideoFrames.set(0)
            sendAudioFrames.set(0)
            droppedVideoFrames.set(0)
            droppedAudioFrames.set(0)
        }
    }

    internal class Ports(val client: Int, val server: Int) {
        companion object {
            fun getRandom() = Ports(ServerSocket(0).use { it.localPort }, ServerSocket(0).use { it.localPort })
            fun getEvenOddPair(): Ports {
                while (true) {
                    var s1: DatagramSocket? = null
                    var s2: DatagramSocket? = null
                    try {
                        s1 = DatagramSocket(0)
                        val p1 = s1.localPort
                        val even = if (p1 % 2 == 0) p1 else p1 - 1
                        if (even <= 0) continue
                        if (even != p1) {
                            s1.close()
                            s1 = DatagramSocket(even)
                        }
                        s2 = DatagramSocket(even + 1)
                        return Ports(even, even + 1)
                    } catch (_: Throwable) {
                        // try again
                    } finally {
                        runCatching { s1?.close() }
                        runCatching { s2?.close() }
                    }
                }
            }
        }
    }

    internal class SelectedPorts(
        val videoClient: Ports,
        val videoServer: Ports,
        val audioClient: Ports,
        val audioServer: Ports,
        val videoInterleaved: Pair<Int, Int>,
        val audioInterleaved: Pair<Int, Int>,
        val protocol: Protocol
    )

    private data class SetupResult(
        val client: Ports? = null,
        val server: Ports? = null,
        val interleaved: Pair<Int, Int>? = null,
        val protocol: Protocol
    )

    private val commandsManager = RtspClientMessageHandler(
        appVersion, rtspUrl.host, rtspUrl.port, rtspUrl.fullPath, rtspUrl.user, rtspUrl.password, basicAllowed = rtspUrl.tlsEnabled
    )
    private val selectorManager = SelectorManager(scope.coroutineContext)

    // ktor's TLS layer launches its own StandaloneCoroutine ("cio-tls-closer") in the context handed to
    // tls() to write the close_notify record. When the link is aborted under an in-flight write the
    // record cannot go out and that coroutine fails with ClosedWriteChannelException; a bare
    // Dispatchers.Default carries neither a Job nor a handler, so the failure reaches the thread's
    // default uncaught handler and kills the process (measured on device: rtsps leg, `svc wifi disable`
    // during a TLS write -> "FATAL EXCEPTION: DefaultDispatcher-worker-7 ... Software caused connection
    // abort"). The teardown failure itself is not actionable - the reconnect loop has already classified
    // the same abort via its own error path - so the handler only records it.
    private val tlsCoroutineContext = Dispatchers.Default + CoroutineExceptionHandler { _, e ->
        XLog.w(getLog("tlsCoroutineContext", "Swallowed TLS teardown failure: $e"), e)
    }
    private val mediaFramesBuffer = MediaFramesBuffer()
    private val videoParams = AtomicReference<CompletableDeferred<VideoParams>>(CompletableDeferred())
    private val audioParams = AtomicReference<AudioParams?>(null)

    // Abort/reconnect support.
    private val aborted = AtomicBoolean(false)
    private val gracefulTeardown = AtomicBoolean(false)
    private val activeTcpSocket = AtomicReference<TcpStreamSocket?>(null)
    private val probeSignal = Channel<Unit>(Channel.CONFLATED)
    private val latestVideoParams = AtomicReference<VideoParams?>(null)

    @Volatile
    private var closingJob: Job? = null

    @Volatile
    private var cleanupJob: Job? = null

    private companion object {
        // MUST live in the companion: `scope` (constructor) is what stop() cancels, so it cannot host
        // the coroutine performing that cancellation.
        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    init {
        commandsManager.defaultResponseTimeoutMs = timeouts.responseMs
    }

    private val rtspLock = Any()

    // Guarded by rtspLock
    private var currentState = State.IDLE
        set(value) {
            field = value
            XLog.v(getLog("currentState", "State changed to: $value"))
        }

    private var connectionJob = AtomicReference<Job?>(null)
    private var currentVideoGeneration = 0
    private var acceptVideoFrames = true

    // Send-side ABR signals (there is no RTCP receiver feedback on this path).
    // lastMeasuredBitrateBps is fed by BitrateCalculator; lastDropSnapshot tracks the drop counter
    // baseline so congestionSnapshot() can return a per-interval delta.
    private val lastMeasuredBitrateBps = AtomicLong(0)
    private val lastDropSnapshot = AtomicLong(0)

    internal data class CongestionSnapshot(
        val queueFillFraction: Float,
        val dropsDelta: Int,
        val throughputBps: Long,
        val isStreaming: Boolean
    )

    /**
     * Read-only snapshot of the current send-side congestion signals for the ABR controller.
     * [dropsDelta] is the number of frames dropped since the previous call (the baseline is advanced
     * on each call). Safe to call from any thread.
     */
    @AnyThread
    internal fun congestionSnapshot(): CongestionSnapshot {
        val totalDropped = mediaFramesBuffer.totalDroppedFrames()
        val prev = lastDropSnapshot.getAndSet(totalDropped)
        val delta = (totalDropped - prev).coerceAtLeast(0L).toInt()
        val streaming = synchronized(rtspLock) { currentState == State.STREAMING }
        return CongestionSnapshot(
            queueFillFraction = mediaFramesBuffer.queueFillFraction(),
            dropsDelta = delta,
            throughputBps = lastMeasuredBitrateBps.get(),
            isStreaming = streaming
        )
    }

    @Throws
    @AnyThread
    internal fun setVideoData(videoCodec: Codec.Video, sps: ByteArray, pps: ByteArray?, vps: ByteArray?) = synchronized(rtspLock) {
        XLog.d(getLog("setVideoData", "$videoCodec"))

        val params = when (videoCodec) {
            Codec.Video.H264 -> VideoParams(codec = videoCodec, sps = sps, pps = pps, vps = null)
            Codec.Video.H265 -> VideoParams(codec = videoCodec, sps = sps, pps = pps, vps = vps)
            Codec.Video.AV1 -> VideoParams(videoCodec, sps, pps, vps)
        }
        // Unconditional: params arriving during the handshake or in the OnConnectionSuccess ->
        // STREAMING window would complete an already completed CompletableDeferred and be silently
        // lost, leaving in-band SPS out of sync with the announced SDP.
        latestVideoParams.set(params)
        if (currentState == State.STREAMING) {
            mediaFramesBuffer.trySendNewVideoParams(params, currentVideoGeneration)
            acceptVideoFrames = true
        } else {
            videoParams.get().complete(params)
        }
    }

    @Throws
    @AnyThread
    internal fun setAudioData(params: AudioParams?) = synchronized(rtspLock) {
        if (params == null) {
            audioParams.set(null)
            return@synchronized
        }
        XLog.d(getLog("setAudioData", "${params.codec}"))
        if (currentState == State.STREAMING) error("Cannot change audio codec while streaming")
        if (onlyVideo) error("Cannot change audio codec in only video mode")

        audioParams.set(params)
    }

    @AnyThread
    internal fun enqueueFrame(frame: MediaFrame) = synchronized(rtspLock) {
        val detachedFrame = runCatching { frame.detachedCopy() }
            .onFailure { XLog.w(getLog("enqueueFrame", "Failed to detach frame. Dropping.")) }
            .getOrNull()

        frame.release()

        if (detachedFrame == null) {
            return@synchronized
        }

        val videoGeneration = if (detachedFrame is MediaFrame.VideoFrame) {
            if (!acceptVideoFrames) {
                detachedFrame.release()
                return@synchronized
            }
            currentVideoGeneration
        } else {
            null
        }

        if (currentState != State.STREAMING || detachedFrame is MediaFrame.AudioFrame && onlyVideo) {
            detachedFrame.release()
        } else {
            mediaFramesBuffer.trySendFrame(detachedFrame, videoGeneration)
        }
    }

    @AnyThread
    internal fun beginVideoReconfigure() {
        synchronized(rtspLock) {
            if (currentState != State.STREAMING) return
            currentVideoGeneration++
            acceptVideoFrames = false
        }
    }

    /** Fires one immediate keep-alive probe (hint from NetworkMonitor); never blocks. */
    @AnyThread
    internal fun probeNow() {
        probeSignal.trySend(Unit)
    }

    internal fun connect() {
        scope.launch {
            var error: Throwable? = null
            // Own handle on the socket, independent of [activeTcpSocket]. stop(graceful = false) does
            // activeTcpSocket.getAndSet(null)?.closeNow(), while TcpStreamSocket assigns its internal
            // FD only after the whole connect+TLS chain has completed (TcpStreamSocket.connect). An
            // abort landing inside that chain closes nothing, and the chain then hands back a live,
            // connected socket the already-nulled atomic can no longer reach - a leaked FD plus a live
            // RTSP session toward the server on every aborted attempt, and rule 6 aborts an in-flight
            // attempt on every NETMON LOST. This reference survives the getAndSet and is always closed
            // by the finally below; closeNow() is idempotent, so closing twice is harmless.
            var ownedSocket: TcpStreamSocket? = null
            try {
                synchronized(rtspLock) {
                    if (currentState != State.IDLE) error("Cannot connect while streaming")
                    currentState = State.CONNECTING
                    currentVideoGeneration = 0
                    acceptVideoFrames = true
                }

                val videoParams = withTimeoutOrNull(5_000.milliseconds) { this@RtspClient.videoParams.get().await() }
                if (videoParams?.isOk != true) error("SPS/PPS/VPS not set or incomplete for video codec.")

                val tcp = TcpStreamSocket(tlsCoroutineContext, selectorManager, rtspUrl.host, rtspUrl.port, rtspUrl.tlsEnabled, trustManager)
                    .also { ownedSocket = it }        // before connect(): the abort race is inside it
                    .apply {
                        activeTcpSocket.set(this)
                        withWriteLock { connect(timeouts.connectMs) }
                    }

                val audioParams = if (onlyVideo) null else this@RtspClient.audioParams.get()

                // IOException, not a timeout: a CancellationException would be swallowed by the
                // `e is CancellationException -> Unit` branch below and produce a bare OnDisconnect.
                val ports = withTimeoutOrNull(timeouts.handshakeBudgetMs.milliseconds) {
                    doRtspHandshake(tcp, rtspUrl, videoParams, audioParams)
                } ?: throw IOException("Handshake timeout")

                onEvent(RtspStreamingService.InternalEvent.RtspClient.OnConnectionSuccess(generation))

                val sendingJob = launch { sendingLoop(tcp, ports, videoParams, audioParams) }
                launch { keepAliveLoop(tcp) }.join()
                sendingJob.cancelAndJoin()
            } catch (e: Throwable) {
                val mappedMessage = when (e) {
                    is UnresolvedAddressException -> "Invalid address"
                    is TimeoutCancellationException, is SocketTimeoutException -> "Timeout"
                    is SSLHandshakeException, is CertificateException -> "TLS error"
                    is IOException -> e.message ?: "Connection failed"
                    else -> null
                }
                when {
                    e is CancellationException -> Unit

                    e is RtspError.ClientError -> {
                        XLog.w(getLog("connect", "Connection error: ${e.message}"), e)
                        onEvent(RtspStreamingService.InternalEvent.RtspClient.OnError(generation, e))
                        error = e
                    }

                    mappedMessage != null -> {
                        XLog.w(getLog("connect", "Connection error: $mappedMessage"), e)
                        onEvent(
                            RtspStreamingService.InternalEvent.RtspClient.OnError(
                                generation, RtspError.ClientError.Failed(mappedMessage)
                            )
                        )
                        error = e
                    }

                    else -> {
                        XLog.w(getLog("connect", "Unknown error: ${e.message}"), e)
                        onEvent(RtspStreamingService.InternalEvent.Error(RtspError.UnknownError(e)))
                        error = e
                    }
                }
            } finally {
                // The only TEARDOWN path in this client: <=2 s on a graceful stop, 0 s on abort.
                withContext(NonCancellable) {
                    val socket = activeTcpSocket.get()
                    if (gracefulTeardown.get() && socket != null && socket.isConnected()) {
                        withTimeoutOrNull(1_000.milliseconds) {
                            socket.withWriteLock { runCatching { writeAndFlush(commandsManager.createTeardown()) } }
                        }
                        runCatching {
                            commandsManager.getResponseWithTimeout(
                                socket, RtspBaseMessageHandler.Method.TEARDOWN, timeoutMs = 1_000
                            )
                        }
                    }
                    activeTcpSocket.getAndSet(null)?.closeNow()
                    ownedSocket?.closeNow()           // the abort-race socket; see the declaration above
                }

                videoParams.getAndSet(CompletableDeferred()).cancel()
                audioParams.set(null)
                synchronized(rtspLock) { currentState = State.IDLE }

                if (error == null) onEvent(RtspStreamingService.InternalEvent.RtspClient.OnDisconnect(generation))
            }
        }.also {
            connectionJob.set(it)
        }
    }

    /**
     * Non-blocking, lock-free teardown. Called from RTSP-HT, so it must never park: the FD is closed
     * first (that wakes a suspended flush/read), then the connection job is cancelled and joined on a
     * companion scope, capped by [ReconnectPolicy.Config.abortJoinCapMs] (3 s) - the same cap
     * [awaitClosed] uses, read from the policy so the number lives in exactly one place.
     */
    @AnyThread
    internal fun stop(graceful: Boolean) {
        XLog.d(getLog("stop", "graceful=$graceful"))
        if (!aborted.compareAndSet(false, true)) return
        gracefulTeardown.set(graceful)
        if (!graceful) activeTcpSocket.getAndSet(null)?.closeNow()
        val job = connectionJob.getAndSet(null)
        closingJob = job                   // awaitClosed() would otherwise read an already nulled ref
        job?.cancel()
        cleanupJob = ioScope.launch {
            val startedAtMs = SystemClock.elapsedRealtime()
            // job == null means connect() was never called: nothing to join, so nothing to warn about.
            val joinCapMs = ReconnectPolicy.DEFAULT.config.abortJoinCapMs
            val joined = job == null || withTimeoutOrNull(joinCapMs.milliseconds) { job.join() } != null
            if (!joined) XLog.w(this@RtspClient.getLog("stop", "join timeout"))
            activeTcpSocket.getAndSet(null)?.closeNow()
            runCatching { selectorManager.close() }
            scope.cancel()
            XLog.i(
                this@RtspClient.getLog(
                    "stop", "closed graceful=$graceful in ${SystemClock.elapsedRealtime() - startedAtMs} ms"
                )
            )
        }
    }

    /**
     * Joins the cleanup started by [stop]. After it returns the selector is closed, `scope` is
     * cancelled and the UDP sockets / RtcpReporter (BYE) are finished - only then may the controller
     * report ReconnectAbortDone, which is what keeps "exactly one transport alive" true.
     */
    internal suspend fun awaitClosed(timeoutMs: Long = ReconnectPolicy.DEFAULT.config.abortJoinCapMs): Boolean =
        withTimeoutOrNull(timeoutMs.milliseconds) { cleanupJob?.join() ?: closingJob?.join() } != null

    @Throws
    private suspend fun doRtspHandshake(
        tcpSocket: TcpStreamSocket, rtspUrl: RtspUrl, videoParams: VideoParams, audioParams: AudioParams?
    ): SelectedPorts {
        commandsManager.reset()

        // 1) OPTIONS
        tcpSocket.withWriteLock { writeAndFlush(commandsManager.createOptions()) }
        var optionsResp = commandsManager.getResponseWithTimeout(tcpSocket, RtspBaseMessageHandler.Method.OPTIONS)
        if (optionsResp.status == 401) {
            if (rtspUrl.hasAuth().not()) throw RtspError.ClientError.NoCredentialsError()
            commandsManager.applyAuthFor(RtspBaseMessageHandler.Method.OPTIONS, rtspUrl.fullPath, optionsResp.text)
            tcpSocket.withWriteLock { writeAndFlush(commandsManager.createOptions()) }
            optionsResp = commandsManager.getResponseWithTimeout(tcpSocket, RtspBaseMessageHandler.Method.OPTIONS)
        }
        when (optionsResp.status) {
            200 -> Unit
            401 -> throw RtspError.ClientError.AuthError()
            403 -> throw RtspError.ClientError.AccessDenied()
            else -> throw RtspError.ClientError.Failed("OPTIONS: [${optionsResp.status}] ${optionsResp.text}")
        }

        // 2) ANNOUNCE
        tcpSocket.withWriteLock { writeAndFlush(commandsManager.createAnnounce(videoParams, audioParams)) }
        val announceResp = commandsManager.getResponseWithTimeout(tcpSocket, RtspBaseMessageHandler.Method.ANNOUNCE)

        when (announceResp.status) {
            200 -> XLog.d(getLog("doRtspHandshake", "ANNOUNCE success"))
            403 -> throw RtspError.ClientError.AccessDenied()
            401 -> when {
                rtspUrl.hasAuth().not() -> throw RtspError.ClientError.NoCredentialsError()
                else -> {
                    commandsManager.applyAuthFor(
                        RtspBaseMessageHandler.Method.ANNOUNCE,
                        rtspUrl.fullPath,
                        announceResp.text,
                        videoParams,
                        audioParams
                    )
                    tcpSocket.withWriteLock { writeAndFlush(commandsManager.createAnnounce(videoParams, audioParams)) }
                    val announceWithAuth = commandsManager.getResponseWithTimeout(tcpSocket, RtspBaseMessageHandler.Method.ANNOUNCE)
                    when (announceWithAuth.status) {
                        200 -> XLog.d(getLog("doRtspHandshake", "ANNOUNCE with auth success"))
                        401 -> throw RtspError.ClientError.AuthError()
                        else -> throw RtspError.ClientError.Failed("ANNOUNCE: [${announceWithAuth.status}] ${announceWithAuth.text}")
                    }
                }
            }

            else -> throw RtspError.ClientError.Failed("ANNOUNCE: [${announceResp.status}] ${announceResp.text}")
        }

        // 3) SETUP for video
        var videoClientPorts = if (protocolPolicy == RtspSettings.Values.ProtocolPolicy.TCP) Ports.getRandom() else Ports.getEvenOddPair()
        var videoServerPorts = Ports.getRandom()
        var videoInterleaved = (RtpFrame.VIDEO_TRACK_ID shl 1) to ((RtpFrame.VIDEO_TRACK_ID shl 1) + 1)
        val videoResult = setupTrack(tcpSocket, videoClientPorts, RtpFrame.VIDEO_TRACK_ID, protocolPolicy)
        videoResult.client?.let { videoClientPorts = it }
        videoResult.server?.let { videoServerPorts = it }
        videoResult.interleaved?.let { videoInterleaved = it }

        if (protocolPolicy == RtspSettings.Values.ProtocolPolicy.AUTO) {
            XLog.i(getLog("doRtspHandshake", "AUTO selected transport: ${videoResult.protocol}"))
        }

        // 4) SETUP for audio
        val audioPolicy = when (protocolPolicy) {
            RtspSettings.Values.ProtocolPolicy.AUTO ->
                if (videoResult.protocol == Protocol.UDP) RtspSettings.Values.ProtocolPolicy.UDP
                else RtspSettings.Values.ProtocolPolicy.TCP

            else -> protocolPolicy
        }
        var audioClientPorts = if (audioPolicy == RtspSettings.Values.ProtocolPolicy.TCP) Ports.getRandom() else Ports.getEvenOddPair()

        var audioServerPorts = Ports.getRandom()
        var audioInterleaved = (RtpFrame.AUDIO_TRACK_ID shl 1) to ((RtpFrame.AUDIO_TRACK_ID shl 1) + 1)
        if (!onlyVideo && audioParams != null) {
            val audioResult = setupTrack(tcpSocket, audioClientPorts, RtpFrame.AUDIO_TRACK_ID, audioPolicy)
            audioResult.client?.let { audioClientPorts = it }
            audioResult.server?.let { audioServerPorts = it }
            audioResult.interleaved?.let { audioInterleaved = it }
        }

        // 5) RECORD
        tcpSocket.withWriteLock { writeAndFlush(commandsManager.createRecord()) }
        val recordResp = commandsManager.getResponseWithTimeout(tcpSocket, RtspBaseMessageHandler.Method.RECORD)
        if (recordResp.status == 401) {
            if (rtspUrl.hasAuth().not()) throw RtspError.ClientError.NoCredentialsError()
            commandsManager.applyAuthFor(RtspBaseMessageHandler.Method.RECORD, rtspUrl.fullPath, recordResp.text)
            tcpSocket.withWriteLock { writeAndFlush(commandsManager.createRecord()) }
            val retry = commandsManager.getResponseWithTimeout(tcpSocket, RtspBaseMessageHandler.Method.RECORD)
            when (retry.status) {
                200 -> Unit
                401 -> throw RtspError.ClientError.AuthError()
                403 -> throw RtspError.ClientError.AccessDenied()
                else -> throw RtspError.ClientError.Failed("RECORD: [${retry.status}] ${retry.text}")
            }
        } else {
            when (recordResp.status) {
                200 -> Unit
                403 -> throw RtspError.ClientError.AccessDenied()
                else -> throw RtspError.ClientError.Failed("RECORD: [${recordResp.status}] ${recordResp.text}")
            }
        }

        return SelectedPorts(
            videoClientPorts, videoServerPorts, audioClientPorts, audioServerPorts, videoInterleaved, audioInterleaved, videoResult.protocol
        )
    }

    @Throws
    private suspend fun setupTrack(
        tcpSocket: TcpStreamSocket,
        clientPorts: Ports,
        trackId: Int,
        protocolPolicy: RtspSettings.Values.ProtocolPolicy
    ): SetupResult {
        val setupUriPath = "${rtspUrl.fullPath}/trackID=$trackId"
        tcpSocket.withWriteLock {
            writeAndFlush(
                commandsManager.createSetup(protocolPolicy, clientPorts.client, clientPorts.server, trackId)
            )
        }
        var setupRes = commandsManager.getResponseWithTimeout(tcpSocket, RtspBaseMessageHandler.Method.SETUP)

        if (setupRes.status == 401) {
            if (rtspUrl.hasAuth().not()) throw RtspError.ClientError.NoCredentialsError()
            commandsManager.applyAuthFor(RtspBaseMessageHandler.Method.SETUP, setupUriPath, setupRes.text)
            tcpSocket.withWriteLock {
                writeAndFlush(commandsManager.createSetup(protocolPolicy, clientPorts.client, clientPorts.server, trackId))
            }
            setupRes = commandsManager.getResponseWithTimeout(tcpSocket, RtspBaseMessageHandler.Method.SETUP)
        }

        when (setupRes.status) {
            200 -> Unit
            401 -> throw RtspError.ClientError.AuthError()
            403 -> throw RtspError.ClientError.AccessDenied()
            else -> throw RtspError.ClientError.Failed("SETUP track $trackId: [${setupRes.status}] ${setupRes.text}")
        }

        val interleaved = commandsManager.getInterleaved(setupRes)
        val pair = if (interleaved == null) commandsManager.getPorts(setupRes) else null
        return when (protocolPolicy) {
            RtspSettings.Values.ProtocolPolicy.TCP -> interleaved?.let {
                SetupResult(interleaved = it, protocol = Protocol.TCP)
            } ?: throw RtspError.ClientError.Failed("SETUP track $trackId: Missing/invalid Transport header")

            RtspSettings.Values.ProtocolPolicy.UDP -> {
                if (interleaved != null) throw RtspError.ClientError.Failed("SETUP track $trackId: Unexpected TCP Transport")
                if (pair?.first == null && pair?.second == null) {
                    throw RtspError.ClientError.Failed("SETUP track $trackId: Missing/invalid Transport header")
                }
                SetupResult(client = pair.first, server = pair.second, protocol = Protocol.UDP)
            }

            RtspSettings.Values.ProtocolPolicy.AUTO -> {
                if (interleaved != null) return SetupResult(interleaved = interleaved, protocol = Protocol.TCP)
                if (pair?.first == null && pair?.second == null) {
                    throw RtspError.ClientError.Failed("SETUP track $trackId: Missing/invalid Transport header")
                }
                SetupResult(client = pair.first, server = pair.second, protocol = Protocol.UDP)
            }
        }
    }

    private suspend fun keepAliveLoop(tcpSocket: TcpStreamSocket) {
        while (currentCoroutineContext().isActive) {
            val idleMs = minOf(
                commandsManager.getSuggestedKeepAliveDelayMs(timeouts.keepAliveIntervalMs),
                timeouts.keepAliveIntervalMs
            )
            withTimeoutOrNull(idleMs.milliseconds) { probeSignal.receive() }
            try {
                val startedAtMs = SystemClock.elapsedRealtime()
                val hasSession = commandsManager.hasSession()
                val method = if (hasSession) RtspBaseMessageHandler.Method.GET_PARAMETER else RtspBaseMessageHandler.Method.OPTIONS
                var message = if (hasSession) commandsManager.createGetParameter() else commandsManager.createOptions()
                writeKeepAlive(tcpSocket, message)
                var response = commandsManager.getResponseWithTimeout(tcpSocket, method, timeoutMs = timeouts.keepAliveResponseMs)
                if (response.status == 401) {
                    if (rtspUrl.hasAuth().not()) throw RtspError.ClientError.NoCredentialsError()
                    commandsManager.applyAuthFor(method, rtspUrl.fullPath, response.text)
                    message = if (hasSession) commandsManager.createGetParameter() else commandsManager.createOptions()
                    writeKeepAlive(tcpSocket, message)
                    response = commandsManager.getResponseWithTimeout(tcpSocket, method, timeoutMs = timeouts.keepAliveResponseMs)
                }
                when (response.status) {
                    200 -> XLog.v(getLog("keepAliveLoop", "KEEPALIVE ok rtt=${SystemClock.elapsedRealtime() - startedAtMs}"))
                    401 -> throw RtspError.ClientError.AuthError()
                    403 -> throw RtspError.ClientError.AccessDenied()
                    else -> throw RtspError.ClientError.Failed("${method.name}: [${response.status}] ${response.text}")
                }
            } catch (e: Throwable) {
                // One shared catch: the old empty `catch (_: CancellationException)` swallowed our own
                // withTimeout, which fires while the reader is parked in readLine()/readFully (those
                // are NOT wrapped in runCatching) - the main UDP liveness detector would go silent.
                val cause = if (e is CancellationException) {
                    if (!currentCoroutineContext().isActive) return   // real abort: leave quietly
                    IOException("Keep-alive timeout", e)              // our timeout: this is a link failure
                } else e
                if (!currentCoroutineContext().isActive) return
                if (tcpSocket.isConnected().not()) return             // EOF: connect()'s finally emits OnDisconnect
                if (cause is RtspError.ClientError) {
                    onEvent(RtspStreamingService.InternalEvent.RtspClient.OnError(generation, cause))
                } else {
                    onEvent(
                        RtspStreamingService.InternalEvent.RtspClient.OnError(
                            generation, RtspError.ClientError.Failed("Keep-alive failed: ${cause.message}")
                        )
                    )
                }
                tcpSocket.closeNow()
                currentCoroutineContext().cancel()
                return
            }
        }
    }

    private suspend fun writeKeepAlive(tcpSocket: TcpStreamSocket, message: RtspMessage) {
        withTimeoutOrNull(timeouts.keepAliveResponseMs.milliseconds) {
            tcpSocket.withWriteLock { writeAndFlush(message) }
        } ?: throw IOException("Keep-alive write stalled")
    }

    private suspend fun sendingLoop(tcpSocket: TcpStreamSocket, ports: SelectedPorts, videoParams: VideoParams, audioParams: AudioParams?) {
        val hasAudio = audioParams != null
        var activeVideoGeneration = 0
        var ssrcVideo = Random.nextInt().toLong() and 0xFFFFFFFFL
        val ssrcAudio = if (hasAudio) Random.nextInt().toLong() and 0xFFFFFFFFL else 0L
        val protocol = ports.protocol

        val videoUdpSocket = if (protocol == Protocol.TCP) null else
            UdpStreamSocket(selectorManager, rtspUrl.host, ports.videoServer.client, ports.videoClient.client).apply { connect() }

        val audioUdpSocket = if (protocol == Protocol.TCP || !hasAudio) null else
            UdpStreamSocket(selectorManager, rtspUrl.host, ports.audioServer.client, ports.audioClient.client).apply { connect() }

        val bitrateCalculator = BitrateCalculator(scope) { bitrate ->
            lastMeasuredBitrateBps.set(bitrate)
            onEvent(RtspStreamingService.InternalEvent.RtspClient.OnBitrate(generation, bitrate))
        }

        val videoRtcpChannel = ports.videoInterleaved.second
        val audioRtcpChannel = ports.audioInterleaved.second
        val reporter = RtcpReporter(
            scope = scope,
            protocol = protocol,
            writeToTcpSocket = { tcpHeader, data ->
                if (protocol == Protocol.TCP) {
                    val channelId = tcpHeader[1].toInt() and 0xFF
                    val mapped = when (channelId) {
                        1 -> videoRtcpChannel
                        3 -> audioRtcpChannel
                        else -> channelId
                    }
                    tcpHeader[1] = mapped.toByte()
                }
                withTimeoutOrNull(timeouts.writeStallMs.milliseconds) {
                    tcpSocket.withWriteLock { if (isConnected()) writeAndFlush(tcpHeader, data) }
                } ?: throw IOException("Write stalled > ${timeouts.writeStallMs} ms")
            },
            videoUdpSocket = if (protocol == Protocol.TCP) null else
                UdpStreamSocket(selectorManager, rtspUrl.host, ports.videoServer.server, ports.videoClient.server).apply { connect() },
            audioUdpSocket = if (protocol == Protocol.TCP || !hasAudio) null else
                UdpStreamSocket(selectorManager, rtspUrl.host, ports.audioServer.server, ports.audioClient.server).apply { connect() },
            ssrcVideo = ssrcVideo,
            ssrcAudio = ssrcAudio
        )

        val videoPacket = when (videoParams.codec) {
            Codec.Video.H264 -> H264Packet().apply { setVideoInfo(videoParams.sps, videoParams.pps!!) }
            Codec.Video.H265 -> H265Packet().apply { setVideoInfo(videoParams.sps, videoParams.pps!!, videoParams.vps!!) }
            Codec.Video.AV1 -> Av1Packet()
        }.apply { setSSRC(ssrcVideo) }

        val audioPacket = audioParams?.run {
            when (audioParams.codec) {
                Codec.Audio.G711 -> G711Packet().apply { setAudioInfo(audioParams.sampleRate) }
                Codec.Audio.AAC -> AacPacket().apply { setAudioInfo(audioParams.sampleRate) }
                Codec.Audio.OPUS -> OpusPacket().apply { setAudioInfo(audioParams.sampleRate) }
            }.apply { setSSRC(ssrcAudio) }
        }

        try {
            synchronized(rtspLock) {
                currentState = State.STREAMING
                mediaFramesBuffer.clear()
                val latest = latestVideoParams.get()
                if (latest != null && latest !== videoParams) {   // videoParams = the ones the packetizer was built from
                    XLog.i(getLog("sendingLoop", "Re-sending video params captured during handshake"))
                    mediaFramesBuffer.trySendNewVideoParams(latest, currentVideoGeneration)
                    acceptVideoFrames = true
                }
            }
            onEvent(RtspStreamingService.InternalEvent.RtspClient.OnStreaming(generation))
            bitrateCalculator.start()

            while (currentCoroutineContext().isActive) {
                val queuedItem = mediaFramesBuffer.receiveItemWithTimeoutOrNull() ?: continue

                try {
                    when (queuedItem) {
                        is QueuedItem.Frame -> {
                            if (queuedItem.frame is MediaFrame.VideoFrame && queuedItem.videoGeneration != activeVideoGeneration) {
                                continue
                            }
                            // If queue is congested, drop non-key video frames to reduce latency.
                            // 50% of the 10-frame buffer = drop starts at ~170 ms of backlog.
                            if (queuedItem.frame is MediaFrame.VideoFrame && mediaFramesBuffer.hasCongestion(50f) && queuedItem.frame.info.isKeyFrame.not()) {
                                continue
                            }
                            val rtpFrames = when (val mediaFrame = queuedItem.frame) {
                                is MediaFrame.VideoFrame -> videoPacket.createPacket(mediaFrame)
                                is MediaFrame.AudioFrame -> audioPacket?.createPacket(mediaFrame) ?: emptyList()
                            }

                            for (rtpFrame in rtpFrames) {
                                when {
                                    protocol == Protocol.TCP ->
                                        withTimeoutOrNull(timeouts.writeStallMs.milliseconds) {
                                            tcpSocket.withWriteLock {
                                                if (isConnected()) {
                                                    val channel = when (rtpFrame) {
                                                        is RtpFrame.Video -> ports.videoInterleaved.first
                                                        is RtpFrame.Audio -> ports.audioInterleaved.first
                                                    }
                                                    val tcpHeader = interleavedHeader(channel, rtpFrame.length)
                                                    writeAndFlush(tcpHeader, rtpFrame.buffer, 0, rtpFrame.length)
                                                }
                                            }
                                        } ?: throw IOException("Write stalled > ${timeouts.writeStallMs} ms")

                                    rtpFrame is RtpFrame.Video -> videoUdpSocket?.write(rtpFrame.buffer, 0, rtpFrame.length)
                                    rtpFrame is RtpFrame.Audio -> audioUdpSocket?.write(rtpFrame.buffer, 0, rtpFrame.length)
                                }

                                bitrateCalculator.addBytes(rtpFrame.length + if (protocol == Protocol.TCP) 4 else 0)
                                reporter.update(rtpFrame)
                            }
                        }

                        is QueuedItem.NewVideoParams -> {
                            val vParams = queuedItem.videoParams
                            activeVideoGeneration = queuedItem.videoGeneration
                            when {
                                vParams.codec is Codec.Video.H264 && videoPacket is H264Packet -> {
                                    XLog.w(getLog("sendingLoop", "Applying new SPS/PPS for H264"))
                                    videoPacket.reset()
                                    ssrcVideo = Random.nextInt().toLong() and 0xFFFFFFFFL
                                    videoPacket.setSSRC(ssrcVideo)
                                    reporter.setSsrcVideo(ssrcVideo)
                                    videoPacket.setVideoInfo(vParams.sps, vParams.pps!!)
                                }

                                vParams.codec is Codec.Video.H265 && videoPacket is H265Packet -> {
                                    XLog.w(getLog("sendingLoop", "Applying new VPS/SPS/PPS for H265"))
                                    videoPacket.reset()
                                    ssrcVideo = Random.nextInt().toLong() and 0xFFFFFFFFL
                                    videoPacket.setSSRC(ssrcVideo)
                                    reporter.setSsrcVideo(ssrcVideo)
                                    videoPacket.setVideoInfo(vParams.sps, vParams.pps!!, vParams.vps!!)
                                }
                            }
                        }
                    }
                } catch (_: CancellationException) {
                } catch (error: RtpBufferInaccessibleException) {
                    XLog.w(getLog("sendingLoop", "Dropping frame: ${error.message}"), error)
                } catch (error: Throwable) {
                    if (currentCoroutineContext().isActive.not()) return
                    // The CLASS goes into the text on purpose (defect D-2): the canonical UDP
                    // blackhole is a PortUnreachableException whose `message` is null, which used to
                    // reach the classifier as the useless "Error sending packet: null". Both copies
                    // must stay identical - the log line is the device-run marker for the reason= the
                    // reducer records, and RtspFailureClassifier.isUdpMediaFailure matches this text.
                    val reason = "Error sending packet: ${error.javaClass.simpleName}: ${error.message}"
                    XLog.w(getLog("sendingLoop", reason), error)
                    onEvent(
                        RtspStreamingService.InternalEvent.RtspClient.OnError(
                            generation, RtspError.ClientError.Failed(reason)
                        )
                    )
                    currentCoroutineContext().cancel()
                } finally {
                    if (queuedItem is QueuedItem.Frame) {
                        queuedItem.frame.release()
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                bitrateCalculator.stop()
                reporter.close()
                videoUdpSocket?.close()
                audioUdpSocket?.close()
            }
            synchronized(rtspLock) {
                currentState = State.IDLE
                currentVideoGeneration = 0
                acceptVideoFrames = true
                mediaFramesBuffer.clear()
            }
        }
    }
}
