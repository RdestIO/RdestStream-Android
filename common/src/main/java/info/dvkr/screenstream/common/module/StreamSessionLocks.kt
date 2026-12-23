package info.dvkr.screenstream.common.module

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog

/**
 * Locks held for the whole streaming session by both modules.
 *
 * The partial wake lock is the one that matters: it keeps the CPU (and therefore the module
 * HandlerThread timers, which run on uptimeMillis) alive with the screen off.
 *
 * The WifiLock is best-effort by design and is documented as such: WIFI_MODE_FULL_LOW_LATENCY
 * (API 29+) is honoured only in the foreground with the screen on, and WIFI_MODE_FULL_HIGH_PERF is a
 * no-op on API 34+. Network access in Doze comes from the running foreground service, not from this.
 *
 * WAKE_LOCK is already declared by both consumers (rtsp/src/main/AndroidManifest.xml:15,
 * webrtc/src/main/AndroidManifest.xml:14). The platform locks are non reference-counted
 * (setReferenceCounted(false), spec:216); this class counts holders above them, see [holders].
 * [acquire] and [release] are idempotent per owner and their lock operations never throw.
 */
public class StreamSessionLocks(context: Context) {

    private companion object {
        private const val LOCK_TAG: String = "RdestStream:session"
    }

    /**
     * Identities that currently want the session locks held.
     *
     * This is a single Koin singleton shared by BOTH module services, so it needs holder counting even
     * though the platform locks must stay non reference-counted. A module switch while streaming
     * (ModeChanged) goes through StreamingModuleManager.startModule, which awaits stopModule() on the
     * main thread while each module's stopStream runs on its own HandlerThread - so the outgoing
     * module's release() can land AFTER the incoming module's acquire(). Without holder counting that
     * ordering drops the partial wake lock for the whole new session, which is exactly the T12 failure
     * mode above (frozen HandlerThread timers on a dark screen, reconnect timers never firing).
     *
     * Owners are compared with equals/hashCode, so every caller must pass one stable instance for the
     * whole session (the streaming service itself: `acquire(this@RtspStreamingService)`).
     */
    private val holders: MutableSet<Any> = mutableSetOf()

    private val wakeLock: PowerManager.WakeLock? = runCatching {
        context.applicationContext.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG)
            .apply { setReferenceCounted(false) }
    }.getOrElse {
        XLog.e(getLog("wakeLock", "newWakeLock failed: ${it.message}"), it)
        null
    }

    @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF is the only option below API 29
    private val wifiLock: WifiManager.WifiLock? = runCatching {
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        context.applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(mode, LOCK_TAG)
            .apply { setReferenceCounted(false) }
    }.getOrElse {
        XLog.w(getLog("wifiLock", "createWifiLock failed: ${it.message}"), it)
        null
    }

    /** Registers [owner] as a holder and makes sure both locks are held. Idempotent per owner. */
    @SuppressLint("WakelockTimeout") // released explicitly when the streaming session ends
    @Synchronized
    public fun acquire(owner: Any) {
        val added = holders.add(owner)
        runCatching { if (wakeLock != null && wakeLock.isHeld.not()) wakeLock.acquire() }
            .onFailure { XLog.w(getLog("acquire", "wakeLock failed: ${it.message}"), it) }
        runCatching { if (wifiLock != null && wifiLock.isHeld.not()) wifiLock.acquire() }
            .onFailure { XLog.w(getLog("acquire", "wifiLock failed: ${it.message}"), it) }
        XLog.i(
            getLog(
                "acquire",
                "owner=${owner.javaClass.simpleName} new=$added holders=${holders.size} " +
                        "wakeLock=${wakeLock?.isHeld} wifiLock=${wifiLock?.isHeld}"
            )
        )
    }

    /**
     * Drops [owner]'s claim. The locks are released only when the last holder is gone, so a module
     * switch cannot unlock the incoming module's session (see [holders]). Idempotent per owner.
     */
    @Synchronized
    public fun release(owner: Any) {
        val removed = holders.remove(owner)
        if (holders.isNotEmpty()) {
            XLog.i(
                getLog(
                    "release",
                    "owner=${owner.javaClass.simpleName} removed=$removed kept: holders=${holders.size}"
                )
            )
            return
        }
        runCatching { if (wakeLock != null && wakeLock.isHeld) wakeLock.release() }
            .onFailure { XLog.w(getLog("release", "wakeLock failed: ${it.message}"), it) }
        runCatching { if (wifiLock != null && wifiLock.isHeld) wifiLock.release() }
            .onFailure { XLog.w(getLog("release", "wifiLock failed: ${it.message}"), it) }
        XLog.i(
            getLog(
                "release",
                "owner=${owner.javaClass.simpleName} removed=$removed last: " +
                        "wakeLock=${wakeLock?.isHeld} wifiLock=${wifiLock?.isHeld}"
            )
        )
    }
}
