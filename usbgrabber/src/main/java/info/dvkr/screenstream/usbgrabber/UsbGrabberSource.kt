package info.dvkr.screenstream.usbgrabber

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.annotation.WorkerThread
import com.elvishew.xlog.XLog
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import com.serenegiant.usb.UVCParam
import com.serenegiant.utils.UVCUtils
import info.dvkr.screenstream.common.getLog
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A UVC video grabber (CVBS -> USB, e.g. MacroSilicon MS2106 "AV TO USB2.0") as a video source, on top of
 * com.herohan:UVCAndroid. The library decodes MJPEG and renders every frame into the surfaces attached here.
 *
 * Each instance is a handle on the one camera the whole process shares ([SharedCamera]): a stream and the
 * on-screen preview hold one handle each and use the grabber at the same time. [open] joins the camera (opening it
 * when nobody has it open yet), [close] lets go of this handle's surfaces and its share, and the camera itself is
 * released when the last handle closes. So a stream that starts or stops never interrupts the preview, and a
 * preview that comes and goes never touches a running stream.
 *
 * Threading: the library delivers its state callbacks on the main thread (CameraHelper posts them there), and
 * every call into the library is made on the main thread too, so callbacks and calls never interleave (the one
 * exception is a read-only poll after release, see Session.teardown). Most of those calls only queue work on the
 * library's own thread, so attach/detach/close take effect shortly after they return. The public methods may be
 * called from any thread and never block.
 */
public class UsbGrabberSource(context: Context) {

    private val appContext: Context = context.applicationContext

    private val lock = Any()
    private var member: SharedCamera<Surface>.Member? = null // Guarded by lock

    init {
        // Idempotent. Application.onCreate does it too; without it the library falls back to reflection on ActivityThread.
        UVCUtils.init(appContext)
    }

    /**
     * Opens the first attached UVC device and starts preview, or joins the camera when another handle already has
     * it open (or is opening it). Suspends until frames can flow (10 s timeout -> OPEN_FAILED). Requests the USB
     * permission itself when missing (that dialog has its own, longer budget - see [UsbGrabberPermission.request] -
     * and the 10 s start once the permission is held). Throws UsbGrabberException. [onLost] fires at most once, on
     * any thread, when the device disappears or the camera dies after a successful open - never because of [close].
     * A [close] while this waits ends the wait with OPEN_FAILED.
     *
     * [preferredResolution] (the user's choice, null = automatic) is requested when the device offers exactly
     * that size; otherwise the automatic choice is. It only counts for the handle that opens the camera: one that
     * joins gets the camera as it is. The returned format is what the camera really negotiated.
     */
    public suspend fun open(preferredResolution: UsbGrabberResolution? = null, onLost: (UsbGrabberError) -> Unit): UsbGrabberFormat {
        val joining = sharedCamera.newMember(onLost)
        val previous = synchronized(lock) { member.also { member = joining } }
        previous?.let { sharedCamera.leave(it) }

        sharedCamera.join(joining, preferredResolution) { cameraLost -> openCamera(appContext, preferredResolution, cameraLost) }
        return try {
            sharedCamera.await(joining)
        } catch (cause: Throwable) {
            synchronized(lock) { if (member === joining) member = null }
            throw cause
        }
    }

    /**
     * Starts rendering frames into [surface] (an encoder input surface, a Surface over a SurfaceTexture, or a
     * SurfaceView's surface). Only after [open] returned. The library keys the surface by identity:
     * [detachSurface] needs the same instance.
     */
    public fun attachSurface(surface: Surface) {
        val attached = synchronized(lock) { member }?.let { sharedCamera.attach(it, surface) } ?: false
        if (attached.not()) XLog.w(getLog("attachSurface", "Not open. Ignoring"))
    }

    public fun detachSurface(surface: Surface) {
        synchronized(lock) { member }?.let { sharedCamera.detach(it, surface) }
    }

    /**
     * Idempotent, any thread, never throws. Detaches this handle's surfaces and gives up its share of the camera;
     * the camera and the USB device are released once no handle uses them. [open] may be called again.
     */
    public fun close() {
        val toLeave = synchronized(lock) { member.also { member = null } }
        runCatching { toLeave?.let { sharedCamera.leave(it) } }
    }

    /** One open attempt and, when it succeeds, the running camera. Single use. */
    private class Session(private val device: UsbDevice, private val onLost: (UsbGrabberError) -> Unit) : SharedCamera.Camera<Surface> {

        init {
            lastLibraryDevice = device
            // Undone in teardown(), once the library has let go of the device.
            sessionsHoldingDevice.incrementAndGet()
        }

