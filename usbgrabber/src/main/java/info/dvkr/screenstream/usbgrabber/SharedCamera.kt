package info.dvkr.screenstream.usbgrabber

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// Pure code, no Android and no UVCAndroid types, so it runs in plain JVM unit tests.

/**
 * Opens the camera for [SharedCamera]. Throws [UsbGrabberException] when it cannot. The callback it gets reports
 * the camera lost once it opened (it may fire before the open returns). A cancelled open must leave nothing open.
 */
internal typealias CameraOpener<S> = suspend (onLost: (UsbGrabberError) -> Unit) -> SharedCamera.Opened<S>

/**
 * The one grabber camera of the process, shared by every [UsbGrabberSource]: a stream and the on-screen preview
 * use the grabber at the same time, and neither opening nor closing one of them disturbs the other.
 *
 * Every [UsbGrabberSource.open] is one [Member]. The first member opens the camera; members that join while it
 * opens wait for that same open, and members that join an open camera get it at once - with the format it
 * negotiated for whoever opened it. A member that leaves takes only its own surfaces with it: the camera is
 * closed when the last member leaves, and an open that every waiter left is cancelled. A camera lost after it
 * opened reaches every member, once each, and is closed.
 *
 * Thread-safe; every method may be called from any thread. The [Camera] calls are made under the lock, so they
 * reach the camera in the order the members made them: a [Camera] only queues work, it never blocks and never
 * calls back into this class synchronously. The members' onLost callbacks run outside the lock.
 *
 * [S] is the surface type: android.view.Surface in the app, anything in tests.
 */
