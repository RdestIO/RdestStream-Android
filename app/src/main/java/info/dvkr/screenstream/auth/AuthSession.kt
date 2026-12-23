package info.dvkr.screenstream.auth

import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.viewer.ViewerApi
import info.dvkr.screenstream.viewer.ViewerApiError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class AuthMessage { SESSION_EXPIRED, ACCOUNT_BLOCKED, LOGIN_CANCELLED, LOGIN_FAILED }

internal sealed interface AuthState {
    data object Loading : AuthState

    data class LoggedOut(val message: AuthMessage?) : AuthState

    data object CompletingLogin : AuthState

    data class LoggedIn(val serverBaseUrl: String, val displayName: String?) : AuthState {
        override fun toString(): String = "LoggedIn(serverBaseUrl=$serverBaseUrl, hasDisplayName=${displayName != null})"
    }
}

internal sealed interface BeginLogin {
    /** [url] carries the login's `state`: opened in the browser, never logged. */
    data class OpenBrowser(val url: String) : BeginLogin {
        override fun toString(): String = "OpenBrowser"
    }

    data object NotSupported : BeginLogin

    data class Failed(val error: Throwable) : BeginLogin
}

internal enum class LoginResult { SUCCESS, CANCELLED, FAILED, IGNORED }

/** A release logs in only to an https server, so neither the login's issuer nor the bearer token crosses the network in clear text. */
internal class InsecureServerException : Exception("the server address is refused")

internal interface AuthorizedCalls {
    val loggedIn: Flow<Boolean>

    /**
     * Runs [block] with the session's server and access token, refreshed first when it is about to expire. [ViewerApiError.Unauthorized]
     * from [block] refreshes the token once and runs [block] again. Throws [ViewerApiError.Unauthorized] without a session or when the
     * session ends, [ViewerApiError.Network] when a refresh fails in a way that keeps the session.
     */
    suspend fun <T> authorized(block: suspend (serverBaseUrl: String, accessToken: String) -> T): T
}

/**
 * The user's login: Authorization Code with PKCE in the browser, then refresh tokens. One [Mutex] orders every change of the store and of
 * [state], token requests included; the block of [authorized] runs outside it. A refresh token is used once: its successor is stored
 * before any call gets the new access token, also when the caller is cancelled. The ID token is not kept. Refresh tokens the session
 * drops are revoked in the background.
 */
