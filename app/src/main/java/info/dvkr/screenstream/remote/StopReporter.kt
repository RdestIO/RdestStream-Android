package info.dvkr.screenstream.remote

import android.os.SystemClock
import info.dvkr.screenstream.common.stop.StopCause
import info.dvkr.screenstream.common.stop.StopReportDispatcher
import info.dvkr.screenstream.common.stop.StopReportResult
import info.dvkr.screenstream.common.stop.StreamStopListener
import info.dvkr.screenstream.pairing.PairingApi
import info.dvkr.screenstream.pairing.PairingApiError
import info.dvkr.screenstream.pairing.PairingSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay

/**
 * Reports why a live session ended to the paired server (`POST /devices/me/stopped`), see
 * [StopReportDispatcher]. Both modules call [onSessionEnded] from their teardown; it returns at once.
 */
internal class StopReporter(
    private val pairingSettings: PairingSettings,
    private val pairingApi: PairingApi
) : StreamStopListener {

    private val dispatcher = StopReportDispatcher(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        clock = SystemClock::elapsedRealtime,
        sleep = { delay(it) },
        credentials = ::currentCredentials,
        send = ::send
    )

    override fun onSessionEnded(reason: String?, wasLive: Boolean) = dispatcher.onSessionEnded(reason, wasLive)

    /** Reports [cause] with the current pairing, for a stop that clears the pairing before the module's own event. */
    fun reportNow(cause: StopCause) {
        val (baseUrl, token) = currentCredentials() ?: return
        dispatcher.report(cause, baseUrl, token)
    }

    private fun currentCredentials(): Pair<String, String>? {
        val data = pairingSettings.data.value
        if (data.serverBaseUrl.isBlank() || data.deviceToken.isBlank()) return null
        return data.serverBaseUrl to data.deviceToken
    }

    private suspend fun send(baseUrl: String, token: String, reason: String, elapsedMs: Long): StopReportResult =
        try {
            pairingApi.reportStopped(baseUrl = baseUrl, token = token, reason = reason, elapsedMs = elapsedMs)
            StopReportResult.SENT
        } catch (error: PairingApiError) {
            when (error) {
                // 400 is invalid_reason/invalid_elapsed, 404 a server without the endpoint.
                is PairingApiError.InvalidToken, is PairingApiError.PinNotFound,
                is PairingApiError.InvalidPinFormat, is PairingApiError.PinExpired, is PairingApiError.InsecureServer,
                is PairingApiError.NotStored -> StopReportResult.DROP

                is PairingApiError.Network, is PairingApiError.RateLimited -> StopReportResult.RETRY
                is PairingApiError.Unexpected -> when (error.statusCode) {
                    408 -> StopReportResult.RETRY
                    // 3xx and 501 answer the same on every retry.
                    501 -> StopReportResult.DROP
                    in 300..499 -> StopReportResult.DROP
                    else -> StopReportResult.RETRY
                }
            }
        }
}
