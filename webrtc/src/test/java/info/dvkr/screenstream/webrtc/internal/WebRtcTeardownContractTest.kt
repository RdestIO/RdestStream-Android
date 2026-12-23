package info.dvkr.screenstream.webrtc.internal

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fences for the three teardown/reconnect invariants of this module that have no JVM seam
 * at all: `WebRtcStreamingService` needs an Android `Service` + `ConnectivityManager` + a live
 * HandlerThread to instantiate, and reducer rule 3 never reads a clock, so no `:common` JVM test
 * reaches them either. The twin of this file is
 * `rtsp/src/test/java/info/dvkr/screenstream/rtsp/internal/RtspTeardownContractTest.kt`, added in
 * Phase 2 after the same two invariants had been carried unimplemented through several reviews.
 *
 * **Inherited limitation (same as the RTSP twin): this pins source spelling, not behaviour.** Renaming
 * a helper or reformatting the `when` arm will fail these tests without anything being broken, and a
 * behavioural regression that keeps the spelling will pass them. They exist because a source check that
 * fails loudly is worth more here than no automated gate at all.
 *
 * 1. `destroyService()` must release the session locks itself. `stopStream` is the only other release
 *    site, and a timed-out `destroyJob.join()` leaves the queued `Destroy` to be dropped by
 *    `handler.removeCallbacksAndMessages(null)`, so `stopStream` may never run; `StreamSessionLocks`
 *    unlocks only when the last holder is gone, so the partial wake lock `RdestStream:session` would
 *    then stay held for the rest of the process lifetime.
 * 2. Spec rule 10(b): inside `apply`'s `AbortTransport` arm the delayed `ReconnectAbortDone(token)` copy
 *    must be queued **before** `old?.stop()`, i.e. ahead of anything that can throw. It is the watchdog
 *    that moves the state machine when the synchronous `AbortCompleted` feed below it never runs;
 *    queueing it after the stop would cost the full `watchdogDelayMs` of standstill, or strand the
 *    machine in `Reconnecting(abortDone = false)` with no timer at all.
 * 3. `CancelScheduled` must clear `RECONNECT_TIMER` and **only** that `what`. Wiping `RECONNECT_ABORT`
 *    there would delete the queued watchdog copy of invariant 2 — the single most load-bearing detail of
 *    rule 10(b), and the reason the two reconnect messages have separate `what`s.
 * 4. No `MediaProjection.Callback` path in `WebRtcProjectionManager` may WAIT for its `lock`. The callback
 *    is registered on the capturer's `SurfaceTextureHelper` handler, and `start()`/`stop()` hold the lock
 *    across `ThreadUtils.invokeAtFrontUninterruptibly` on exactly that thread, so a blocking acquire is a
 *    two-lock deadlock that freezes WEBRTC-HT for the life of the process (an ANR when the teardown came
 *    from `destroyService()` on the main thread). Because those paths run lock-free, the `stopped` flag
 *    they write must be an `AtomicBoolean` they can only ever SET, cleared in exactly one place and
 *    before the callback is registered - a plain `@Volatile` boolean let `start()`'s tail overwrite a
 *    stop that was reported mid-startup.
 * 5. `destroyService()` must tear the transport down on the dropped-`Destroy` path. The queued `Destroy`
 *    is purged when the join times out, and `stopStream` is the only other site that stops the publisher,
 *    so `webRtcProjection.destroy()` would otherwise dispose the `PeerConnectionFactory` underneath a live
 *    `PeerConnection` - a native use-after-free, not a catchable Kotlin exception.
 * 6. `apply`'s `GiveUp` arm must read `lastReconnectCause` into a local **before** `stopStream(`.
 *    `stopStream` sets `lastReconnectCause = null`, so a read placed after it is always `null` and the
 *    PERMANENT give-up loses the real cause (ruling C10). The RTSP twin regressed on exactly this
 *    ordering in code - its `stop()` clears `lastReconnectError` - so both modules carry this fence.
 * 7. USB grabber loss is lock-free and queued. `UsbGrabberSource`'s `onLost` may run on any thread, even
 *    from inside `close()`/`detachSurface()` while WEBRTC-HT holds the projection lock, so the callback
 *    only posts `UsbGrabberLost`; the HT tears down, and only for the source that is still current.
 * 8. `UsbGrabberCapturer` releases in this order: stop listening, detach the Surface, close the source,
 *    release the Surface, dispose the helper - on the caller's thread, not inside an
 *    `invokeAtFrontUninterruptibly` block: nothing there needs the helper thread (stopListening/dispose hop
 *    to it themselves), and `detachSurface()`/`close()` only post to the main thread, so the order is the
 *    order of the requests - the library applies them later and tolerates a surface already released.
 * 9. The grabber start never touches the MediaProjection machinery (consent, cached Intent, coordinator,
 *    componentCallbacks, the `stopped` flag) and builds a non-screencast VideoSource, and every grabber
 *    left over is closed by `stopStream` and by `destroyService` - after the projection, so a running
 *    capture keeps the order of invariant 8.
 */