internal class AuthSession(
    private val store: AuthStore,
    private val oidc: OidcClient,
    private val viewerApi: ViewerApi,
    private val uris: AuthRedirectUris,
    private val scope: CoroutineScope,
    internal val policy: ServerUrlPolicy = ServerUrlPolicy(),
    private val clock: () -> Long = System::currentTimeMillis
) : AuthorizedCalls {

    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<AuthState>(AuthState.Loading)

    // Null until the store has been read; written only under [mutex].
    @Volatile
    private var stored: StoredAuth? = null

    val state: StateFlow<AuthState> = mutableState.asStateFlow()

    override val loggedIn: Flow<Boolean> = state.map { it is AuthState.LoggedIn }.distinctUntilChanged()

    /** Reads the store once. While the Keystore cannot open it, the state is [AuthState.LoggedOut] and every call reads again. */
    suspend fun load() {
        mutex.withLock { loadLocked() }
    }

    /**
     * [serverBaseUrl] is where the app logs in; the session keeps it, normalized. The browser returns to the redirect URI keyed on its
     * host ([AuthRedirectUris.login]), whichever identity provider the server names. A server without https, or one given by an IPv6
     * literal ([Ipv6ServerException]), gets no request.
     */
    suspend fun beginLogin(serverBaseUrl: String): BeginLogin = try {
        val server = ServerAddress.normalize(serverBaseUrl)
        if (!ServerAddress.isSecure(server, policy)) throw InsecureServerException()
        val redirectUri = uris.login(server)
        val config = viewerApi.config(server)
        if (config.appClientId.isBlank()) {
            BeginLogin.NotSupported
        } else {
            val endpoints = oidc.discover(config.issuer)
            val verifier = Pkce.verifier()
            val pending = PendingLogin(server, config.appClientId, endpoints, randomState(), verifier, clock())
            mutex.withLock { save(loadLocked().copy(pending = pending)) }
            BeginLogin.OpenBrowser(authorizationUrl(endpoints.authorizationEndpoint, pending.clientId, redirectUri, pending.state, Pkce.challenge(verifier)))
        }
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Exception) {
        XLog.w(getLog("beginLogin", "Failed: ${cause.javaClass.simpleName}"))
        BeginLogin.Failed(cause)
    }

    /**
     * Finishes the pending login with [redirect], which counts only on the pending login's redirect URI, the whole of it; on any other it
     * is ignored and no token request is made. There a code spends the pending login whatever follows: a `state` other than the stored
     * one or a login older than 10 minutes fails. A refusal counts only with the stored `state`. Cancelled before the tokens arrive, the
     * login fails; once they have arrived, it completes.
     */
    suspend fun completeLogin(redirect: String?): LoginResult = mutex.withLock {
        try {
            completeLoginLocked(AuthRedirect.parse(redirect, uris))
        } catch (cause: CancellationException) {
            if (mutableState.value == AuthState.CompletingLogin) settleLocked(AuthMessage.LOGIN_FAILED)
            throw cause
        } catch (cause: Exception) {
            XLog.w(getLog("completeLogin", "Failed: ${cause.javaClass.simpleName}"))
            settleLocked(AuthMessage.LOGIN_FAILED)
            LoginResult.FAILED
        }
    }

    fun onRedirect(redirect: String?) {
        scope.launch { completeLogin(redirect) }
    }

    /**
     * Whether [redirect] answers what this session started: a code or a refusal on the pending login's redirect URI with its `state`, or
     * any logout return, which changes nothing since [logOut] has already ended the session. Leaves the session as it is and takes no
     * lock, so it never waits for a token request.
     */
    suspend fun expects(redirect: String?): Boolean = when (val parsed = AuthRedirect.parse(redirect, uris)) {
        is AuthRedirect.Code -> answers(pending(), parsed.redirectUri, parsed.state)
        is AuthRedirect.Denied -> answers(pending(), parsed.redirectUri, parsed.state)
        AuthRedirect.Logout -> true
        AuthRedirect.NotOurs -> false
    }

    private suspend fun pending(): PendingLogin? = try {
        (stored ?: store.read()).pending
    } catch (cause: KeyUnavailableException) {
        null
    }

    private fun answers(pending: PendingLogin?, redirectUri: String, state: String?): Boolean =
        pending != null && state == pending.state && redirectUri == redirectUriOf(pending)

    // The redirect URI beginLogin sent: the same function of the same normalized address.
    private fun redirectUriOf(pending: PendingLogin): String? = try {
        uris.login(pending.serverBaseUrl)
    } catch (cause: Exception) {
        null
    }

    /**
     * The end-session address to open in the browser, or null when the identity provider has none; also for a session the app has since
     * been paired away from. Runs in the session's scope: a caller that goes away does not stop the logout.
     */
    suspend fun logOut(): String? = scope.async {
        mutex.withLock {
            val session = readLocked().session
            endLocked(null)
            val endpoint = session?.endpoints?.endSessionEndpoint ?: return@withLock null
            endSessionUrl(endpoint, session.clientId, uris.logout, randomState())
        }
    }.await()

    fun clearMessage() {
        mutableState.update { if (it is AuthState.LoggedOut && it.message != null) AuthState.LoggedOut(null) else it }
    }

    override suspend fun <T> authorized(block: suspend (serverBaseUrl: String, accessToken: String) -> T): T {
        val known = stored
        val auth = known ?: mutex.withLock { loadLocked() }
        val current = auth.session ?: throw ViewerApiError.Unauthorized()
        if (!ServerAddress.isSecure(current.serverBaseUrl, policy)) {
            endIfCurrent(current.accessToken, AuthMessage.SESSION_EXPIRED)
            throw ViewerApiError.Unauthorized()
        }
        val session = if (RefreshPolicy.mustRefresh(current, clock())) refresh(current.accessToken) else current
        val retry = try {
            return call(session, block)
        } catch (error: ViewerApiError.Unauthorized) {
            refresh(session.accessToken)
        }
        try {
            return call(retry, block)
        } catch (error: ViewerApiError.Unauthorized) {
            endIfCurrent(retry.accessToken, AuthMessage.SESSION_EXPIRED)
            throw error
        }
    }

    private suspend fun <T> call(session: Session, block: suspend (serverBaseUrl: String, accessToken: String) -> T): T = try {
        block(session.serverBaseUrl, session.accessToken)
    } catch (error: ViewerApiError.AccountBlocked) {
        endIfCurrent(session.accessToken, AuthMessage.ACCOUNT_BLOCKED)
        throw error
    }

    /**
     * The session that replaces the one whose [failedToken] is spent: the current one when another call has refreshed already. The refresh
     * token goes only to the issuer and for the app client the server still names in `/config`; a `/config` that cannot be read, or names
     * no issuer or no app client, keeps the session.
     */
    private suspend fun refresh(failedToken: String): Session = mutex.withLock {
        // Once the lock is held the refresh runs to its end, so a refresh token is never spent without its successor being stored.
        withContext(NonCancellable) { refreshLocked(failedToken) }
    }

    private suspend fun refreshLocked(failedToken: String): Session {
        val session = loadLocked().session ?: throw ViewerApiError.Unauthorized()
        if (session.accessToken != failedToken) return session
        val refreshToken = session.refreshToken ?: run {
            endLocked(AuthMessage.SESSION_EXPIRED)
            throw ViewerApiError.Unauthorized()
        }
        val config = try {
            viewerApi.config(session.serverBaseUrl)
        } catch (error: ViewerApiError) {
            throw error as? ViewerApiError.Network ?: ViewerApiError.Network(error)
        }
        if (config.issuer.isBlank() || config.appClientId.isBlank()) throw ViewerApiError.Network(IllegalStateException("config without login"))
        if (config.issuer.trimEnd('/') != session.endpoints.issuer.trimEnd('/') || config.appClientId != session.clientId) {
            XLog.i(getLog("refresh", "The server names another issuer or app client"))
            endLocked(AuthMessage.SESSION_EXPIRED)
            throw ViewerApiError.Unauthorized()
        }
        val sentAtMs = clock()
        val tokens = try {
            oidc.refresh(session.endpoints, session.clientId, refreshToken)
        } catch (error: OidcError) {
            if (!RefreshPolicy.endsTheSession(error)) {
                XLog.w(getLog("refresh", "Session kept: ${error.message}"))
                throw ViewerApiError.Network(error)
            }
            XLog.i(getLog("refresh", "Refresh token refused: ${error.message}"))
            endLocked(AuthMessage.SESSION_EXPIRED)
            throw ViewerApiError.Unauthorized()
        }
        val lifetimeMs = RefreshPolicy.lifetimeMs(tokens.expiresInSec)
        val refreshed = session.copy(
            accessToken = tokens.accessToken,
            accessExpiresAtMs = sentAtMs + lifetimeMs,
            accessLifetimeMs = lifetimeMs,
            refreshToken = tokens.refreshToken ?: refreshToken,
            displayName = IdTokenClaims.displayName(tokens.idToken) ?: session.displayName
        )
        // The refresh token this replaces no longer works, so the new one is kept in memory even when the store cannot be written.
        saveQuietly(loadLocked().copy(session = refreshed))
        mutableState.value = AuthState.LoggedIn(refreshed.serverBaseUrl, refreshed.displayName)
        return refreshed
    }

    private suspend fun endIfCurrent(accessToken: String, message: AuthMessage) {
        mutex.withLock { if (loadLocked().session?.accessToken == accessToken) endLocked(message) }
    }

    private suspend fun completeLoginLocked(redirect: AuthRedirect): LoginResult {
        val auth = loadLocked()
        val pending = auth.pending ?: return LoginResult.IGNORED
        val code = when (redirect) {
            is AuthRedirect.Code -> if (redirect.redirectUri == redirectUriOf(pending)) redirect else return LoginResult.IGNORED
            is AuthRedirect.Denied -> if (answers(pending, redirect.redirectUri, redirect.state)) null else return LoginResult.IGNORED
            AuthRedirect.Logout, AuthRedirect.NotOurs -> return LoginResult.IGNORED
        }
        saveQuietly(auth.copy(pending = null))
        if (clock() - pending.createdAtMs > PENDING_LIFETIME_MS || (code != null && code.state != pending.state)) {
            settleLocked(AuthMessage.LOGIN_FAILED)
            return LoginResult.FAILED
        }
        if (code == null) {
            settleLocked(AuthMessage.LOGIN_CANCELLED)
            return LoginResult.CANCELLED
        }

        mutableState.value = AuthState.CompletingLogin
        val sentAtMs = clock()
        val tokens = oidc.exchangeCode(pending.endpoints, pending.clientId, code.code, pending.codeVerifier, code.redirectUri)
        return withContext(NonCancellable) { storeLoginLocked(pending, tokens, sentAtMs, replaced = auth.session) }
    }

    /** Issued tokens that cannot be stored are revoked, and so is the refresh token of the session the login [replaced]. */
    private suspend fun storeLoginLocked(pending: PendingLogin, tokens: TokenSet, sentAtMs: Long, replaced: Session?): LoginResult {
        val lifetimeMs = RefreshPolicy.lifetimeMs(tokens.expiresInSec)
        val session = Session(
            serverBaseUrl = pending.serverBaseUrl,
            clientId = pending.clientId,
            endpoints = pending.endpoints,
            accessToken = tokens.accessToken,
            accessExpiresAtMs = sentAtMs + lifetimeMs,
            accessLifetimeMs = lifetimeMs,
            refreshToken = tokens.refreshToken,
            displayName = IdTokenClaims.displayName(tokens.idToken) ?: oidc.userName(pending.endpoints, tokens.accessToken)
        )
        try {
            save(StoredAuth(session = session))
        } catch (cause: Exception) {
            revokeLater(pending.endpoints, pending.clientId, tokens.refreshToken)
            throw cause
        }
        mutableState.value = AuthState.LoggedIn(session.serverBaseUrl, session.displayName)
        if (replaced != null && replaced.refreshToken != session.refreshToken) revokeLater(replaced.endpoints, replaced.clientId, replaced.refreshToken)
        XLog.i(getLog("completeLogin", "Logged in, access token valid for ${tokens.expiresInSec} s"))
        return LoginResult.SUCCESS
    }

    /**
     * As [readLocked]; a session or pending login for another server than the one the app is paired with ends first. A record read from
     * the store is published only once it is known to stay, so such a session never shows as logged in.
     */
    private suspend fun loadLocked(): StoredAuth {
        val fresh = stored == null
        val auth = readLocked()
        if (fresh && stored != null) mutableState.value = auth.session?.let { AuthState.LoggedIn(it.serverBaseUrl, it.displayName) } ?: AuthState.LoggedOut(null)
        return auth
    }

    /** An empty record, not remembered, while the Keystore cannot open the stored one. [loadLocked] publishes what it reads. */
    private suspend fun readLocked(): StoredAuth {
        stored?.let { return it }
        val auth = try {
            store.read()
        } catch (cause: KeyUnavailableException) {
            if (mutableState.value == AuthState.Loading) mutableState.value = AuthState.LoggedOut(null)
            return StoredAuth()
        }
        stored = auth
        return auth
    }

    /** After a login that did not complete: a session that is still stored stays logged in. */
    private fun settleLocked(message: AuthMessage) {
        val session = stored?.session
        mutableState.value = if (session != null) AuthState.LoggedIn(session.serverBaseUrl, session.displayName) else AuthState.LoggedOut(message)
    }

    /** Clears the store and logs out with [message], also when the caller is cancelled. The refresh token is revoked; no browser opens. */
    private suspend fun endLocked(message: AuthMessage?) = withContext(NonCancellable) {
        val session = readLocked().session
        saveQuietly(StoredAuth())
        mutableState.value = AuthState.LoggedOut(message)
        XLog.i(getLog("endLocked", "Logged out: ${message ?: "by the user"}"))
        if (session != null) revokeLater(session.endpoints, session.clientId, session.refreshToken)
    }

    /** Best effort, in the session's scope: a failure is only logged by [OidcClient.revoke]. */
    private fun revokeLater(endpoints: OidcEndpoints, clientId: String, refreshToken: String?) {
        if (refreshToken == null) return
        scope.launch { withTimeoutOrNull(REVOKE_TIMEOUT_MS) { oidc.revoke(endpoints, clientId, refreshToken) } }
    }

    /** Throws when the store cannot be written; [stored] then stays as it was. */
    private suspend fun save(value: StoredAuth) {
        store.write(value)
        stored = value
    }

    /** [value] replaces [stored] once the write has ended, even when it failed: calls outside the lock never see it before the store. */
    private suspend fun saveQuietly(value: StoredAuth) {
        try {
            store.write(value)
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            XLog.w(getLog("saveQuietly", "Not stored: ${cause.javaClass.simpleName}"))
        } finally {
            stored = value
        }
    }

    private companion object {
        const val PENDING_LIFETIME_MS = 10 * 60_000L
        const val REVOKE_TIMEOUT_MS = 5_000L
    }
}