        private val closed = AtomicBoolean(false)
        private val lostReported = AtomicBoolean(false)

        // Main thread only.
        private var helper: ICameraHelper? = null
        private var phase = Phase.IDLE
        private var param: UVCParam? = null
        private var continuation: CancellableContinuation<UsbGrabberFormat>? = null

        suspend fun open(param: UVCParam): UsbGrabberFormat = suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { close() }
            mainHandler.post { start(param, cont) }
        }

        override fun attachSurface(surface: Surface) {
            mainHandler.post {
                // The flag is ignored by UVCAndroid 1.0.13: every surface gets the recordable EGL config.
                if (phase == Phase.STREAMING) runCatching { helper?.addSurface(surface, true) }
                    .onFailure { XLog.w(this@Session.getLog("attachSurface", "Failed: ${it.message}"), it) }
            }
        }

        override fun detachSurface(surface: Surface) {
            mainHandler.post {
                if (phase == Phase.STREAMING) runCatching { helper?.removeSurface(surface) }
                    .onFailure { XLog.w(this@Session.getLog("detachSurface", "Failed: ${it.message}"), it) }
            }
        }

        /** Any thread, idempotent. The teardown runs on the main thread, after anything already posted there. */
        override fun close() {
            if (closed.compareAndSet(false, true).not()) return
            // Published here, synchronously, so an open() that follows this close() right away waits for it.
            val released = CompletableDeferred<Unit>()
            pendingRelease = released
            mainHandler.post { teardown(released) }
        }

        @MainThread
        private fun start(param: UVCParam, cont: CancellableContinuation<UsbGrabberFormat>) {
            if (closed.get()) {
                if (cont.isActive) cont.resumeWithException(UsbGrabberException(UsbGrabberError.OPEN_FAILED, "Closed while opening"))
                return
            }
            continuation = cont
            this.param = param
            try {
                val cameraHelper = CameraHelper()
                helper = cameraHelper
                // Every camera open also builds the library's own recorder (VideoCapture), which by default creates an
                // AudioRecord on the microphone. The stream's audio is the module's business: keep the mic free.
                cameraHelper.videoCaptureConfig = cameraHelper.videoCaptureConfig.setAudioCaptureEnable(false)
                cameraHelper.setStateCallback(stateCallback)
                phase = Phase.SELECTING
                // USB permission is already held (openCamera() made sure), so this goes straight to onDeviceOpen.
                cameraHelper.selectDevice(device)
            } catch (cause: Exception) {
                XLog.w(this@Session.getLog("start", "Failed: ${cause.message}"), cause)
                fail(UsbGrabberError.OPEN_FAILED, cause.message)
            }
        }

        // Parameters are nullable on purpose: the library can pass a null device (its weak references), and a
        // non-null Kotlin parameter would turn that into a NullPointerException on the main thread.
        private val stateCallback = object : ICameraHelper.StateCallback {
            // USBMonitor polls the device list and reports every attached device, again whenever one gains a
            // permission. The device is selected explicitly in start(), so these carry nothing new.
            override fun onAttach(device: UsbDevice?) = Unit

            override fun onDeviceOpen(device: UsbDevice?, isFirstOpen: Boolean) {
                if (isOurs(device).not() || phase != Phase.SELECTING) return
                phase = Phase.OPENING
                helper?.openCamera(param)
            }

            override fun onCameraOpen(device: UsbDevice?) {
                if (isOurs(device).not() || phase != Phase.OPENING) return
                val cameraHelper = helper ?: return
                // What the camera really negotiated: it falls back to its own default for a mode it rejects.
                val size = cameraHelper.previewSize
                if (size == null || size.width <= 0 || size.height <= 0) {
                    fail(UsbGrabberError.OPEN_FAILED, "No preview size")
                    return
                }
                XLog.d(this@Session.getLog("onCameraOpen", "Preview: $size. Supported: ${cameraHelper.supportedSizeList}"))
                cameraHelper.startPreview()
                phase = Phase.STREAMING
                val format = UsbGrabberFormat(size.width, size.height, size.fps.takeIf { it > 0 } ?: DEFAULT_FPS)
                continuation?.let { cont ->
                    continuation = null
                    if (cont.isActive) cont.resume(format)
                }
            }

            override fun onCameraClose(device: UsbDevice?) = onGone(device, UsbGrabberError.OPEN_FAILED, "Camera closed")

            override fun onDeviceClose(device: UsbDevice?) = onGone(device, UsbGrabberError.OPEN_FAILED, "Device closed")

            override fun onDetach(device: UsbDevice?) = onGone(device, UsbGrabberError.DISCONNECTED, "Detached")

            override fun onCancel(device: UsbDevice?) {
                if (isOurs(device) && phase == Phase.SELECTING) fail(UsbGrabberError.USB_PERMISSION_DENIED, "USB permission denied")
            }

            // Overridden on purpose: the interface's default implementation shows a Toast.
            override fun onError(device: UsbDevice?, e: CameraException?) {
                if (isOurs(device).not()) return
                XLog.w(this@Session.getLog("onError", "phase=$phase: $e"))
                if (phase == Phase.STREAMING) lost(UsbGrabberError.DISCONNECTED) else fail(UsbGrabberError.OPEN_FAILED, e?.message)
            }
        }

