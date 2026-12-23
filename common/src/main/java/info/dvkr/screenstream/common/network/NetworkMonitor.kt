package info.dvkr.screenstream.common.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.reconnect.NetworkSnapshot
import info.dvkr.screenstream.common.reconnect.NetworkState
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** One default-network transition. [changedNetwork] is true only when Android handed us a different network id. */
public data class NetworkEvent(val snapshot: NetworkSnapshot, val changedNetwork: Boolean)

/**
 * Default-network watcher shared by both streaming modules (registerDefaultNetworkCallback, API 24+;
 * minSdk = 24). Emits ONLY on (state, networkId) transitions: from API 29 on, onCapabilitiesChanged
 * also fires on Wi-Fi signal-strength changes, so an unfiltered VALIDATED hint would spam the
 * reconnect kick and the RTSP probe path every few seconds.
 *
 * No new manifest entry: ACCESS_NETWORK_STATE is already declared by both consumers
 * (rtsp/src/main/AndroidManifest.xml:10, webrtc/src/main/AndroidManifest.xml:10) and `common` has no
 * AndroidManifest.xml of its own.
 *
 * [start] and [stop] are ref-counted because both module services call them.
 */
public class NetworkMonitor(context: Context) {

    private val connectivityManager: ConnectivityManager =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    private val eventsFlow = MutableSharedFlow<NetworkEvent>(replay = 0, extraBufferCapacity = 16)
    public val events: SharedFlow<NetworkEvent> = eventsFlow.asSharedFlow()

    private val currentFlow = MutableStateFlow(NetworkSnapshot(NetworkState.UNKNOWN, null))
    public val current: StateFlow<NetworkSnapshot> = currentFlow.asStateFlow()

    private val lock = Any()
    private var refCount: Int = 0
    private var registered: Boolean = false
    private var knownNetworkId: String? = null
    private var lastEmitted: NetworkSnapshot? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            publish(network, NetworkState.AVAILABLE)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            publish(network, if (validated) NetworkState.VALIDATED else NetworkState.AVAILABLE)
        }

        override fun onLost(network: Network) {
            val id = network.toString()
            // Only the network we are currently reporting counts as a loss.
            synchronized(lock) { if (knownNetworkId != null && knownNetworkId != id) return }
            publish(network, NetworkState.LOST)
        }
    }

    @SuppressLint("MissingPermission") // ACCESS_NETWORK_STATE is declared by both module manifests
    public fun start() {
        val register = synchronized(lock) {
            refCount++
            if (registered) false else { registered = true; true }
        }
        XLog.i(getLog("start", "refCount=$refCount register=$register"))
        if (register.not()) return
        runCatching { connectivityManager.registerDefaultNetworkCallback(callback) }
            .onFailure {
                synchronized(lock) { registered = false }
                XLog.e(getLog("start", "registerDefaultNetworkCallback failed: ${it.message}"), it)
            }
    }

    public fun stop() {
        // The whole decision plus the reset happen under one lock, and publish() checks `registered`
        // under the same lock, so no in-flight callback can resurrect state after this block.
        val unregister = synchronized(lock) {
            if (refCount > 0) refCount--
            val unregisterNow = refCount == 0 && registered
            if (unregisterNow) registered = false
            // Reset whenever no live registration is left. This also covers the path where a previous
            // start() never got registered (registerDefaultNetworkCallback threw), which the old
            // early return skipped entirely.
            if (refCount == 0 && registered.not()) {
                knownNetworkId = null
                lastEmitted = null
                // While unregistered we know nothing: UNKNOWN keeps a later stream start from being
                // seeded with a stale LOST (which would cost a 15 s blind cadence on a live network).
                currentFlow.value = NetworkSnapshot(NetworkState.UNKNOWN, null)
            }
            unregisterNow
        }
        XLog.i(getLog("stop", "refCount=$refCount unregister=$unregister"))
        if (unregister) {
            runCatching { connectivityManager.unregisterNetworkCallback(callback) }
                .onFailure { XLog.w(getLog("stop", "unregisterNetworkCallback failed: ${it.message}"), it) }
        }
    }

    private fun publish(network: Network, state: NetworkState) {
        val id = network.toString()
        synchronized(lock) {
            // unregisterNetworkCallback does not guarantee that no dispatch is still in flight, so a
            // callback can complete after stop(). Dropping it here is what keeps `current` from being
            // pinned to a stale LOST and keeps `events` quiet once nobody is subscribed.
            if (registered.not()) return
            val snapshot = NetworkSnapshot(state, id)
            if (snapshot == lastEmitted) return // transition-only emission
            // The callback delivered at registration time (the first network ever) is not a change.
            val changedNetwork = knownNetworkId != null && knownNetworkId != id
            if (state != NetworkState.LOST) knownNetworkId = id
            lastEmitted = snapshot
            val event = NetworkEvent(snapshot, changedNetwork)
            // `current` and `events` are published inside the lock: stop()'s UNKNOWN reset must not be
            // overwritten afterwards, and the two must not be observed in a different order.
            currentFlow.value = snapshot
            XLog.i(getLog("publish", "NETMON state=${snapshot.state} network=${snapshot.networkId} changed=$changedNetwork"))
            if (eventsFlow.tryEmit(event).not()) XLog.w(getLog("publish", "NETMON event dropped: $event"))
        }
    }
}