class WebRtcTeardownContractTest {

    private companion object {
        private const val SERVICE = "src/main/java/info/dvkr/screenstream/webrtc/internal/WebRtcStreamingService.kt"
        private const val PROJECTION = "src/main/java/info/dvkr/screenstream/webrtc/internal/WebRtcProjectionManager.kt"
        private const val GRABBER_CAPTURER = "src/main/java/info/dvkr/screenstream/webrtc/internal/UsbGrabberCapturer.kt"
    }

    private fun readModuleSource(relativePath: String): String {
        // Gradle runs unit tests with the module directory as the working directory; the fallbacks
        // cover a run from the repository root or from a nested build directory.
        val candidates = listOf(
            File(relativePath),
            File("webrtc/$relativePath"),
            File("../webrtc/$relativePath"),
            File("../../webrtc/$relativePath")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: fail("cannot locate $relativePath from ${File("").absolutePath}; tried ${candidates.map { it.path }}")
        return file.readText()
    }

    private fun slice(source: String, from: String, to: String): String {
        val after = source.substringAfter(from, missingDelimiterValue = "")
        assertTrue(after.isNotBlank(), "\"$from\" not found in the sliced source")
        val body = after.substringBefore(to, missingDelimiterValue = "")
        assertTrue(body.isNotBlank(), "\"$to\" not found after \"$from\" in the sliced source")
        return body
    }

    @Test
    fun destroyServiceReleasesTheSessionLocks() {
        val body = slice(readModuleSource(SERVICE), "suspend fun destroyService()", "\n    private ")
        assertTrue(
            body.contains("sessionLocks.release("),
            "destroyService() must release the session locks: a timed-out destroyJob.join() lets the " +
                    "queued Destroy be purged, so stopStream's release is not reachable on that path. Body was:\n$body"
        )
    }

    @Test
    fun abortTransportQueuesTheWatchdogCopyBeforeStoppingTheOldPublisher() {
        val arm = slice(
            readModuleSource(SERVICE),
            "is ReconnectEffect.AbortTransport ->",
            "is ReconnectEffect.Schedule ->"
        )
        val watchdog = arm.indexOf("sendEvent(InternalEvent.ReconnectAbortDone(")
        val stop = arm.indexOf("old?.stop()")
        assertTrue(watchdog >= 0, "AbortTransport must queue the delayed ReconnectAbortDone copy (rule 10(b)). Arm was:\n$arm")
        assertTrue(stop >= 0, "AbortTransport must stop the old publisher. Arm was:\n$arm")
        assertTrue(
            watchdog < stop,
            "the delayed ReconnectAbortDone(token) copy must be queued BEFORE old?.stop(), which can throw: " +
                    "it is the only thing that moves the reducer if the synchronous AbortCompleted feed never runs. Arm was:\n$arm"
        )
        assertTrue(
            arm.contains("timeout = effect.watchdogDelayMs"),
            "the watchdog copy must use AbortTransport.watchdogDelayMs, not a hand-rolled delay. Arm was:\n$arm"
        )
        assertTrue(
            arm.contains("ReconnectInput.AbortCompleted(effect.token)"),
            "AbortTransport must also feed AbortCompleted synchronously (rule 10(a)'s WebRTC form). Arm was:\n$arm"
        )
    }

    @Test
    fun mediaProjectionCallbacksNeverBlockOnTheProjectionLock() {
        val source = readModuleSource(PROJECTION)
        val callback = slice(source, "object : MediaProjection.Callback() {", "onCaptureFatal = { cause ->")
        assertTrue(
            !callback.contains("synchronized(lock)"),
            "the MediaProjection.Callback body runs on the capturer's SurfaceTextureHelper thread, which " +
                    "start()/stop() block on inside invokeAtFrontUninterruptibly: it must never acquire `lock`. " +
                    "Callback was:\n$callback"
        )
        val fatal = slice(source, "onCaptureFatal = { cause ->", "\n        )")
        assertTrue(
            !fatal.contains("synchronized(lock)"),
            "onCaptureFatal is raised from inside ScreenCapturerAndroid's invokeAtFrontUninterruptibly block " +
                    "(the SurfaceTextureHelper thread) while the initiating thread holds `lock`. Lambda was:\n$fatal"
        )
        val resize = slice(source, "internal fun changeCaptureFormat(", "\n    internal fun stop()")
        assertTrue(
            resize.contains("lock.tryLock()") && !resize.contains("synchronized(lock)") && !resize.contains("lock.withLock"),
            "changeCaptureFormat is reached from onCapturedContentResize on the SurfaceTextureHelper thread, so it " +
                    "must tryLock() and drop the resize instead of waiting. Body was:\n$resize"
        )
        assertTrue(
            source.contains("private val stopped = AtomicBoolean(true)") &&
                    source.contains("stopped.compareAndSet(false, true)"),
            "the stopped flag is written lock-free from the callbacks AND from start()/stop(), so it must " +
                    "be an AtomicBoolean whose callback path is a compareAndSet towards `stopped`: a plain " +
                    "@Volatile boolean lost the update when start()'s tail cleared a stop reported mid-startup"
        )
        val startBody = codeOnly(slice(source, "internal fun start(", "\n    /**"))
        assertTrue(
            startBody.indexOf("stopped.set(false)") in 0 until startBody.indexOf("startCapture("),
            "the ONE clear of the flag must precede startCapture(), which registers the " +
                    "MediaProjection.Callback - otherwise a stop reported during startup is overwritten " +
                    "with \"running\". Body was:\n$startBody"
        )
        assertTrue(
            Regex("stopped\\.set\\(false\\)").findAll(source).count() == 1,
            "the flag must be cleared in exactly ONE place; a second clear anywhere is the lost update again"
        )
    }

    /**
     * Drops `//` comment tails so an ORDER assertion cannot be satisfied (or broken) by prose that merely
     * names the call. Not literal-string aware - only use it on slices that contain no `//` inside a
     * string literal.
     */
    private fun codeOnly(body: String): String = body.lineSequence().joinToString("\n") { it.substringBefore("//") }

    @Test
    fun destroyServiceTearsTheTransportDownWhenTheJoinTimesOut() {
        val body = codeOnly(slice(readModuleSource(SERVICE), "suspend fun destroyService()", "\n    private "))
        val stopPublisher = body.indexOf("publisher?.stop()")
        val destroyProjection = body.indexOf("webRtcProjection.destroy()")
        assertTrue(
            stopPublisher >= 0,
            "destroyService() must stop the publisher when the Destroy join times out: the queued Destroy - and " +
                    "with it stopStream, the only other site that stops it - is purged below. Body was:\n$body"
        )
        assertTrue(destroyProjection >= 0, "destroyService() must still destroy the projection. Body was:\n$body")
        assertTrue(
            stopPublisher < destroyProjection,
            "publisher?.stop() must precede webRtcProjection.destroy(): the latter disposes the " +
                    "PeerConnectionFactory, which is a native use-after-free while a PeerConnection is alive. " +
                    "Body was:\n$body"
        )
    }

    @Test
    fun cancelScheduledClearsOnlyTheReconnectTimerWhat() {
        val arm = slice(
            readModuleSource(SERVICE),
            "ReconnectEffect.CancelScheduled ->",
            "is ReconnectEffect.StartAttempt ->"
        )
        assertTrue(
            arm.contains("RECONNECT_TIMER"),
            "CancelScheduled must clear the RECONNECT_TIMER what. Arm was:\n$arm"
        )
        assertTrue(
            !arm.contains("RECONNECT_ABORT"),
            "CancelScheduled must NEVER clear RECONNECT_ABORT: that would delete the queued " +
                    "ReconnectAbortDone watchdog and strand the machine in Reconnecting(abortDone = false). Arm was:\n$arm"
        )
    }

    @Test
    fun giveUpCapturesTheEpisodeCauseBeforeTearingTheStreamDown() {
        val source = readModuleSource(SERVICE)
        val arm = codeOnly(slice(source, "is ReconnectEffect.GiveUp ->", "\n    /**"))

        val capture = arm.indexOf("lastReconnectCause")
        val teardown = arm.indexOf("stopStream(")
        assertTrue(capture >= 0, "the GiveUp arm must source its terminal error from lastReconnectCause. Arm was:\n$arm")
        assertTrue(teardown >= 0, "the GiveUp arm must tear the stream down with stopStream(. Arm was:\n$arm")
        assertTrue(
            capture < teardown,
            "the GiveUp arm must read lastReconnectCause into a local BEFORE stopStream(, which nulls it " +
                    "(ruling C10): read afterwards the permanent give-up always falls back to the generic " +
                    "ConnectionFailed(reason) and loses the real cause. Arm was:\n$arm"
        )
        assertTrue(
            arm.indexOf("lastReconnectCause", teardown) < 0,
            "the GiveUp arm must not read lastReconnectCause again after stopStream(: that read sees null. " +
                    "Use the local captured above. Arm was:\n$arm"
        )
        assertTrue(
            arm.contains("WebRtcError.ConnectionFailed(effect.reason)"),
            "the GiveUp arm must keep a non-null fallback error, so a give-up with no remembered cause still " +
                    "renders an ErrorCard. Arm was:\n$arm"
        )

        // The reset the ordering guards against. If it ever leaves stopStream(), this fence stops
        // describing a live hazard and the comment above the arm has to be revisited with it.
        val stopBody = codeOnly(slice(source, "private fun stopStream(", "\n    private fun Throwable.toWebRtcError()"))
        assertTrue(
            stopBody.contains("lastReconnectCause = null"),
            "stopStream() is expected to clear lastReconnectCause; if that moved, update this fence and the " +
                    "GiveUp arm's comment together. Body was:\n$stopBody"
        )
    }

    @Test
    fun usbGrabberLossIsQueuedLockFreeAndIdentityGated() {
        val source = readModuleSource(SERVICE)
        val onLost = slice(source, "onLost = {", "})")
        assertTrue(
            onLost.contains("sendEvent(InternalEvent.UsbGrabberLost("),
            "onLost must hand the loss to the event queue as UsbGrabberLost. Lambda was:\n$onLost"
        )
        assertTrue(
            !onLost.contains("stopStream(") && !onLost.contains("webRtcProjection") && !onLost.contains("lock"),
            "onLost runs on the grabber library's thread, possibly inside close()/detachSurface() while WEBRTC-HT " +
                    "holds the projection lock: it must not tear anything down itself. Lambda was:\n$onLost"
        )
        val arm = codeOnly(slice(source, "is InternalEvent.UsbGrabberLost ->", "\n            is "))
        val gate = arm.indexOf("event.source !== usbGrabber")
        val teardown = arm.indexOf("stopStream(")
        assertTrue(
            gate in 0 until teardown,
            "the UsbGrabberLost arm must ignore a loss from a source that is no longer current BEFORE it tears " +
                    "down, or a late onLost from a stopped session kills the next one. Arm was:\n$arm"
        )
    }

    @Test
    fun usbGrabberCapturerReleasesInOrderOnTheCallersThread() {
        val body = codeOnly(slice(readModuleSource(GRABBER_CAPTURER), "private fun release()", "\n    private fun "))
        val order = listOf(
            "surfaceTextureHelper.stopListening()",
            "source.detachSurface(",
            "source.close()",
            "captureSurface?.release()",
            "surfaceTextureHelper.dispose()"
        )
        val positions = order.map { body.indexOf(it) }
        assertTrue(positions.all { it >= 0 }, "release() must call all of $order. Body was:\n$body")
        assertTrue(
            positions.zipWithNext().all { (a, b) -> a < b },
            "release() must run $order in exactly this order. Body was:\n$body"
        )
        assertTrue(
            !body.contains("invokeAtFrontUninterruptibly"),
            "release() must run on the caller's thread: nothing in it needs the helper thread, and stopListening()/" +
                    "dispose() hop there themselves. Body was:\n$body"
        )
    }

    @Test
    fun usbGrabberStartStaysOutOfTheProjectionMachineryAndIsAlwaysClosed() {
        val service = readModuleSource(SERVICE)
        val startArm = codeOnly(slice(service, "is InternalEvent.StartStream ->", "is WebRtcEvent.CastPermissionsDenied ->"))
        val usbBranch = startArm.indexOf("VideoSourceType.USB_GRABBER")
        assertTrue(
            usbBranch >= 0 && usbBranch < startArm.indexOf("cachedIntent?.let") && usbBranch < startArm.indexOf("waitingForPermission = true"),
            "the StartStream arm must branch to the grabber BEFORE the cached-Intent and consent paths. Arm was:\n$startArm"
        )
        val start = codeOnly(slice(service, "private fun startUsbGrabber(", "\n    /**"))
        listOf("projectionCoordinator", "cachedIntent", "waitingForPermission", "registerComponentCallbacks", "MediaProjection").forEach {
            assertTrue(!start.contains(it), "the grabber start must not touch $it. Body was:\n$start")
        }

        val projection = readModuleSource(PROJECTION)
        val grabberCapture = codeOnly(slice(projection, "internal fun startUsbGrabber(", "\n    private fun publishLocalMediaStream("))
        assertTrue(
            grabberCapture.contains("createVideoSource(false)") && !grabberCapture.contains("stopped."),
            "the grabber capture must use a non-screencast VideoSource and leave the MediaProjection-only " +
                    "`stopped` flag alone. Body was:\n$grabberCapture"
        )

        val stopBody = codeOnly(slice(service, "private fun stopStream(", "\n    private fun Throwable.toWebRtcError()"))
        assertTrue(
            stopBody.indexOf("usbGrabber?.let { runCatching { it.close() } }") > stopBody.indexOf("webRtcProjection.stop()"),
            "stopStream must close a leftover grabber, after webRtcProjection.stop(). Body was:\n$stopBody"
        )
        val destroyBody = codeOnly(slice(service, "suspend fun destroyService()", "\n    private "))
        assertTrue(
            destroyBody.indexOf("usbGrabber?.close()") > destroyBody.indexOf("webRtcProjection.destroy()"),
            "destroyService must close a leftover grabber (the dropped-Destroy path never reaches stopStream), " +
                    "after webRtcProjection.destroy(). Body was:\n$destroyBody"
        )
    }
}