        private fun isOurs(device: UsbDevice?): Boolean = closed.get().not() && device?.deviceName == this.device.deviceName

        @MainThread
        private fun onGone(device: UsbDevice?, errorWhileOpening: UsbGrabberError, reason: String) {
            if (isOurs(device).not()) return
            XLog.i(this@Session.getLog("onGone", "phase=$phase: $reason"))
            when (phase) {
                Phase.STREAMING -> lost(UsbGrabberError.DISCONNECTED)
                Phase.SELECTING, Phase.OPENING -> fail(errorWhileOpening, reason)
                Phase.IDLE, Phase.CLOSED -> Unit
            }
        }

        /** After a successful open: report once, then let go of the library (a later close() is a no-op). */
        @MainThread
        private fun lost(error: UsbGrabberError) {
            if (closed.get().not() && lostReported.compareAndSet(false, true)) {
                runCatching { onLost.invoke(error) }
                    .onFailure { XLog.w(this@Session.getLog("lost", "onLost failed: ${it.message}"), it) }
            }
            close()
        }

        /** During open: end the open() call with [error] and let go of the library. */
        @MainThread
        private fun fail(error: UsbGrabberError, message: String?) {
            val cont = continuation
            continuation = null
            close()
            if (cont != null && cont.isActive) cont.resumeWithException(UsbGrabberException(error, message))
        }

        @MainThread
        private fun teardown(released: CompletableDeferred<Unit>) {
            phase = Phase.CLOSED
            continuation?.let { cont ->
                continuation = null
                if (cont.isActive) cont.resumeWithException(UsbGrabberException(UsbGrabberError.OPEN_FAILED, "Closed while opening"))
            }
            val cameraHelper = helper
            helper = null
            if (cameraHelper == null) {
                releaseDone(released)
                return
            }
            // release() alone: it closes the camera and destroys the USBMonitor, which closes the USB connection.
            // setStateCallback(null) first would drop the monitor without destroying it and leak that connection.
            runCatching { cameraHelper.release() }
                .onFailure { XLog.w(this@Session.getLog("teardown", "release failed: ${it.message}"), it) }
            // release() only queues the work on the library's own thread. The camera reads as closed once the native
            // side has let go of the device. Polled off the main thread: while the library releases, it holds the
            // lock this getter needs.
            releaseWatchScope.launch {
                withTimeoutOrNull(RELEASE_WAIT) {
                    while (runCatching { cameraHelper.isCameraOpened }.getOrDefault(false)) delay(RELEASE_POLL_INTERVAL)
                }
                releaseDone(released)
            }
        }

