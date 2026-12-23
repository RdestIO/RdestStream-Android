package info.dvkr.screenstream.usbgrabber

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SharedCameraTest {

    private val format = UsbGrabberFormat(800, 600, 60)

    private class FakeCamera : SharedCamera.Camera<String> {
        val calls = mutableListOf<String>()
        override fun attachSurface(surface: String) {
            calls += "attach:$surface"
        }

        override fun detachSurface(surface: String) {
            calls += "detach:$surface"
        }

        override fun close() {
            if ("close" !in calls) calls += "close"
        }
    }

    /** An opener the test finishes by hand. */
    private class FakeOpener {
        var opens = 0
        var cancelled = false
        var pending = CompletableDeferred<SharedCamera.Opened<String>>()
        var reportLost: ((UsbGrabberError) -> Unit)? = null

        val open: CameraOpener<String> = { onLost ->
            opens++
            reportLost = onLost
            try {
                pending.await()
            } catch (cause: CancellationException) {
                cancelled = true
                throw cause
            }
        }

        fun finish(camera: FakeCamera, format: UsbGrabberFormat) {
            pending.complete(SharedCamera.Opened(camera, format))
        }
    }

    private class Lost {
        val errors = mutableListOf<UsbGrabberError>()
        val callback: (UsbGrabberError) -> Unit = { errors += it }
    }

    // Unconfined: an open runs up to its first suspension right inside join(), and finishes right inside
    // the test's finish() - every step is deterministic, with no thread or event loop involved.
    private val notices = mutableListOf<String>()
    private val shared = SharedCamera<String>(CoroutineScope(Dispatchers.Unconfined + Job())) { notices += it }

    private fun SharedCamera<String>.Member.formatOrNull(): UsbGrabberFormat? =
        if (result.isCompleted) runCatching { runBlocking { result.await() } }.getOrNull() else null

    private fun SharedCamera<String>.Member.failure(): UsbGrabberException =
        assertFailsWith<UsbGrabberException> { runBlocking { result.await() } }

    @Test
    fun theFirstMemberOpensTheCameraAndALaterOneJoinsItAsItIs() {
        val opener = FakeOpener()
        val first = shared.newMember(Lost().callback)
        shared.join(first, null, opener.open)
        assertEquals(1, opener.opens)
        assertFalse(first.result.isCompleted)

        opener.finish(FakeCamera(), format)
        assertEquals(format, first.formatOrNull())

        // Another preferred size does not reopen the camera; it is only noted.
        val second = shared.newMember(Lost().callback)
        shared.join(second, UsbGrabberResolution(640, 480), FakeOpener().open)
        assertEquals(1, opener.opens)
        assertEquals(format, second.formatOrNull())
        assertEquals(1, notices.size)
    }

    @Test
    fun membersJoiningWhileItOpensWaitForTheSameOpen() {
        val opener = FakeOpener()
        val first = shared.newMember(Lost().callback)
        val second = shared.newMember(Lost().callback)
        shared.join(first, null, opener.open)
        shared.join(second, null, FakeOpener().open)
        assertEquals(1, opener.opens)

        opener.finish(FakeCamera(), format)
        assertEquals(format, first.formatOrNull())
        assertEquals(format, second.formatOrNull())
        assertTrue(notices.isEmpty())
    }

    @Test
    fun aLeavingMemberTakesOnlyItsOwnSurfacesAndTheLastOneClosesTheCamera() {
        val opener = FakeOpener()
        val camera = FakeCamera()
        val stream = shared.newMember(Lost().callback)
        val preview = shared.newMember(Lost().callback)
        shared.join(stream, null, opener.open)
        opener.finish(camera, format)
        shared.join(preview, null, opener.open)

        assertTrue(shared.attach(stream, "encoder"))
        assertTrue(shared.attach(preview, "screen"))
        shared.leave(preview)
        assertEquals(listOf("attach:encoder", "attach:screen", "detach:screen"), camera.calls)

        // Detaching what was never attached, or attaching after leaving, reaches nothing.
        shared.detach(stream, "screen")
        assertFalse(shared.attach(preview, "screen"))
        assertEquals(3, camera.calls.size)

        shared.leave(stream)
        assertEquals(listOf("attach:encoder", "attach:screen", "detach:screen", "detach:encoder", "close"), camera.calls)

        // Idempotent.
        shared.leave(stream)
        assertEquals(5, camera.calls.size)
    }

    @Test
    fun aDetachedSurfaceIsNotDetachedAgainOnLeave() {
        val opener = FakeOpener()
        val camera = FakeCamera()
        val member = shared.newMember(Lost().callback)
        shared.join(member, null, opener.open)
        opener.finish(camera, format)

        shared.attach(member, "encoder")
        shared.detach(member, "encoder")
        shared.leave(member)
        assertEquals(listOf("attach:encoder", "detach:encoder", "close"), camera.calls)
    }

    @Test
    fun aLostCameraReachesEveryMemberOnceAndIsClosed() {
        val opener = FakeOpener()
        val camera = FakeCamera()
        val streamLost = Lost()
        val previewLost = Lost()
        val stream = shared.newMember(streamLost.callback)
        val preview = shared.newMember(previewLost.callback)
        shared.join(stream, null, opener.open)
        shared.join(preview, null, opener.open)
        opener.finish(camera, format)
        shared.attach(preview, "screen")

        opener.reportLost!!.invoke(UsbGrabberError.DISCONNECTED)
        opener.reportLost!!.invoke(UsbGrabberError.DISCONNECTED)
        assertEquals(listOf(UsbGrabberError.DISCONNECTED), streamLost.errors)
        assertEquals(listOf(UsbGrabberError.DISCONNECTED), previewLost.errors)
        assertEquals(listOf("attach:screen", "close"), camera.calls)

        // Gone: a late leave or attach does nothing, and the next member opens a new camera.
        shared.leave(preview)
        assertFalse(shared.attach(stream, "encoder"))
        assertEquals(listOf("attach:screen", "close"), camera.calls)

        val next = FakeOpener()
        val again = shared.newMember(Lost().callback)
        shared.join(again, null, next.open)
        assertEquals(1, next.opens)
    }

    @Test
    fun aLeftMemberNeverHearsOfALoss() {
        val opener = FakeOpener()
        val streamLost = Lost()
        val previewLost = Lost()
        val stream = shared.newMember(streamLost.callback)
        val preview = shared.newMember(previewLost.callback)
        shared.join(stream, null, opener.open)
        shared.join(preview, null, opener.open)
        opener.finish(FakeCamera(), format)

        shared.leave(stream)
        opener.reportLost!!.invoke(UsbGrabberError.DISCONNECTED)
        assertTrue(streamLost.errors.isEmpty())
        assertEquals(listOf(UsbGrabberError.DISCONNECTED), previewLost.errors)
    }

    @Test
    fun aFailedOpenReachesEveryWaiterAndTheNextJoinOpensAgain() {
        val opener = FakeOpener()
        val first = shared.newMember(Lost().callback)
        val second = shared.newMember(Lost().callback)
        shared.join(first, null, opener.open)
        shared.join(second, null, opener.open)

        opener.pending.completeExceptionally(UsbGrabberException(UsbGrabberError.NO_DEVICE))
        assertEquals(UsbGrabberError.NO_DEVICE, first.failure().error)
        assertEquals(UsbGrabberError.NO_DEVICE, second.failure().error)

        val next = FakeOpener()
        shared.join(shared.newMember(Lost().callback), null, next.open)
        assertEquals(1, next.opens)
    }

    @Test
    fun anOpenEveryWaiterLeftIsCancelled() {
        val opener = FakeOpener()
        val member = shared.newMember(Lost().callback)
        shared.join(member, null, opener.open)

        shared.leave(member)
        assertTrue(opener.cancelled)
        assertEquals(UsbGrabberError.OPEN_FAILED, member.failure().error)

        val next = FakeOpener()
        shared.join(shared.newMember(Lost().callback), null, next.open)
        assertEquals(1, next.opens)
    }

    @Test
    fun aWaiterLeavingDoesNotCancelTheOpenOthersWaitFor() {
        val opener = FakeOpener()
        val camera = FakeCamera()
        val stream = shared.newMember(Lost().callback)
        val preview = shared.newMember(Lost().callback)
        shared.join(stream, null, opener.open)
        shared.join(preview, null, opener.open)

        shared.leave(stream)
        assertFalse(opener.cancelled)
        assertEquals(UsbGrabberError.OPEN_FAILED, stream.failure().error)

        opener.finish(camera, format)
        assertEquals(format, preview.formatOrNull())
        shared.leave(preview)
        assertEquals(listOf("close"), camera.calls)
    }

    @Test
    fun aCameraThatOpensAfterEveryoneLeftIsClosed() {
        val camera = FakeCamera()
        val member = shared.newMember(Lost().callback)
        // The last waiter leaves while the open is past its last suspension: the cancellation cannot stop it.
        shared.join(member, null) {
            shared.leave(member)
            SharedCamera.Opened(camera, format)
        }
        assertEquals(listOf("close"), camera.calls)
        assertFalse(shared.attach(member, "screen"))
        assertEquals(UsbGrabberError.OPEN_FAILED, member.failure().error)
    }

    @Test
    fun aCameraLostBeforeItsOpenReturnedFailsTheOpen() {
        val camera = FakeCamera()
        val memberLost = Lost()
        val member = shared.newMember(memberLost.callback)
        shared.join(member, null) { onLost ->
            onLost(UsbGrabberError.DISCONNECTED)
            SharedCamera.Opened(camera, format)
        }
        assertEquals(UsbGrabberError.DISCONNECTED, member.failure().error)
        assertTrue(memberLost.errors.isEmpty())
        assertEquals(listOf("close"), camera.calls)
    }

    @Test
    fun aCancellationLeakingOutOfTheOpenerIsAFailure() {
        val member = shared.newMember(Lost().callback)
        shared.join(member, null) { throw CancellationException("Timed out") }
        assertEquals(UsbGrabberError.OPEN_FAILED, member.failure().error)
    }

    @Test
    fun aLibrarySurpriseIsPassedOnAsIs() {
        val member = shared.newMember(Lost().callback)
        shared.join(member, null) { throw IllegalStateException("boom") }
        assertFailsWith<IllegalStateException> { runBlocking { member.result.await() } }
    }

    @Test
    fun aCancelledWaitLeaves() = runBlocking {
        val opener = FakeOpener()
        val member = shared.newMember(Lost().callback)
        shared.join(member, null, opener.open)
        val waiting = launch { shared.await(member) }
        yield()

        waiting.cancelAndJoin()
        assertTrue(opener.cancelled)
    }

    @Test
    fun aMemberIsSingleUse() {
        val opener = FakeOpener()
        val member = shared.newMember(Lost().callback)
        shared.leave(member)
        shared.join(member, null, opener.open)
        assertEquals(0, opener.opens)
        assertEquals(UsbGrabberError.OPEN_FAILED, member.failure().error)
    }
}
