package info.dvkr.screenstream.usbgrabber

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.minutes

/**
 * The two permissions a USB grabber needs, shared by [UsbGrabberSource.open] and the Stream tab's grant button.
 *
 * Order matters: CAMERA (a runtime permission) first, then the per-device USB permission. Android treats a
 * USB video-class device like a camera - without CAMERA the USB request is denied with no dialog at all.
 */
public object UsbGrabberPermission {

    // The system dialog is answered by a person; a request nobody answers counts as "no" after this.
    private val ANSWER_TIMEOUT = 1.minutes

    private const val REQUEST_CODE = 0x05B6

    public fun hasCameraPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /**
     * True when the app may open [device]. Returns at once when the USB permission is already held; otherwise
     * shows the system "Allow access to ...?" dialog and suspends until it is answered. False without CAMERA
     * (the request could not succeed), on a "no", and when nobody answers within a minute.
     */
    public suspend fun request(context: Context, device: UsbDevice): Boolean {
        val appContext = context.applicationContext
        val usbManager = appContext.getSystemService(UsbManager::class.java) ?: return false
        if (usbManager.hasPermission(device)) return true
        if (hasCameraPermission(appContext).not()) return false
        return withTimeoutOrNull(ANSWER_TIMEOUT) { awaitAnswer(appContext, usbManager, device) } ?: false
    }

    private suspend fun awaitAnswer(context: Context, usbManager: UsbManager, device: UsbDevice): Boolean =
        suspendCancellableCoroutine { continuation ->
            val action = "${context.packageName}.USB_GRABBER_PERMISSION"
            val registered = AtomicBoolean(true)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context, intent: Intent) {
                    val answered = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    if (answered != null && answered.deviceName != device.deviceName) return
                    if (registered.compareAndSet(true, false)) runCatching { context.unregisterReceiver(this) }
                    // The broadcast is only the cue: the grant itself is whatever UsbManager reports now.
                    if (continuation.isActive) continuation.resume(usbManager.hasPermission(device))
                }
            }
            ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            continuation.invokeOnCancellation {
                if (registered.compareAndSet(true, false)) runCatching { context.unregisterReceiver(receiver) }
            }

            // Mutable because the system fills in EXTRA_DEVICE and EXTRA_PERMISSION_GRANTED. Explicit (setPackage):
            // API 34+ refuses a mutable PendingIntent around an implicit Intent, and it keeps the answer in this
            // app - the broadcast is sent with this app's identity, so a NOT_EXPORTED receiver gets it.
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(context, REQUEST_CODE, Intent(action).setPackage(context.packageName), flags)
            runCatching { usbManager.requestPermission(device, pendingIntent) }.onFailure { cause ->
                XLog.w(this@UsbGrabberPermission.getLog("awaitAnswer", "requestPermission failed: ${cause.message}"), cause)
                if (registered.compareAndSet(true, false)) runCatching { context.unregisterReceiver(receiver) }
                if (continuation.isActive) continuation.resume(false)
            }
        }
}