        private fun releaseDone(released: CompletableDeferred<Unit>) {
            sessionsHoldingDevice.decrementAndGet()
            released.complete(Unit)
        }
    }

    private enum class Phase { IDLE, SELECTING, OPENING, STREAMING, CLOSED }

    public companion object {
        private val OPEN_TIMEOUT = 10.seconds

        // Only for a camera that reports no frame rate at all; the modules cap it with their own setting anyway.
        private const val DEFAULT_FPS = 30

        // The rate requested for a preferred size when the descriptors could not be read.
        private const val BLIND_FPS = 30

        private val mainHandler = Handler(Looper.getMainLooper())

        // The log name of the shared camera and its open (the companion itself would log as "Companion").
        private object SharedGrabber

        // Opens run here, not in the caller's coroutine: whoever starts an open may leave before it finishes while
        // others still wait for it. SharedCamera catches what an open throws; the handler is the last resort.
        private val openScope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, cause ->
                XLog.e(SharedGrabber.getLog("openScope", "Uncaught: ${cause.message}"), cause)
            }
        )

        private val sharedCamera = SharedCamera<Surface>(openScope) { message -> XLog.i(SharedGrabber.getLog("sharedCamera", message)) }

        // UVCAndroid holds the UsbDevice only through WeakReferences (USBMonitor.UsbControlBlock) and dereferences
        // them on its listener thread after release() - a device collected by then is a NullPointerException
        // that kills that thread, and the app with it. Keep the last device handed to the library reachable.
        @Volatile
        private var lastLibraryDevice: UsbDevice? = null

        // Completes once the last closed session's camera is really closed. A stop -> start with nobody else on
        // the camera (a restart, a reconnect) closes one session and opens the next back to back.
        @Volatile
        private var pendingRelease: CompletableDeferred<Unit>? = null
        private val RELEASE_WAIT = 3.seconds
        private val RELEASE_POLL_INTERVAL = 50.milliseconds
        private val releaseWatchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // Sessions that handed the device to the library and have not seen it released yet. While one is, nothing
        // here opens a connection of its own to the device: readResolutions answers from the cache instead.
        private val sessionsHoldingDevice = AtomicInteger(0)

        // The frame sizes last read from a device's descriptors. They cannot change while it stays plugged in, and
        // a re-plug gives it a new device name.
        private class CachedFrameSizes(val deviceName: String, val vendorId: Int, val productId: Int, val sizes: List<UvcFrameSize>)

        @Volatile
        private var frameSizesCache: CachedFrameSizes? = null

        /**
         * The one open of the shared camera, for whichever handle starts it ([SharedCamera] runs it in [openScope],
         * cancels it when every waiter left, and closes what it returns once nobody uses it). Throws
         * UsbGrabberException; a cancellation leaves nothing open.
         */
        private suspend fun openCamera(
            context: Context, preferred: UsbGrabberResolution?, onLost: (UsbGrabberError) -> Unit
        ): SharedCamera.Opened<Surface> {
            var session: Session? = null
            try {
                if (UsbGrabberPermission.hasCameraPermission(context).not()) throw UsbGrabberException(UsbGrabberError.CAMERA_PERMISSION_MISSING)
                val device = findDevice(context) ?: throw UsbGrabberException(UsbGrabberError.NO_DEVICE)
                if (UsbGrabberPermission.request(context, device).not()) throw UsbGrabberException(UsbGrabberError.USB_PERMISSION_DENIED)

                // A USB connection of its own: off the caller's thread, which may be the main one (the preview).
                val mode = withContext(Dispatchers.IO) { readPreferredMode(context, device, preferred) }
                XLog.i(SharedGrabber.getLog("open", "device=${device.deviceName} ${device.vendorId.toString(16)}:${device.productId.toString(16)} preferred=${preferred ?: "auto"} mode=$mode"))
                // An unsupported size is not an error in the library: it silently opens its own default instead.
                // That is why the format returned below is read back from the camera, not taken from this request.
                val param = UVCParam(mode?.let { Size(it.frameType, it.width, it.height, it.fps, arrayListOf(it.fps)) }, UVCCamera.getRecommendedPlatformQuirks())

                // The library releases a camera asynchronously: opening before that is done finds the device busy.
                pendingRelease?.let { previousRelease -> withTimeoutOrNull(RELEASE_WAIT) { previousRelease.await() } }

                val created = Session(device, onLost)
                session = created
                val format = withTimeoutOrNull(OPEN_TIMEOUT) { created.open(param) }
                    ?: throw UsbGrabberException(UsbGrabberError.OPEN_FAILED, "No picture within $OPEN_TIMEOUT")
                val requested = mode?.let { "${it.width}x${it.height}" } ?: "library default"
                XLog.i(SharedGrabber.getLog("open", "Open: $format. Requested $requested (preferred ${preferred ?: "auto"})"))
                if (mode != null && (mode.width != format.width || mode.height != format.height)) {
                    XLog.w(SharedGrabber.getLog("open", "Negotiated ${format.width}x${format.height} instead of the requested $requested"))
                }
                return SharedCamera.Opened(created, format)
            } catch (cause: Throwable) {
                session?.close()
                throw when (cause) {
                    is CancellationException, is UsbGrabberException -> cause
                    else -> { // Library or platform surprise (UnsatisfiedLinkError on a missing ABI, SecurityException...)
                        XLog.w(SharedGrabber.getLog("open", "Failed: ${cause.message}"), cause)
                        UsbGrabberException(UsbGrabberError.OPEN_FAILED, cause.message)
                    }
                }
            }
        }

        @WorkerThread
        private fun readPreferredMode(context: Context, device: UsbDevice, preferred: UsbGrabberResolution?): UvcMode? {
            val sizes = runCatching {
                val usbManager = context.getSystemService(UsbManager::class.java) ?: return@runCatching null
                // A short-lived connection of our own, closed before the library opens the device.
                readFrameSizes(usbManager, device)
            }.onFailure { cause ->
                XLog.w(SharedGrabber.getLog("readPreferredMode", "Cannot read descriptors: ${cause.message}"), cause)
            }.getOrNull()

            if (sizes == null) {
                // Without the descriptors the library picks, unless a size is preferred: requested blindly, a size the
                // device lacks only makes the library fall back to its own default, the same as not asking.
                XLog.w(SharedGrabber.getLog("readPreferredMode", "No descriptors. ${if (preferred == null) "Library picks the mode" else "Trying $preferred"}"))
                // 30, not MAX_FPS: a rate asked for blindly is likelier to exist at 30.
                return preferred?.let { UvcMode(FRAME_TYPE_MJPEG, it.width, it.height, BLIND_FPS) }
            }
            val mode = chooseFormat(sizes, preferred)
            if (preferred != null && (mode == null || mode.width != preferred.width || mode.height != preferred.height)) {
                XLog.w(SharedGrabber.getLog("readPreferredMode", "Preferred $preferred not offered. Automatic: $mode"))
            }
            return mode
        }

        /**
         * What the attached grabber offers, for a settings screen. Null when no grabber is attached, CAMERA or the
         * USB permission is missing, or its descriptors cannot be read. Blocking (a USB connection, once per
         * attached device; later calls answer from memory): call it off the main thread. Never opens a connection
         * while the camera is open (a stream or the preview); it then answers from what was read before it opened.
         */
        @WorkerThread
        public fun readResolutions(context: Context): UsbGrabberResolutions? = runCatching {
            val device = findDevice(context) ?: return@runCatching null
            val usbManager = context.getSystemService(UsbManager::class.java) ?: return@runCatching null
            if (UsbGrabberPermission.hasCameraPermission(context).not() || usbManager.hasPermission(device).not()) return@runCatching null
            val sizes = frameSizesCache
                ?.takeIf { it.deviceName == device.deviceName && it.vendorId == device.vendorId && it.productId == device.productId }
                ?.sizes
                ?: if (sessionsHoldingDevice.get() > 0) null else readFrameSizes(usbManager, device)
            sizes?.let { resolutionsOf(it) }
        }.onFailure { cause ->
            XLog.w(getLog("readResolutions", "Cannot read descriptors: ${cause.message}"), cause)
        }.getOrNull()

        /** Reads and caches [device]'s frame sizes over a short-lived connection; null when it cannot be opened. Throws on platform errors. */
        private fun readFrameSizes(usbManager: UsbManager, device: UsbDevice): List<UvcFrameSize>? {
            val connection = usbManager.openDevice(device) ?: return null
            val descriptors = try {
                connection.rawDescriptors
            } finally {
                connection.close()
            }
            return descriptors?.let { parseUvcFrameSizes(it) }?.also { sizes ->
                frameSizesCache = CachedFrameSizes(device.deviceName, device.vendorId, device.productId, sizes)
            }
        }

        /** The first attached USB video-class (UVC) device, or null. Lowest device id first, so the choice is stable. */
        public fun findDevice(context: Context): UsbDevice? = runCatching {
            val usbManager = context.getSystemService(UsbManager::class.java) ?: return@runCatching null
            usbManager.deviceList.values.filter { it.isVideoDevice() }.minByOrNull { it.deviceId }
        }.getOrNull()

        /** device attached + CAMERA granted + USB permission held */
        public fun isReadyForBackgroundStart(context: Context): Boolean = runCatching {
            val device = findDevice(context) ?: return@runCatching false
            val usbManager = context.getSystemService(UsbManager::class.java) ?: return@runCatching false
            // CAMERA first: for a video-class device hasPermission() is false without it anyway.
            UsbGrabberPermission.hasCameraPermission(context) && usbManager.hasPermission(device)
        }.getOrDefault(false)

        @StringRes
        public fun errorMessageRes(error: UsbGrabberError): Int = when (error) {
            UsbGrabberError.NO_DEVICE -> R.string.usb_grabber_error_no_device
            UsbGrabberError.CAMERA_PERMISSION_MISSING -> R.string.usb_grabber_error_camera_permission
            UsbGrabberError.USB_PERMISSION_DENIED -> R.string.usb_grabber_error_usb_permission
            UsbGrabberError.OPEN_FAILED -> R.string.usb_grabber_error_open_failed
            UsbGrabberError.DISCONNECTED -> R.string.usb_grabber_error_disconnected
        }

        private fun UsbDevice.isVideoDevice(): Boolean =
            deviceClass == UsbConstants.USB_CLASS_VIDEO ||
                    (0 until interfaceCount).any { getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO }
    }
}
