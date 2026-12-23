package info.dvkr.screenstream.network

import info.dvkr.screenstream.common.net.ChainValidator
import info.dvkr.screenstream.common.net.HostVerifyingTrustManager
import info.dvkr.screenstream.common.net.PlatformChainValidator
import info.dvkr.screenstream.common.net.ServerIdentity
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.common.net.ServerUrlRefusedException
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.CIOEngineConfig
import java.util.concurrent.ConcurrentHashMap

/**
 * The Ktor clients of `app` for server addresses: one CIO client per host, created on first use. Each refuses what [policy] does not
 * allow ([refuseDisallowedServers]), each redirect hop included, and over TLS accepts only a certificate that names its host
 * ([HostVerifyingTrustManager]); Ktor's own check passes a certificate without a name of the host's type. A trust manager has no way to
 * learn the host of a connection, hence a client per host; a redirect to another host fails its check. Every HTTP client of `app` comes
 * from here.
 */
internal class ServerHttpClients(
    internal val policy: ServerUrlPolicy,
    private val chainValidator: ChainValidator = PlatformChainValidator,
    private val configure: HttpClientConfig<CIOEngineConfig>.() -> Unit = {}
) : AutoCloseable {

    private val clients = ConcurrentHashMap<ServerIdentity, HttpClient>()

    /** The client for the host of [url]; [ServerUrlRefusedException] when that host is neither a DNS name nor an IP literal. */
    fun forUrl(url: String): HttpClient {
        val identity = ServerIdentity.ofUrl(url) ?: throw ServerUrlRefusedException(ServerUrlPolicy.Verdict.INVALID, url)
        return clients.computeIfAbsent(identity, ::create)
    }

    private fun create(identity: ServerIdentity): HttpClient = HttpClient(CIO) {
        engine { https { trustManager = HostVerifyingTrustManager(identity, chainValidator) } }
        refuseDisallowedServers(policy)
        configure()
    }

    override fun close() {
        clients.values.forEach { runCatching { it.close() } }
        clients.clear()
    }
}
