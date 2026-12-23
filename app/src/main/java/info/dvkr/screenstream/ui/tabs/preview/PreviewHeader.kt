package info.dvkr.screenstream.ui.tabs.preview

import info.dvkr.screenstream.auth.AuthMessage
import info.dvkr.screenstream.auth.AuthState
import info.dvkr.screenstream.auth.InsecureServerException
import info.dvkr.screenstream.auth.Ipv6ServerException
import info.dvkr.screenstream.auth.ServerAddress
import info.dvkr.screenstream.viewer.ServerConfig
import info.dvkr.screenstream.viewer.ViewerApiError

/** Whether the login server offers the app login, from its `/config`. */
internal enum class ServerSupport {
    UNKNOWN, SUPPORTED, NOT_SUPPORTED, NEEDS_HTTPS, IPV6_ADDRESS, UNREACHABLE;

    companion object {
        fun of(config: ServerConfig): ServerSupport = if (config.appClientId.isBlank()) NOT_SUPPORTED else SUPPORTED

        /**
         * A server without https or given by an IPv6 literal gets no login; a 404 (the address has no such API) does not offer it; any
         * other failure of the app server may pass. Null for a failure elsewhere.
         */
        fun of(error: Throwable): ServerSupport? = when (error) {
            is InsecureServerException -> NEEDS_HTTPS
            is Ipv6ServerException -> IPV6_ADDRESS
            is ViewerApiError.StreamNotFound -> NOT_SUPPORTED
            is ViewerApiError -> UNREACHABLE
            else -> null
        }
    }
}

/** The top of the Preview tab. */
internal sealed interface PreviewHeader {
    data object Loading : PreviewHeader

    /** [host] is null while no server is known: the app is not paired and the user has entered none. */
    data class Login(val host: String?, val message: AuthMessage?) : PreviewHeader

    data class NotSupported(val host: String) : PreviewHeader

    data class NeedsHttps(val host: String) : PreviewHeader

    /** The login redirect URI is keyed on the server's host, which an IPv6 literal cannot be. */
    data class Ipv6Address(val host: String) : PreviewHeader

    data class Unreachable(val host: String) : PreviewHeader

    data object CompletingLogin : PreviewHeader

    /** [name] is null when the account has none to show; [host] is the server of the session. */
    data class LoggedIn(val name: String?, val host: String) : PreviewHeader

    companion object {
        /** [unpaired]: the pairing is loaded and the app is not paired, so [loginServer] stays null until the user enters one. */
        fun of(auth: AuthState, loginServer: String?, support: ServerSupport, unpaired: Boolean = false): PreviewHeader = when (auth) {
            AuthState.Loading -> Loading
            AuthState.CompletingLogin -> CompletingLogin
            is AuthState.LoggedIn -> LoggedIn(auth.displayName?.ifBlank { null }, ServerAddress.host(auth.serverBaseUrl))
            is AuthState.LoggedOut -> {
                val host = loginServer?.let(ServerAddress::host)
                when {
                    host == null -> if (unpaired) Login(null, auth.message) else Loading
                    support == ServerSupport.SUPPORTED -> Login(host, auth.message)
                    support == ServerSupport.NOT_SUPPORTED -> NotSupported(host)
                    support == ServerSupport.NEEDS_HTTPS -> NeedsHttps(host)
                    support == ServerSupport.IPV6_ADDRESS -> Ipv6Address(host)
                    support == ServerSupport.UNREACHABLE -> Unreachable(host)
                    else -> Loading
                }
            }
        }
    }
}
