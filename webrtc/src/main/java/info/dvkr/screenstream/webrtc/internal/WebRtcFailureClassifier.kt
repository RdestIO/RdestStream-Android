package info.dvkr.screenstream.webrtc.internal

import info.dvkr.screenstream.common.reconnect.FailureClass

/**
 * Routes a WebRTC/WHIP transport failure to a reconnect class. Pure: no Android, no coroutines,
 * no state — unit-tested on the JVM.
 *
 * SLOW_RETRY (schedule B, 5-30 s) is auth/configuration rejection: in this deployment a 401 also
 * shows up when the Go server or Postgres is down, so it must be retried forever, just slowly.
 * PERMANENT is reserved for a broken local WebRTC stack, which retrying cannot fix.
 */
internal object WebRtcFailureClassifier {

    private val SLOW_RETRY_STATUSES = setOf(400, 401, 403, 415)

    internal fun classify(cause: Throwable): FailureClass {
        if (cause is WhipClient.WhipException) {
            val status = cause.status
            return if (status != null && status in SLOW_RETRY_STATUSES) FailureClass.SLOW_RETRY else FailureClass.TRANSIENT
        }

        val message = cause.message ?: return FailureClass.TRANSIENT
        return when {
            message.contains("PeerConnection FAILED") ||
                    message.contains("ICE disconnected") ||
                    message.contains("ICE connect timeout") ||
                    message.contains("configuration has changed") -> FailureClass.TRANSIENT

            message.contains("Failed to create PeerConnection") ||
                    message.contains("createOffer failed") ||
                    message.contains("setLocalDescription failed") -> FailureClass.PERMANENT

            else -> FailureClass.TRANSIENT
        }
    }
}
