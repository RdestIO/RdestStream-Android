package info.dvkr.screenstream.identity

import android.os.SystemClock
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.auth.ServerAddress
import info.dvkr.screenstream.common.getLog
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.api.ClientPlugin
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal object AppHeaderNames {
    const val APP_VERSION = "X-Rdest-App-Version"
    const val APP_VERSION_CODE = "X-Rdest-App-Version-Code"
    const val INSTALL_ID = "X-Rdest-Install-Id"
    const val ANDROID_SDK = "X-Rdest-Android-Sdk"
    const val ANDROID_RELEASE = "X-Rdest-Android-Release"
    const val DEVICE_MODEL = "X-Rdest-Device-Model"
}

/**
 * Sets [fixed] and, when [installId] answers within [installIdTimeoutMs] with a canonical UUID, [AppHeaderNames.INSTALL_ID]
 * on every request of each client it is installed in whose host is the host of [pairedServer]; [pairedServer] is read for each
 * request and null while the device is unpaired, so the pairing request itself and any other server get none of them, and so does
 * a redirect to another host.
 * A failing or slow [installId] leaves only that header out.
 * The first failure is logged with its stack trace, later ones in one line at most every 10 minutes of [clock].
 */
internal class AppHeaders(
    private val fixed: List<Pair<String, String>>,
    private val installIdTimeoutMs: Long = 2_000L,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val pairedServer: () -> String?,
    private val installId: suspend () -> String?
) {

    private val logged = AtomicBoolean(false)
    private val lastWarningAtMs = AtomicLong(NEVER)

    private val plugin: ClientPlugin<Unit> = createClientPlugin("RdestAppHeaders") {
        onRequest { request, _ ->
            request.attributes.put(FIRST_HOST, request.url.host)
            if (!isPairedServer(request.url.host)) return@onRequest
            fixed.forEach { (name, value) -> request.headers[name] = value }
            val id = resolveInstallId()
            if (id != null) request.headers[AppHeaderNames.INSTALL_ID] = id
            if (logged.compareAndSet(false, true)) {
                val values = fixed.joinToString(", ") { (name, value) -> "$name=$value" }
                XLog.i(this@AppHeaders.getLog("install", "$values, install id present=${id != null}"))
            }
        }
        // HttpRedirect copies the request, these headers included, onto each hop it follows.
        on(Send) { request ->
            if (!request.url.host.equals(request.attributes.getOrNull(FIRST_HOST), ignoreCase = true)) {
                (fixed.map { it.first } + AppHeaderNames.INSTALL_ID).forEach { request.headers.remove(it) }
            }
            proceed(request)
        }
    }

    fun install(config: HttpClientConfig<*>) {
        config.install(plugin)
    }

    private fun isPairedServer(host: String): Boolean {
        val paired = pairedServer() ?: return false
        val pairedHost = try {
            URI(ServerAddress.normalize(paired)).host
        } catch (cause: URISyntaxException) {
            null
        }
        return pairedHost != null && pairedHost.equals(host, ignoreCase = true)
    }

    private suspend fun resolveInstallId(): String? = try {
        withTimeoutOrNull(installIdTimeoutMs) { installId() }?.takeIf { InstallIdStore.isCanonicalUuid(it) }
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Exception) {
        warn(cause)
        null
    }

    private fun warn(cause: Exception) {
        val now = clock()
        val last = lastWarningAtMs.get()
        if (last == NEVER) {
            if (lastWarningAtMs.compareAndSet(NEVER, now)) XLog.w(getLog("resolveInstallId", "Request goes without the install id"), cause)
        } else if (now - last >= WARNING_INTERVAL_MS && lastWarningAtMs.compareAndSet(last, now)) {
            XLog.w(getLog("resolveInstallId", "Request goes without the install id: $cause"))
        }
    }

    private companion object {
        const val WARNING_INTERVAL_MS = 10L * 60L * 1000L
        const val NEVER = Long.MIN_VALUE
        val FIRST_HOST = AttributeKey<String>("RdestAppHeadersFirstHost")
    }
}
