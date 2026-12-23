package info.dvkr.screenstream.rtsp.internal

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fences for the teardown invariants that have no JVM seam at all:
 * `RtspStreamingService` needs an Android `Service` + `ConnectivityManager` + a live HandlerThread,
 * and `RtspClient.connect()` needs a real socket and ktor selector. The first two invariants were
 * carried forward through several reviews without being implemented, and none of them has any other
 * automated gate - a source check that fails loudly is worth more here than no check at all.
 *
 * 1. `destroyService()` must release the session locks itself. `stopStream` is the only other
 *    release site, and a timed-out `destroyJob.join()` drops the queued `Destroy` message, so
 *    `stopStream` may never run; `StreamSessionLocks` unlocks only when the last holder is gone, so
 *    the partial wake lock and the Wi-Fi lock would then stay held for the whole process lifetime.
 * 2. `connect()` must keep its own reference to the `TcpStreamSocket` and close it in the `finally`.
 *    `stop(graceful = false)` nulls `activeTcpSocket` before `TcpStreamSocket.connect()` has
 *    assigned its internal FD, so an abort landing inside the connect+TLS chain otherwise leaves a
 *    live, unreachable socket - one leaked FD and one live RTSP session per aborted attempt, on the
 *    reconnect hot path.
 * 3. `RtspClient`'s default `scope` must carry a `CoroutineExceptionHandler` (defect D-1 class). The
 *    scope is a bare `SupervisorJob`, which never handles a child's failure, so any throwable raised
 *    outside a local try - canonically `UdpStreamSocket.connect()` in `sendingLoop`'s setup section,
 *    which sits above that function's only `try` - reaches the thread's default uncaught handler and
 *    kills the process, taking the cached MediaProjection consent with it.
 * 4. `destroyService()` must also tear the TRANSPORT down when the `Destroy` join times out, for the same
 *    reason as invariant 1: the queued `Destroy` - and with it `stopStream`, the only other site that
 *    stops the client and the server - is dropped, so the TLS socket, the four UDP sockets, the ktor
 *    selector and `keepAliveLoop`'s 5 s probe would outlive the HandlerThread that `quit()` kills.
 * 5. That emergency path runs on the MAIN thread while RTSP-HT may still be alive, so it must stay
 *    non-blocking and must not touch `RtspClientController`'s state: the client goes through the
 *    transport-only `abortTransportNow()` (never `stop()`, which drives the reducer and writes
 *    `status`/`generation`/`reconnectAttempt` against `ReconnectController`'s documented
 *    HandlerThread-confinement invariant), and everything that can block - the server teardown, the
 *    projection - runs on `Dispatchers.IO` behind a bounded wait, because uncancellable work on the main
 *    thread in `Service.onDestroy` is an ANR.
 * 6. `apply`'s `GiveUp` arm must read `lastReconnectError` into a local **before** `stopStream(`, and
 *    must end on a non-null error. `stopStream` runs `clientController.stop()`, which resets
 *    `reconnectAttempt`/`lastReconnectError` for idle hygiene, so a read placed after it is always
 *    `null` and the PERMANENT give-up loses the episode's SPECIFIC reason - not the fact of the
 *    give-up. Where a `ClientError` goes: it is RENDERED by the `ClientMode` ERROR status line
 *    (`ClientMode.kt:34-39`), which falls back to the generic `rtsp_connection_error` text without this
 *    capture; it reaches neither the ErrorCard (`RtspMainScreenUI.kt:134-139` admits only `UnknownError`,
 *    the two permission errors and the startup-policy ones) nor the error notification (the
 *    `takeUnless { it is RtspError.ClientError ... }` in `processEvent`'s `finally`); the start gates
 *    `isBusy`/`errorBlocks` and `blockedByError` exclude it, and since 2026-09-20 so does the
 *    `RtspStreamState` mapping (`RtspStreamingModule.mapStreamState`, gated by
 *    `RtspStreamStateMappingTest`) - which is what lets the floating button's auto-start route restart
 *    the stream after a give-up. `RtspMainScreenUI`'s `LaunchedEffect(state.error)` still fires and
 *    scrolls to item 0, harmlessly. This regressed once (the reset landed after the arm was written) and
 *    the WebRTC twin regressed the same way in spec (ruling C10), so both modules now carry this fence.
 * 7. A USB grabber session has no MediaProjection, so `projectionCoordinator.stop()` ends nothing there:
 *    the device must be closed explicitly by `stopStream` (which also covers a start still inside
 *    `UsbGrabberSource.open()`) and by `destroyService()`'s dropped-Destroy path - on `Dispatchers.IO`
 *    with the rest of the emergency teardown, off the main thread that runs Service.onDestroy.
 * 8. `EglRenderer`'s per-frame latch (the USB grabber path) must be inert once `stop()` began. The grabber lets go
 *    of the encoder's input surface asynchronously, so frames keep arriving for a moment, and the frame-available
 *    callbacks they queued run after the GL release: the SurfaceTexture posts them through a Handler of its own,
 *    which `removeCallbacksAndMessages` cannot reach, and `quitSafely()` still delivers them. On a Cat S62 Pro
 *    (Android 11) such a callback hit `eglMakeCurrent` on the terminated display (0x3008), and the stopped stream
 *    ended in an error notification. So: `stop()` marks the renderer stopped before it releases anything, the
 *    listener is cleared before the GL release, the latch checks the mark before any EGL call, and a failure seen
 *    after the mark never reaches `onError`.
 */
class RtspTeardownContractTest {

    private fun readModuleSource(relativePath: String): String {
        // Gradle runs unit tests with the module directory as the working directory; the fallbacks
        // cover a run from the repository root or from a nested build directory.
        val candidates = listOf(
            File(relativePath),
            File("rtsp/$relativePath"),
            File("../rtsp/$relativePath"),
            File("../../rtsp/$relativePath")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: fail("cannot locate $relativePath from ${File("").absolutePath}; tried ${candidates.map { it.path }}")
        return file.readText()
    }

    @Test
    fun destroyServiceReleasesTheSessionLocks() {
        val source = readModuleSource("src/main/java/info/dvkr/screenstream/rtsp/internal/RtspStreamingService.kt")
        val body = source.substringAfter("suspend fun destroyService()", missingDelimiterValue = "")
            .substringBefore("\n    private ", missingDelimiterValue = "")
        assertTrue(body.isNotBlank(), "destroyService() not found in RtspStreamingService.kt")
        assertTrue(
            body.contains("sessionLocks.release("),
            "destroyService() must release the session locks: a timed-out destroyJob.join() drops the " +
                    "queued Destroy, so stopStream's release is not reachable on that path. Body was:\n$body"
        )
    }

    /**
     * Drops `//` comment tails so an assertion cannot be satisfied (or broken) by prose that merely names
     * the call. Not literal-string aware - only use it on slices with no `//` inside a string literal.
     */
    private fun codeOnly(body: String): String = body.lineSequence().joinToString("\n") { it.substringBefore("//") }

    private fun destroyServiceBody(): String {
        val source = readModuleSource("src/main/java/info/dvkr/screenstream/rtsp/internal/RtspStreamingService.kt")
        val body = source.substringAfter("suspend fun destroyService()", missingDelimiterValue = "")
            .substringBefore("\n    private ", missingDelimiterValue = "")
        assertTrue(body.isNotBlank(), "destroyService() not found in RtspStreamingService.kt")
        return body
    }

    @Test
    fun destroyServiceStopsTheTransportWhenTheJoinTimesOut() {
        val body = codeOnly(destroyServiceBody())
        assertTrue(
            body.contains("clientController?.abortTransportNow()"),
            "destroyService() must stop the RTSP client on the dropped-Destroy path: otherwise the TLS socket, " +
                    "the four UDP sockets, the selector and keepAliveLoop outlive the quit() HandlerThread. Body was:\n$body"
        )
        assertTrue(
            body.contains("projectionCoordinator.stop()"),
            "destroyService() must stop the MediaProjection on the dropped-Destroy path: it is the frame source, " +
                    "and stopStream is the only other site that stops it. Body was:\n$body"
        )
    }

    @Test
    fun destroyServiceEmergencyPathNeitherBlocksNorDrivesTheReducer() {
        val body = codeOnly(destroyServiceBody())
        assertTrue(
            !body.contains("clientController?.stop()"),
            "the dropped-Destroy path runs on the MAIN thread while RTSP-HT may still be alive, so it must use " +
                    "the transport-only abortTransportNow() instead of stop(), which drives the reducer and writes " +
                    "status/generation/reconnectAttempt. Body was:\n$body"
        )
        val projectionStop = body.indexOf("projectionCoordinator.stop()")
        val ioDispatch = body.indexOf("Dispatchers.IO")
        assertTrue(
            ioDispatch in 0 until projectionStop,
            "the blocking half of the emergency teardown (server + projection) must run on Dispatchers.IO: " +
                    "uncancellable work on the main thread in Service.onDestroy is an ANR. Body was:\n$body"
        )
        assertTrue(
            body.contains("withTimeoutOrNull(1500.milliseconds) { teardownJob.join() }"),
            "the wait on that job must be bounded, so a hung server teardown cannot hold up stopSelf()/quit(). " +
                    "Body was:\n$body"
        )
        assertTrue(
            body.contains("RtspSettings.Values.Mode.SERVER"),
            "the server teardown must be skipped unless SERVER mode is actually active. Body was:\n$body"
        )

        val source = readModuleSource("src/main/java/info/dvkr/screenstream/rtsp/internal/RtspStreamingService.kt")
        val abort = codeOnly(
            source.substringAfter("fun abortTransportNow()", missingDelimiterValue = "")
                .substringBefore("\n        }", missingDelimiterValue = "")
        )
        assertTrue(abort.isNotBlank(), "abortTransportNow() not found in RtspStreamingService.kt")
        listOf("reconnect.reduce", "apply(", "status =", "generation++", "reconnectAttempt =").forEach { forbidden ->
            assertTrue(
                !abort.contains(forbidden),
                "abortTransportNow() is called from the main thread, so it must not touch `$forbidden`: " +
                        "ReconnectController and the controller's counters are RTSP-HT-confined. Body was:\n$abort"
            )
        }
    }

    @Test
    fun theUsbGrabberIsClosedOnTheStopAndTheEmergencyPaths() {
        val body = codeOnly(destroyServiceBody())
        val grabberClose = body.indexOf("usbGrabber?.close()")
        assertTrue(
            grabberClose >= 0,
            "destroyService() must close the USB grabber on the dropped-Destroy path: no MediaProjection stands " +
                    "behind a grabber session, so projectionCoordinator.stop() leaves the device streaming. Body was:\n$body"
        )
        val ioDispatch = body.indexOf("Dispatchers.IO")
        assertTrue(
            ioDispatch in 0 until grabberClose,
            "the grabber close belongs to the Dispatchers.IO half of the emergency teardown, off the main " +
                    "thread that runs Service.onDestroy. Body was:\n$body"
        )

        val source = readModuleSource("src/main/java/info/dvkr/screenstream/rtsp/internal/RtspStreamingService.kt")
        val stopStream = codeOnly(
            source.substringAfter("private suspend fun stopStream(", missingDelimiterValue = "")
                .substringBefore("\n    }", missingDelimiterValue = "")
        )
        assertTrue(stopStream.isNotBlank(), "stopStream() not found in RtspStreamingService.kt")
        assertTrue(
            stopStream.contains("usbGrabber?.close()") && stopStream.contains("usbGrabberOpenJob?.let"),
            "stopStream() must cancel a grabber open still in flight and close the device itself: a start that " +
                    "has not reached ActiveCapture yet has no session whose stop() would release it. Body was:\n$stopStream"
        )
    }

    @Test
    fun theEglRendererLatchIsInertOnceStopBegan() {
        val source = readModuleSource("src/main/java/info/dvkr/screenstream/rtsp/internal/video/EglRenderer.kt")
        fun body(start: String): String = codeOnly(
            source.substringAfter(start, missingDelimiterValue = "").substringBefore("\n    }", missingDelimiterValue = "")
        ).also { assertTrue(it.isNotBlank(), "`$start` not found in EglRenderer.kt") }

        val stop = body("    fun stop() {")
        val mark = stop.indexOf("stopped.set(true)")
        assertTrue(mark >= 0, "stop() must mark the renderer stopped. Body was:\n$stop")
        listOf("handler.post", "stopOnHandlerThread()").forEach { release ->
            assertTrue(
                mark < stop.indexOf(release),
                "stop() must mark the renderer stopped before `$release`: callbacks already queued run after the " +
                        "release and must find the mark. Body was:\n$stop"
            )
        }

        val stopOnHandlerThread = body("private fun stopOnHandlerThread() {")
        val clearListener = stopOnHandlerThread.indexOf("setOnFrameAvailableListener(null)")
        assertTrue(
            clearListener >= 0 && clearListener < stopOnHandlerThread.indexOf("releaseGL("),
            "stopOnHandlerThread() must clear the frame-available listener before the GL release. Body was:\n$stopOnHandlerThread"
        )

        val latch = body("private fun latchFrame() {")
        val latchCheck = latch.indexOf("stopped.get()")
        assertTrue(
            latchCheck >= 0 && latchCheck < latch.indexOf("eglMakeCurrent"),
            "latchFrame() must return on a stopped renderer before it touches EGL: a callback queued before the stop " +
                    "otherwise calls eglMakeCurrent on a terminated display (0x3008). Body was:\n$latch"
        )

        val runSafely = body("private inline fun runSafely(")
        val reportCheck = runSafely.indexOf("stopped.get()")
        assertTrue(
            reportCheck >= 0 && reportCheck < runSafely.indexOf("onError("),
            "runSafely() must not report a failure seen after the stop began: it raced the release and is no error " +
                    "of the stream. Body was:\n$runSafely"
        )
    }

    @Test
    fun connectClosesItsOwnSocketReferenceInTheFinally() {
        val source = readModuleSource("src/main/java/info/dvkr/screenstream/rtsp/internal/rtsp/client/RtspClient.kt")
        val body = source.substringAfter("internal fun connect()", missingDelimiterValue = "")
            .substringBefore("\n    @AnyThread", missingDelimiterValue = "")
        assertTrue(body.isNotBlank(), "connect() not found in RtspClient.kt")
        assertTrue(
            body.contains("var ownedSocket: TcpStreamSocket? = null") && body.contains("ownedSocket = it"),
            "connect() must keep its own reference to the TcpStreamSocket it creates"
        )
        val cleanup = body.substringAfter("finally {", missingDelimiterValue = "")
        assertTrue(
            cleanup.contains("ownedSocket?.closeNow()"),
            "connect()'s finally must closeNow() its own socket reference as well as activeTcpSocket: " +
                    "stop(graceful = false) nulls the atomic before TcpStreamSocket has its FD"
        )
    }

    @Test
    fun clientScopeInstallsACoroutineExceptionHandler() {
        val source = readModuleSource("src/main/java/info/dvkr/screenstream/rtsp/internal/rtsp/client/RtspClient.kt")
        val header = source.substringAfter("internal class RtspClient(", missingDelimiterValue = "")
            .substringBefore("\n) {", missingDelimiterValue = "")
        assertTrue(header.isNotBlank(), "RtspClient primary constructor not found in RtspClient.kt")
        val scopeDefault = header.substringAfter("private val scope: CoroutineScope =", missingDelimiterValue = "")
            .substringBefore("private val onEvent", missingDelimiterValue = "")
        assertTrue(scopeDefault.isNotBlank(), "the `scope` constructor parameter must keep a default. Header was:\n$header")
        assertTrue(
            scopeDefault.contains("CoroutineExceptionHandler"),
            "RtspClient's default scope must install a CoroutineExceptionHandler (defect D-1 class): a bare " +
                    "SupervisorJob does not handle a child's failure, so sendingLoop's pre-try UdpStreamSocket." +
                    "connect() reaches the thread's default uncaught handler and kills the process. Default was:\n$scopeDefault"
        )
    }

    @Test
    fun giveUpCapturesTheEpisodeErrorBeforeTearingTheStreamDown() {
        val source = readModuleSource("src/main/java/info/dvkr/screenstream/rtsp/internal/RtspStreamingService.kt")
        val arm = codeOnly(
            source.substringAfter("is ReconnectEffect.GiveUp ->", missingDelimiterValue = "")
                .substringBefore("\n        suspend fun onTimer(", missingDelimiterValue = "")
        )
        assertTrue(arm.isNotBlank(), "the GiveUp arm was not found in RtspStreamingService.kt")

        val capture = arm.indexOf("lastReconnectError")
        val teardown = arm.indexOf("stopStream(")
        assertTrue(capture >= 0, "the GiveUp arm must source its terminal error from lastReconnectError. Arm was:\n$arm")
        assertTrue(teardown >= 0, "the GiveUp arm must tear the stream down with stopStream(. Arm was:\n$arm")
        assertTrue(
            capture < teardown,
            "the GiveUp arm must read lastReconnectError into a local BEFORE stopStream(: stopStream runs " +
                    "clientController.stop(), which resets lastReconnectError, so a later read is always null and " +
                    "the permanent give-up loses the episode's reason - the ClientMode ERROR status line then " +
                    "shows the generic rtsp_connection_error text. Arm was:\n$arm"
        )
        assertTrue(
            arm.indexOf("lastReconnectError", teardown) < 0,
            "the GiveUp arm must not read lastReconnectError again after stopStream(: that read sees the reset " +
                    "value. Use the local captured above. Arm was:\n$arm"
        )
        assertTrue(
            arm.contains("status = RtspClientStatus.ERROR"),
            "the GiveUp arm must leave the client in ERROR: stop() sets IDLE on its way out. Arm was:\n$arm"
        )
        assertTrue(
            arm.contains("RtspError.ClientError.Failed(effect.reason)"),
            "the GiveUp arm must keep a non-null fallback error (the WebRTC twin's " +
                    "ConnectionFailed(effect.reason) shape), so status = ERROR can never be left with a null " +
                    "error and the generic rtsp_connection_error text. Defensive totality, not a reachable " +
                    "path: GiveUp follows only TransportFailed(PERMANENT), RtspFailureClassifier.classify " +
                    "never returns PERMANENT (a bare OnDisconnect is TRANSIENT), and of the two PERMANENT " +
                    "inputs startReconnectAttempt raises, localNetworkPermission sets currentError first and " +
                    "noUrl is unreachable (startedRtspUrl is never cleared). Arm was:\n$arm"
        )

        // The reset the ordering guards against: if it ever leaves stop(), this fence stops describing a
        // live hazard and the comment above the arm has to be revisited with it.
        val stopBody = codeOnly(
            source.substringAfter("suspend fun stop() {", missingDelimiterValue = "")
                .substringBefore("\n        }", missingDelimiterValue = "")
        )
        assertTrue(
            stopBody.contains("lastReconnectError = null"),
            "stop() is expected to clear lastReconnectError (idle hygiene); if that moved to startClient(), " +
                    "update this fence and the GiveUp arm's comment together. Body was:\n$stopBody"
        )
    }
}
