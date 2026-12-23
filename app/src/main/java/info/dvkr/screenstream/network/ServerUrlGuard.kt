package info.dvkr.screenstream.network

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin

/**
 * Refuses every request of the client, each redirect hop included, whose address [policy] does not allow; nothing reaches the network.
 * The call fails with [info.dvkr.screenstream.common.net.ServerUrlRefusedException].
 */
internal fun HttpClientConfig<*>.refuseDisallowedServers(policy: ServerUrlPolicy) {
    install(createClientPlugin("RdestServerUrlGuard") {
        on(Send) { request ->
            policy.require(request.url.buildString())
            proceed(request)
        }
    })
}