internal class SharedCamera<S : Any>(
    private val scope: CoroutineScope,
    private val notice: (String) -> Unit = {}
) {

    internal interface Camera<S> {
        fun attachSurface(surface: S)
        fun detachSurface(surface: S)

        /** Idempotent. */
        fun close()
    }

    /** What an open delivers: the running camera and what it really negotiated. */
    internal class Opened<S>(val camera: Camera<S>, val format: UsbGrabberFormat)

    /** One user of the camera. Single use: it joins once and, once gone, stays gone. */
    internal inner class Member(internal val onLost: (UsbGrabberError) -> Unit) {
        /** The format once the member uses an open camera; an exception when it never will. */
        internal val result: CompletableDeferred<UsbGrabberFormat> = CompletableDeferred()

        // All guarded by lock.
        internal var waitingOn: Opening? = null
        internal var camera: Running? = null
        internal var gone: Boolean = false
        internal val surfaces: MutableSet<S> = LinkedHashSet()
    }

    /** An open in progress, shared by every member waiting for it. */
    internal inner class Opening(internal val preferred: UsbGrabberResolution?) {
        // All guarded by lock.
        internal val waiters: MutableSet<Member> = LinkedHashSet()
        internal var job: Job? = null
        internal var lostWhileOpening: UsbGrabberError? = null
    }

    /** The open camera and who uses it. */
    internal inner class Running(internal val opening: Opening, internal val opened: Opened<S>) {
        internal val members: MutableSet<Member> = LinkedHashSet() // Guarded by lock
    }

    private val lock = Any()
    private var opening: Opening? = null // Guarded by lock
    private var running: Running? = null // Guarded by lock

    internal fun newMember(onLost: (UsbGrabberError) -> Unit): Member = Member(onLost)

    /**
     * Makes [member] a user of the camera: of the open one at once, else of the open in progress, else of a new
     * open made by [opener] with [preferred] in mind. The outcome arrives in [Member.result] - see [await]. A
     * [preferred] size other than the one the camera was or is being opened with is ignored: the camera stays
     * as it is while anyone else uses it.
     */
    internal fun join(member: Member, preferred: UsbGrabberResolution?, opener: CameraOpener<S>) {
        val started = synchronized(lock) {
            if (member.gone || member.camera != null || member.waitingOn != null) return

            running?.let { current ->
                current.members += member
                member.camera = current
                if (preferred != current.opening.preferred) {
                    notice("Joined the open camera ${current.opened.format}. Preferred ${preferred ?: "auto"} ignored")
                }
                member.result.complete(current.opened.format)
                return
            }

            opening?.let { inProgress ->
                inProgress.waiters += member
                member.waitingOn = inProgress
                if (preferred != inProgress.preferred) {
                    notice("Joined the open in progress (${inProgress.preferred ?: "auto"}). Preferred ${preferred ?: "auto"} ignored")
                }
                return
            }

            Opening(preferred).also { newOpening ->
                newOpening.waiters += member
                member.waitingOn = newOpening
                // Lazy, so the job is in place before anything can cancel it, and it starts outside the lock.
                newOpening.job = scope.launch(start = CoroutineStart.LAZY) { runOpening(newOpening, opener) }
                opening = newOpening
            }
        }
        started.job?.start()
    }

    /** The format of the camera [member] joined. Throws when it cannot be used; a cancelled wait leaves. */
    internal suspend fun await(member: Member): UsbGrabberFormat =
        try {
            member.result.await()
        } catch (cause: CancellationException) {
            leave(member)
            throw cause
        }

    /** Renders into [surface] from now on, when [member] uses the open camera. False (and nothing done) otherwise. */
    internal fun attach(member: Member, surface: S): Boolean {
        synchronized(lock) {
            val current = member.camera ?: return false
            member.surfaces += surface
            current.opened.camera.attachSurface(surface)
        }
        return true
    }

    internal fun detach(member: Member, surface: S) {
        synchronized(lock) {
            val current = member.camera ?: return
            if (member.surfaces.remove(surface)) current.opened.camera.detachSurface(surface)
        }
    }

    /**
     * Ends [member]'s use: detaches its surfaces, closes the camera when nobody else uses it, cancels the open
     * when nobody else waits for it, and ends a wait in [await] with OPEN_FAILED. Idempotent.
     */
    internal fun leave(member: Member) {
        val toCancel = synchronized(lock) {
            if (member.gone) return
            member.gone = true

            val waitedOn = member.waitingOn?.let { inProgress ->
                member.waitingOn = null
                inProgress.waiters -= member
                if (inProgress.waiters.isEmpty() && opening === inProgress) {
                    opening = null
                    inProgress.job
                } else {
                    null
                }
            }

            member.camera?.let { current ->
                member.camera = null
                current.members -= member
                member.surfaces.forEach { surface -> runCatching { current.opened.camera.detachSurface(surface) } }
                if (current.members.isEmpty() && running === current) {
                    running = null
                    runCatching { current.opened.camera.close() }
                }
            }
            member.surfaces.clear()
            waitedOn
        }
        member.result.completeExceptionally(UsbGrabberException(UsbGrabberError.OPEN_FAILED, "Closed while opening"))
        // The opener cleans up after itself; one that finished anyway is closed in finishOpening.
        toCancel?.cancel()
    }

    private suspend fun runOpening(inProgress: Opening, opener: CameraOpener<S>) {
        val outcome = try {
            Result.success(opener { error -> onCameraLost(inProgress, error) })
        } catch (cause: CancellationException) {
            // Every waiter left. Anything else that surfaces as a cancellation (a timeout leaking out of the
            // opener) is a plain failure that the waiters must hear about.
            if (currentCoroutineContext().isActive.not()) throw cause
            Result.failure(UsbGrabberException(UsbGrabberError.OPEN_FAILED, cause.message))
        } catch (cause: Throwable) {
            Result.failure(cause)
        }
        finishOpening(inProgress, outcome)
    }

    private fun finishOpening(inProgress: Opening, outcome: Result<Opened<S>>) {
        val opened = outcome.getOrNull()
        val (waiters, failure) = synchronized(lock) {
            if (opening !== inProgress) {
                // Every waiter left after the opener could no longer notice.
                opened?.let { runCatching { it.camera.close() } }
                return
            }
            opening = null
            val waiters = inProgress.waiters.toList()
            inProgress.waiters.clear()
            waiters.forEach { it.waitingOn = null }

            val lost = inProgress.lostWhileOpening
            val failure = when {
                opened == null -> outcome.exceptionOrNull() ?: UsbGrabberException(UsbGrabberError.OPEN_FAILED)
                lost != null -> UsbGrabberException(lost, "Lost while opening")
                else -> null
            }
            if (failure != null) {
                opened?.let { runCatching { it.camera.close() } }
                waiters.forEach { it.gone = true }
            } else {
                val current = Running(inProgress, opened!!)
                running = current
                current.members += waiters
                waiters.forEach { it.camera = current }
            }
            waiters to failure
        }
        waiters.forEach { waiter ->
            if (failure != null) waiter.result.completeExceptionally(failure) else waiter.result.complete(opened!!.format)
        }
    }

    private fun onCameraLost(inProgress: Opening, error: UsbGrabberError) {
        val lostMembers = synchronized(lock) {
            val current = running
            if (current != null && current.opening === inProgress) {
                running = null
                runCatching { current.opened.camera.close() }
                current.members.toList().also { members ->
                    members.forEach { member ->
                        member.gone = true
                        member.camera = null
                        member.surfaces.clear()
                    }
                    current.members.clear()
                }
            } else {
                // Lost before the open was handed over: finishOpening turns it into a failed open.
                if (opening === inProgress && inProgress.lostWhileOpening == null) inProgress.lostWhileOpening = error
                emptyList()
            }
        }
        lostMembers.forEach { member -> runCatching { member.onLost.invoke(error) } }
    }
}
