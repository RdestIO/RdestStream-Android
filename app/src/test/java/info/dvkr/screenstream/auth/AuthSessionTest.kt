package info.dvkr.screenstream.auth

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.identity.AppIdentity
import info.dvkr.screenstream.identity.RecordedRequest
import info.dvkr.screenstream.identity.TestHttpServer
import info.dvkr.screenstream.identity.TestResponse
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.viewer.ViewerApi
import info.dvkr.screenstream.viewer.ViewerApiError
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.security.KeyStoreException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthSessionTest {

    private val dir = Files.createTempDirectory("auth-session").toFile()
    private val file = File(dir, "auth_session.preferences_pb")
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val uris = AuthRedirectUris("pl.rdest.screenstream.dev")
    private val headers = AppHeaders(AppIdentity("1.12.0", 42, 30, "11", "Bullitt", "S62 Pro").headers(), pairedServer = { "http://127.0.0.1" }) { null }
    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, cause -> uncaught += cause })
    private val storeJobs = CopyOnWriteArrayList<Job>()

    // The test server is plain http, which only the debug policy lets through.
    private val debug = ServerUrlPolicy(allowHttp = true)

    @Volatile private var now = 1_000_000_000L
    @Volatile private var appClientId = "app"
    @Volatile private var configIssuer: String? = null
    @Volatile private var configAnswer: (() -> TestResponse)? = null
    @Volatile private var keyUnavailable = false
    @Volatile private var sealing: Pair<CountDownLatch, CountDownLatch>? = null
    @Volatile private var failSeal = false
    @Volatile private var tokenHold: Pair<CountDownLatch, CountDownLatch>? = null
    @Volatile private var idTokenClaims = """{"sub":"1"}"""
    @Volatile private var userinfo: () -> TestResponse =
        { json(200, """{"sub":"1","email":"jan@example.com","name":"Jan Kowalski","preferred_username":"jan"}""") }
    @Volatile private var codeAnswer: (() -> TestResponse)? = null
    @Volatile private var refreshAnswer: (() -> TestResponse)? = null
    @Volatile private var streamsAnswer: (() -> TestResponse)? = null
    @Volatile private var clockRead: CountDownLatch? = null
    private var validRefreshToken = "R1"
    private var generation = 1

    private val server = TestHttpServer { r ->
        when (r.target) {
            "/api/v1/config" -> configAnswer?.invoke() ?: json(200, """{"issuer":"${configIssuer ?: base}","client_id":"web","app_client_id":"$appClientId"}""")
            "/api/v1/streams" -> streamsAnswer?.invoke() ?: json(200, """{"streams":[]}""")
            "/.well-known/openid-configuration" -> json(200, discovery())
            "/oauth/v2/token" -> token(form(r))
            "/oidc/v1/userinfo" -> userinfo()
            "/oauth/v2/revoke" -> TestResponse(200, ByteArray(0))
            else -> TestResponse(404)
        }
    }
    private val base: String
        get() = server.baseUrl

    private lateinit var dataStore: DataStore<Preferences>
    private var store = newStore()
    private var session = newSession()

    private fun newStore(): AuthStore {
        val job = SupervisorJob().also { storeJobs += it }
        dataStore = AuthStore.dataStore(CoroutineScope(Dispatchers.IO + job)) { file }
        return AuthStore(dataStore, HeldSeal(AesGcmBox { if (keyUnavailable) throw KeyStoreException("Keystore busy") else key }))
    }

    /** While [sealing] is set, a seal counts down its first latch and waits for its second. */
    private inner class HeldSeal(private val box: SecretBox) : SecretBox {
        override fun seal(plain: ByteArray): ByteArray {
            sealing?.let { (entered, release) -> entered.countDown(); release.await(5, TimeUnit.SECONDS) }
            check(!failSeal) { "disk full" }
            return box.seal(plain)
        }

        override fun open(sealed: ByteArray): ByteArray? = box.open(sealed)
    }

    private fun newSession() = AuthSession(store, OidcClient(policy = debug), ViewerApi(headers, debug), uris, sessionScope, policy = debug) {
        clockRead?.countDown()
        now
    }

    /** The process ends and starts again: the store's scope ends, a new store and session read the same file. */
    private suspend fun restart() {
        storeJobs.forEach { it.cancelAndJoin() }
        store = newStore(); session = newSession()
    }

    private fun json(status: Int, body: String) = TestResponse(status, body.encodeToByteArray())

    private fun discovery(issuer: String = base) = """{"issuer":"$issuer","authorization_endpoint":"$issuer/oauth/v2/authorize",
        |"token_endpoint":"$issuer/oauth/v2/token","end_session_endpoint":"$issuer/oidc/v1/end_session","revocation_endpoint":"$issuer/oauth/v2/revoke",
        |"userinfo_endpoint":"$issuer/oidc/v1/userinfo"}""".trimMargin()

    private fun idToken() = "eyJhbGciOiJSUzI1NiJ9." + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(idTokenClaims.encodeToByteArray()) + ".SIG-1"

    private fun tokens(access: String, refresh: String) =
        json(200, """{"access_token":"$access","token_type":"Bearer","expires_in":900,"refresh_token":"$refresh","id_token":"${idToken()}"}""")

    // As Zitadel answers: each refresh rotates the refresh token, and a spent or revoked one gets 400 invalid_request.
    @Synchronized
    private fun token(form: Map<String, String>): TestResponse {
        tokenHold?.let { (entered, release) -> entered.countDown(); release.await(5, TimeUnit.SECONDS) }
        return answerToken(form)
    }

    private fun answerToken(form: Map<String, String>): TestResponse = when (form["grant_type"]) {
        "authorization_code" -> codeAnswer?.invoke() ?: tokens("ACCESS-1", "R1")
        "refresh_token" -> refreshAnswer?.invoke() ?: if (form["refresh_token"] != validRefreshToken) {
            json(400, """{"error":"invalid_request","error_description":"Errors.User.RefreshToken.Invalid (OIDCS-SDs0j)"}""")
        } else {
            generation++
            validRefreshToken = "R$generation"
            tokens("ACCESS-$generation", "R$generation")
        }
        else -> json(400, """{"error":"unsupported_grant_type"}""")
    }

    /** The token endpoint holds its next answers until the second latch opens; the first opens when a request arrives. */
    private fun holdTokenAnswers(): Pair<CountDownLatch, CountDownLatch> = (CountDownLatch(1) to CountDownLatch(1)).also { tokenHold = it }

    private fun releaseTokenAnswers(release: CountDownLatch) {
        tokenHold = null
        release.countDown()
    }

    @Synchronized
    private fun revokeAllRefreshTokens() {
        validRefreshToken = ""
    }

    private fun form(r: RecordedRequest): Map<String, String> = r.body.decodeToString().split('&').filter { it.isNotEmpty() }
        .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }

    private fun query(url: String): Map<String, String> = URI(url).rawQuery.split('&')
        .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }

    private fun grants(type: String) = server.requests.filter { it.target == "/oauth/v2/token" && form(it)["grant_type"] == type }
    private fun revocations() = server.requests.filter { it.target == "/oauth/v2/revoke" }
    // The login server is `base` on 127.0.0.1: the redirect URI is keyed on that host.
    private val callback = "pl.rdest.screenstream.dev:/auth/callback/127.0.0.1"
    private fun redirect(open: BeginLogin.OpenBrowser, state: String = query(open.url).getValue("state")) = "$callback?code=c1&state=$state"
    private suspend fun begin(): BeginLogin.OpenBrowser = assertIs<BeginLogin.OpenBrowser>(session.beginLogin(base))
    private suspend fun login(): BeginLogin.OpenBrowser = begin().also { assertEquals(LoginResult.SUCCESS, session.completeLogin(redirect(it))) }
    private suspend fun stored(): StoredAuth = store.read()
    private suspend fun callWithAFailingFirstToken(): String =
        session.authorized { _, token -> if (token == "ACCESS-1") throw ViewerApiError.Unauthorized() else token }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val until = System.nanoTime() + 2_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < until) { "no $what within 2 s" }
            Thread.sleep(10)
        }
    }

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @AfterTest fun tearDown() = runBlocking {
        sessionScope.cancel()
        storeJobs.forEach { it.cancelAndJoin() }
        server.close()
        dir.deleteRecursively()
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    @Test fun aLoginOpensTheBrowserWithPkceAndCompletesOnTheRedirect() = runBlocking {
        val open = begin()
        val q = query(open.url)
        assertTrue(open.url.startsWith("$base/oauth/v2/authorize?"), open.url)
        assertEquals(
            mapOf("response_type" to "code", "client_id" to "app", "redirect_uri" to callback, "scope" to "openid profile email offline_access", "code_challenge_method" to "S256"),
            q - "state" - "code_challenge"
        )
        assertTrue(session.expects(redirect(open)))
        assertEquals(LoginResult.SUCCESS, session.completeLogin(redirect(open)))
        assertEquals(AuthState.LoggedIn(base, "jan"), session.state.value)
        val exchange = form(grants("authorization_code").single())
        assertEquals("c1", exchange["code"]); assertEquals(q["code_challenge"], Pkce.challenge(exchange.getValue("code_verifier")))
        assertEquals(callback, exchange["redirect_uri"])
        val saved = assertNotNull(stored().session)
        assertEquals("R1", saved.refreshToken); assertEquals(now + 900_000, saved.accessExpiresAtMs); assertEquals(900_000L, saved.accessLifetimeMs); assertNull(stored().pending)
    }

    @Test fun theIdTokenIsNeitherStoredNorPutInAnyAddressTheAppOpens() = runBlocking {
        val open = login()
        val record = assertNotNull(AesGcmBox { key }.open(Base64.Default.decode(assertNotNull(dataStore.data.first()[AuthStore.KEY])))).decodeToString()
        assertFalse(record.contains(idToken())); assertFalse(record.contains("SIG-1"))
        val jwt = Regex("""eyJ[A-Za-z0-9_-]*\.[A-Za-z0-9_-]*\.""")
        listOf(open.url, assertNotNull(session.logOut())).flatMap { listOf(it, URLDecoder.decode(it, "UTF-8")) }.forEach { url ->
            assertFalse(jwt.containsMatchIn(url), url); assertFalse(url.contains("ACCESS-1"), url)
        }
    }

    @Test fun theNameComesFromUserinfoAskedWithTheNewAccessToken() = runBlocking {
        login()
        assertEquals("Bearer ACCESS-1", server.requests.single { it.target == "/oidc/v1/userinfo" }.headers["authorization"])
        assertEquals("jan", stored().session?.displayName)
    }

    @Test fun aNameInTheIdTokenIsUsedWithoutUserinfo() = runBlocking {
        idTokenClaims = """{"sub":"1","name":"Jan Kowalski"}"""
        login()
        assertEquals(AuthState.LoggedIn(base, "Jan Kowalski"), session.state.value); assertTrue(server.requests.none { it.target == "/oidc/v1/userinfo" })
    }

    @Test fun aUserinfoFailureKeepsTheLoginWithoutAName() = runBlocking {
        userinfo = { json(500, "{}") }
        login()
        assertEquals(AuthState.LoggedIn(base, null), session.state.value); assertEquals("R1", stored().session?.refreshToken); assertNull(stored().session?.displayName)
    }

    @Test fun aServerWithoutAppLoginOffersNone() = runBlocking {
        appClientId = ""
        assertEquals(BeginLogin.NotSupported, session.beginLogin(base))
        assertTrue(server.requests.none { it.target == "/.well-known/openid-configuration" }); assertEquals(StoredAuth(), stored())
    }

    @Test fun anUnreachableServerFailsTheStart() = runBlocking {
        server.resetConnections()
        assertIs<ViewerApiError.Network>(assertIs<BeginLogin.Failed>(session.beginLogin(base)).error); assertEquals(StoredAuth(), stored())
    }

    @Test fun aRedirectAfterAProcessRestartCompletesTheLogin() = runBlocking {
        val open = begin()
        storeJobs.forEach { it.cancelAndJoin() }
        store = newStore(); session = newSession()
        assertEquals(LoginResult.SUCCESS, session.completeLogin(redirect(open)))
        assertEquals(AuthState.LoggedIn(base, "jan"), session.state.value)
    }

    @Test fun aSecondRedirectWithTheSameStateIsIgnored() = runBlocking {
        val open = login()
        assertEquals(LoginResult.IGNORED, session.completeLogin(redirect(open)))
        assertEquals(1, grants("authorization_code").size); assertEquals(AuthState.LoggedIn(base, "jan"), session.state.value)
    }

    @Test fun aRedirectWithAnotherStateIsRefused() = runBlocking {
        val open = begin()
        assertEquals(LoginResult.FAILED, session.completeLogin(redirect(open, state = "x" + query(open.url).getValue("state"))))
        assertEquals(AuthState.LoggedOut(AuthMessage.LOGIN_FAILED), session.state.value); assertTrue(grants("authorization_code").isEmpty())
        assertEquals(LoginResult.IGNORED, session.completeLogin(redirect(open))); assertEquals(StoredAuth(), stored())
    }

    @Test fun aRefusalWithoutTheLoginsStateIsIgnored() = runBlocking {
        val open = begin()
        listOf("$callback?error=access_denied&state=other", "$callback?error=access_denied")
            .forEach { assertEquals(LoginResult.IGNORED, session.completeLogin(it), it) }
        assertEquals(AuthState.LoggedOut(null), session.state.value)
        assertEquals(LoginResult.SUCCESS, session.completeLogin(redirect(open)))
    }

    @Test fun aCancelledLoginLeavesTheAppLoggedOut() = runBlocking {
        val open = begin()
        assertEquals(LoginResult.CANCELLED, session.completeLogin("$callback?error=access_denied&state=${query(open.url).getValue("state")}"))
        assertEquals(AuthState.LoggedOut(AuthMessage.LOGIN_CANCELLED), session.state.value)
        assertEquals(LoginResult.IGNORED, session.completeLogin(redirect(open))); assertTrue(grants("authorization_code").isEmpty()); assertEquals(StoredAuth(), stored())
        session.clearMessage(); assertEquals(AuthState.LoggedOut(null), session.state.value)
    }

    @Test fun aLoginOlderThanTenMinutesIsRefused() = runBlocking {
        val open = begin()
        now += 10 * 60_000 + 1
        assertEquals(LoginResult.FAILED, session.completeLogin(redirect(open)))
        assertEquals(AuthState.LoggedOut(AuthMessage.LOGIN_FAILED), session.state.value); assertTrue(grants("authorization_code").isEmpty()); assertEquals(StoredAuth(), stored())
    }

    @Test fun aFailedCodeExchangeSpendsTheLogin() = runBlocking {
        codeAnswer = { json(400, """{"error":"invalid_grant"}""") }
        val open = begin()
        assertEquals(LoginResult.FAILED, session.completeLogin(redirect(open)))
        assertEquals(AuthState.LoggedOut(AuthMessage.LOGIN_FAILED), session.state.value)
        codeAnswer = null
        assertEquals(LoginResult.IGNORED, session.completeLogin(redirect(open))); assertEquals(1, grants("authorization_code").size); assertEquals(StoredAuth(), stored())
    }

    @Test fun anAddressThatAnswersNoLoginKeepsThePendingLogin() = runBlocking {
        val open = begin()
        val state = query(open.url).getValue("state")
        listOf(null, "", "pl.rdest.screenstream.dev:/auth/logout", "pl.rdest.screenstream.dev:/auth/logout?state=$state", "$callback?state=$state",
            "https://evil.example/auth?code=c1&state=$state")
            .forEach { assertEquals(LoginResult.IGNORED, session.completeLogin(it), "$it") }
        assertEquals(LoginResult.SUCCESS, session.completeLogin(redirect(open)))
    }

    @Test fun aRedirectHandedOverInTheBackgroundCompletesTheLogin() = runBlocking {
        val open = begin()
        session.onRedirect("$callback?code=%zz")
        session.onRedirect(redirect(open))
        waitFor("login") { session.state.value == AuthState.LoggedIn(base, "jan") }
    }

    @Test fun theBearerTokenGoesWithTheSessionsServerOnly() = runBlocking {
        assertEquals(LoginResult.SUCCESS, session.completeLogin(redirect(assertIs<BeginLogin.OpenBrowser>(session.beginLogin(" $base/ ")))))
        assertEquals(base to "ACCESS-1", session.authorized { s, t -> s to t })
        session.authorized { s, t -> ViewerApi(headers, ServerUrlPolicy(allowHttp = true)).streams(s, t) }
        assertEquals("Bearer ACCESS-1", server.requests.single { it.target == "/api/v1/streams" }.headers["authorization"])
    }

    @Test fun withoutASessionNoCallIsMade() = runBlocking {
        var called = false
        assertFailsWith<ViewerApiError.Unauthorized> { session.authorized { _, _ -> called = true } }
        assertFalse(called)
    }

    @Test fun twoConcurrent401sCauseOneRefresh() = runBlocking {
        login()
        val both401 = CountDownLatch(2)
        val results = (1..2).map {
            async(Dispatchers.IO) {
                session.authorized { _, token ->
                    if (token == "ACCESS-1") {
                        both401.countDown(); assertTrue(both401.await(5, TimeUnit.SECONDS), "the two calls did not overlap")
                        throw ViewerApiError.Unauthorized()
                    }
                    token
                }
            }
        }.awaitAll()
        assertEquals(listOf("ACCESS-2", "ACCESS-2"), results); assertEquals(1, server.requests.count { it.body.decodeToString().contains("grant_type=refresh_token") })
    }

    @Test fun twoConcurrentRefreshesBeforeTheCallSendOneRequest() = runBlocking {
        login()
        now = assertNotNull(stored().session).accessExpiresAtMs - 30_000
        val (entered, release) = holdTokenAnswers()
        val first = async(Dispatchers.IO) { session.authorized { _, token -> token } }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        // The second call reads the clock just before it asks for the lock, holding the token the first one is replacing.
        val secondRefreshes = CountDownLatch(1).also { clockRead = it }
        val second = async(Dispatchers.IO) { session.authorized { _, token -> token } }
        assertTrue(secondRefreshes.await(5, TimeUnit.SECONDS))
        releaseTokenAnswers(release)
        assertEquals(listOf("ACCESS-2", "ACCESS-2"), listOf(first.await(), second.await()))
        assertEquals(listOf("R1"), grants("refresh_token").map { form(it)["refresh_token"] })
    }

    @Test fun aCancelledCallStillStoresTheRotatedRefreshToken() = runBlocking {
        login()
        val (entered, release) = holdTokenAnswers()
        val caller = launch(Dispatchers.IO) { callWithAFailingFirstToken() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        caller.cancel()
        releaseTokenAnswers(release)
        caller.join()
        assertEquals("R2", stored().session?.refreshToken)
        now = assertNotNull(stored().session).accessExpiresAtMs
        assertEquals("ACCESS-3", session.authorized { _, token -> token })
        assertEquals(listOf("R1", "R2"), grants("refresh_token").map { form(it)["refresh_token"] })
    }

    @Test fun aCancelledLogoutStillEndsTheSession() = runBlocking {
        login()
        val (entered, release) = holdTokenAnswers()
        val refreshing = async(Dispatchers.IO) { callWithAFailingFirstToken() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val logoutCalled = CountDownLatch(1)
        val logout = launch(Dispatchers.IO) {
            logoutCalled.countDown()
            session.logOut()
        }
        // Nothing suspends between the latch and the logout's hand-over to the session's scope: the caller goes while it waits for the lock.
        assertTrue(logoutCalled.await(5, TimeUnit.SECONDS))
        logout.cancel()
        releaseTokenAnswers(release)
        assertEquals("ACCESS-2", refreshing.await())
        waitFor("logout") { session.state.value == AuthState.LoggedOut(null) }
        assertEquals(StoredAuth(), stored())
        waitFor("revocation") { revocations().isNotEmpty() }
        assertEquals("R2", form(revocations().single())["token"])
    }

    @Test fun aLoginCancelledWhileCompletingEndsLoggedOut() = runBlocking {
        val open = begin()
        val (entered, release) = holdTokenAnswers()
        val completing = launch(Dispatchers.IO) { session.completeLogin(redirect(open)) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertEquals(AuthState.CompletingLogin, session.state.value)
        completing.cancel()
        completing.join()
        releaseTokenAnswers(release)
        assertEquals(AuthState.LoggedOut(AuthMessage.LOGIN_FAILED), session.state.value); assertEquals(StoredAuth(), stored())
    }

    @Test fun tokensIssuedButNotStoredAreRevoked() = runBlocking {
        val open = begin()
        failSeal = true
        assertEquals(LoginResult.FAILED, session.completeLogin(redirect(open)))
        assertEquals(AuthState.LoggedOut(AuthMessage.LOGIN_FAILED), session.state.value)
        waitFor("revocation") { revocations().isNotEmpty() }
        assertEquals("R1", form(revocations().single())["token"])
    }

    @Test fun aTokenLifetimeIsKeptBetweenHalfAMinuteAndADay() = runBlocking {
        codeAnswer = { json(200, """{"access_token":"ACCESS-1","token_type":"Bearer","expires_in":5,"refresh_token":"R1"}""") }
        login()
        assertEquals(30_000L, stored().session?.accessLifetimeMs); assertEquals(now + 30_000, stored().session?.accessExpiresAtMs)
        now += 15_000
        refreshAnswer = { json(200, """{"access_token":"ACCESS-2","token_type":"Bearer","expires_in":${Long.MAX_VALUE / 10},"refresh_token":"R2"}""") }
        assertEquals("ACCESS-2", session.authorized { _, token -> token })
        assertEquals(86_400_000L, stored().session?.accessLifetimeMs); assertEquals(now + 86_400_000, stored().session?.accessExpiresAtMs)
    }

    // The refresh comes in the token's second half when it lives less than twice the minute of slack, not at every call.
    @Test fun aShortLivedTokenIsNotRefreshedAtEveryCall() = runBlocking {
        codeAnswer = { json(200, """{"access_token":"ACCESS-1","token_type":"Bearer","expires_in":60,"refresh_token":"R1"}""") }
        login()
        repeat(3) { assertEquals("ACCESS-1", session.authorized { _, token -> token }) }
        assertTrue(grants("refresh_token").isEmpty())
        now += 30_000
        assertEquals("ACCESS-2", session.authorized { _, token -> token })
    }

    @Test fun callsWaitingForARefreshGetItsResultWithoutSpendingTheTokenAgain() = runBlocking {
        login()
        val all401 = CountDownLatch(5)
        val results = (1..5).map {
            async(Dispatchers.IO) {
                session.authorized { _, token ->
                    if (token == "ACCESS-1") {
                        all401.countDown(); all401.await(2, TimeUnit.SECONDS)
                        throw ViewerApiError.Unauthorized()
                    }
                    token
                }
            }
        }.awaitAll()
        assertEquals(List(5) { "ACCESS-2" }, results); assertEquals(listOf("R1"), grants("refresh_token").map { form(it)["refresh_token"] })
    }

    @Test fun aRotatedRefreshTokenIsStoredBeforeTheNewAccessTokenIsUsed() = runBlocking {
        login()
        val seen = session.authorized { _, token -> if (token == "ACCESS-1") throw ViewerApiError.Unauthorized() else token to stored().session?.refreshToken }
        assertEquals("ACCESS-2" to "R2", seen)
    }

    @Test fun aCallDuringTheRefreshKeepsTheOldTokenUntilTheNewRefreshTokenIsStored() = runBlocking {
        login()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        sealing = entered to release
        val refreshing = async(Dispatchers.IO) { callWithAFailingFirstToken() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val during = session.authorized { _, token -> token }
        sealing = null; release.countDown()
        assertEquals("ACCESS-1", during); assertEquals("ACCESS-2", refreshing.await()); assertEquals("R2", stored().session?.refreshToken)
    }

    @Test fun eachRefreshSpendsTheLatestRefreshToken() = runBlocking {
        login()
        repeat(2) { now = assertNotNull(stored().session).accessExpiresAtMs; assertEquals("ACCESS-${it + 2}", session.authorized { _, token -> token }) }
        assertEquals(listOf("R1", "R2"), grants("refresh_token").map { form(it)["refresh_token"] })
        assertEquals("R3", stored().session?.refreshToken); assertEquals(AuthState.LoggedIn(base, "jan"), session.state.value)
    }

    @Test fun aTokenInItsLastMinuteIsRefreshedBeforeTheCall() = runBlocking {
        login()
        now = assertNotNull(stored().session).accessExpiresAtMs - 30_000
        assertEquals("ACCESS-2", session.authorized { _, token -> token }); assertEquals(1, grants("refresh_token").size)
    }

    @Test fun a401AfterTheRefreshLogsOut() = runBlocking {
        login()
        assertFailsWith<ViewerApiError.Unauthorized> { session.authorized<Unit> { _, _ -> throw ViewerApiError.Unauthorized() } }
        assertEquals(AuthState.LoggedOut(AuthMessage.SESSION_EXPIRED), session.state.value); assertEquals(StoredAuth(), stored())
    }

    @Test fun aRejectedRefreshLogsOut() = runBlocking {
        login()
        refreshAnswer = { json(400, """{"error":"invalid_grant"}""") }
        assertFailsWith<ViewerApiError.Unauthorized> { callWithAFailingFirstToken() }
        assertEquals(AuthState.LoggedOut(AuthMessage.SESSION_EXPIRED), session.state.value); assertEquals(StoredAuth(), stored())
    }

    @Test fun aRefreshTokenThatWasRevokedOrSpentLogsOut() = runBlocking {
        login()
        revokeAllRefreshTokens()
        assertFailsWith<ViewerApiError.Unauthorized> { callWithAFailingFirstToken() }
        assertEquals(AuthState.LoggedOut(AuthMessage.SESSION_EXPIRED), session.state.value); assertEquals(StoredAuth(), stored())
        assertEquals(listOf("R1"), grants("refresh_token").map { form(it)["refresh_token"] })
    }

    @Test fun aRefreshThatFailsOnTheNetworkKeepsTheSession() = runBlocking {
        login()
        listOf(json(503, "{}"), json(500, "{}"), json(429, "{}"), json(404, "{}"), TestResponse(200, "<html>portal</html>".encodeToByteArray(), "text/html")).forEach { answer ->
            refreshAnswer = { answer }
            assertFailsWith<ViewerApiError.Network>("${answer.status}") { callWithAFailingFirstToken() }
        }
        server.resetConnections()
        assertFailsWith<ViewerApiError.Network> { callWithAFailingFirstToken() }
        assertEquals(AuthState.LoggedIn(base, "jan"), session.state.value); assertEquals("R1", stored().session?.refreshToken)
    }

    @Test fun aTokenEndpointRefusalThatIsNotARejectedGrantKeepsTheSession() = runBlocking {
        login()
        listOf(
            TestResponse(400, "<html>Bad Request</html>".encodeToByteArray(), "text/html"), json(400, """{"message":"invalid_grant"}"""),
            json(401, """{"error":"invalid_client"}"""), json(400, """{"error":"unauthorized_client"}""")
        ).forEach { answer ->
            refreshAnswer = { answer }
            assertFailsWith<ViewerApiError.Network>(answer.body.decodeToString()) { callWithAFailingFirstToken() }
        }
        assertEquals(AuthState.LoggedIn(base, "jan"), session.state.value); assertEquals("R1", stored().session?.refreshToken)
    }

    @Test fun aServerThatNamesAnotherIssuerEndsTheSessionWithoutSendingTheRefreshToken() = runBlocking {
        login()
        configIssuer = "https://other.example"
        assertFailsWith<ViewerApiError.Unauthorized> { callWithAFailingFirstToken() }
        assertEquals(AuthState.LoggedOut(AuthMessage.SESSION_EXPIRED), session.state.value); assertTrue(grants("refresh_token").isEmpty()); assertEquals(StoredAuth(), stored())
    }

    @Test fun theIssuerIsAskedAtEachRefreshAndATrailingSlashIsTheSameIssuer() = runBlocking {
        login()
        configIssuer = "$base/"
        assertEquals("ACCESS-2", callWithAFailingFirstToken())
        assertEquals(2, server.requests.count { it.target == "/api/v1/config" })
    }

    @Test fun aConfigThatCannotBeReadKeepsTheSession() = runBlocking {
        login()
        listOf(
            json(503, "{}"), json(404, "{}"), TestResponse(200, "<html/>".encodeToByteArray(), "text/html"), json(200, "{}"),
            json(200, """{"issuer":"","client_id":"web","app_client_id":"app"}""")
        ).forEach { answer ->
            configAnswer = { answer }
            assertFailsWith<ViewerApiError.Network>("${answer.status} ${answer.body.decodeToString()}") { callWithAFailingFirstToken() }
        }
        assertEquals(AuthState.LoggedIn(base, "jan"), session.state.value); assertTrue(grants("refresh_token").isEmpty())
    }

    @Test fun aKeystoreFailureWhileReadingKeepsTheSessionForTheNextRead() = runBlocking {
        login()
        storeJobs.forEach { it.cancelAndJoin() }
        store = newStore(); session = newSession()
        keyUnavailable = true
        session.load()
        assertEquals(AuthState.LoggedOut(null), session.state.value)
        assertFailsWith<ViewerApiError.Unauthorized> { session.authorized { _, token -> token } }
        keyUnavailable = false
        session.load()
        assertEquals(AuthState.LoggedIn(base, "jan"), session.state.value); assertEquals("ACCESS-1", session.authorized { _, token -> token })
    }

    @Test fun aBlockedAccountLogsOutWithItsReason() = runBlocking {
        login()
        assertFailsWith<ViewerApiError.AccountBlocked> { session.authorized<Unit> { _, _ -> throw ViewerApiError.AccountBlocked() } }
        assertEquals(AuthState.LoggedOut(AuthMessage.ACCOUNT_BLOCKED), session.state.value); assertTrue(grants("refresh_token").isEmpty()); assertEquals(StoredAuth(), stored())
    }

    // N1 (a): the redirect URI is keyed on the server the app logs in to, never on the identity provider its config names. A login server
    // naming another server's provider sends a redirect URI that provider has not registered, so the provider refuses the login.
    @Test fun aLoginServerNamingAnotherServersIssuerSendsARedirectUriKeyedOnItsOwnHost() = runBlocking {
        val open = assertIs<BeginLogin.OpenBrowser>(session.beginLogin(base.replace("127.0.0.1", "localhost")))
        assertTrue(open.url.startsWith("$base/oauth/v2/authorize?"), open.url)
        assertEquals("pl.rdest.screenstream.dev:/auth/callback/localhost", query(open.url)["redirect_uri"])
    }

    @Test fun anIssuerOnAnotherHostLeavesTheRedirectUriOnTheLoginServer() = runBlocking {
        lateinit var issuerBase: String
        TestHttpServer { r -> if (r.target == "/.well-known/openid-configuration") json(200, discovery(issuerBase)) else TestResponse(404) }.use { issuer ->
            issuerBase = "http://localhost:${issuer.port}"
            configIssuer = issuerBase
            val open = begin()
            assertTrue(open.url.startsWith("$issuerBase/oauth/v2/authorize?"), open.url)
            assertEquals(callback, query(open.url)["redirect_uri"])
        }
    }

    // N1 (b): a code or a refusal counts only on the pending login's redirect URI, the whole of it. On another host's path (where the
    // provider a login server forwarded to returns it), on the bare `…:/auth` of earlier versions or on any variant of the path, it is
    // refused before any token request and the login stays pending.
    @Test fun aReturnOnAnyOtherRedirectUriIsRefusedBeforeATokenRequest() = runBlocking {
        val open = begin()
        val state = query(open.url).getValue("state")
        listOf(
            "pl.rdest.screenstream.dev:/auth/callback/stream.example.com", "pl.rdest.screenstream.dev:/auth/callback/localhost",
            "pl.rdest.screenstream.dev:/auth", "pl.rdest.screenstream.dev:/auth/", "pl.rdest.screenstream.dev:/auth/callback",
            "pl.rdest.screenstream.dev:/auth/callback/", "$callback/", "$callback/x", "$callback.", "pl.rdest.screenstream.dev:/auth/callback/127%2E0.0.1",
            "pl.rdest.screenstream.dev:/auth/callback/127.0.0.10", "pl.rdest.screenstream:/auth/callback/127.0.0.1",
            "pl.rdest.screenstream.dev://127.0.0.1/auth/callback/127.0.0.1", "pl.rdest.screenstream.dev:/x/auth/callback/127.0.0.1"
        ).flatMap { listOf("$it?code=c1&state=$state", "$it?error=access_denied&state=$state") }.forEach { returned ->
            assertFalse(session.expects(returned), returned)
            assertEquals(LoginResult.IGNORED, session.completeLogin(returned), returned)
        }
        assertTrue(grants("authorization_code").isEmpty()); assertEquals(AuthState.LoggedOut(null), session.state.value); assertNotNull(stored().pending)
        assertEquals(LoginResult.SUCCESS, session.completeLogin(redirect(open)))
    }

    // N1 (d) for a server given by name: the return on its key, in lower case, completes the login; another spelling does not.
    @Test fun aServerGivenByNameCompletesOnlyOnItsOwnKey() = runBlocking {
        val open = assertIs<BeginLogin.OpenBrowser>(session.beginLogin(base.replace("127.0.0.1", "LocalHost")))
        val state = query(open.url).getValue("state")
        listOf("LocalHost", "LOCALHOST", "localhost.").forEach {
            assertEquals(LoginResult.IGNORED, session.completeLogin("pl.rdest.screenstream.dev:/auth/callback/$it?code=c1&state=$state"), it)
        }
        assertEquals(LoginResult.SUCCESS, session.completeLogin("pl.rdest.screenstream.dev:/auth/callback/localhost?code=c1&state=$state"))
        assertEquals("pl.rdest.screenstream.dev:/auth/callback/localhost", form(grants("authorization_code").single())["redirect_uri"])
    }

    // A redirect URI cannot carry an IPv6 literal (brackets are not allowed in its path): no login, and nothing is sent.
    @Test fun anIpv6ServerGetsNoLoginAndNoRequest() = runBlocking {
        listOf("http://[::1]:${server.port}", "http://[::ffff:127.0.0.1]:${server.port}").forEach {
            assertIs<Ipv6ServerException>(assertIs<BeginLogin.Failed>(session.beginLogin(it), it).error, it)
        }
        assertTrue(server.requests.isEmpty()); assertEquals(StoredAuth(), stored())
    }

    // An issuer without a host java.net.URI can read is refused by the OIDC client unsent.
    @Test fun anIssuerWithoutAReadableHostIsRefusedWithoutARequest() = runBlocking<Unit> {
        configIssuer = "http://auth_x.example.com"
        assertIs<OidcError.Protocol>(assertIs<BeginLogin.Failed>(session.beginLogin(base)).error)
        assertEquals(StoredAuth(), stored())
    }

    @Test fun aServerWithoutHttpsOffersNoLoginInARelease() = runBlocking {
        val release = AuthSession(store, OidcClient(), ViewerApi(headers), uris, sessionScope) { now }
        listOf("http://192.0.2.14:8080", "http://stream.example.com", base, "http://localhost:${base.substringAfterLast(':')}").forEach { address ->
            assertIs<InsecureServerException>(assertIs<BeginLogin.Failed>(release.beginLogin(address), address).error, address)
        }
        assertTrue(server.requests.isEmpty()); assertEquals(StoredAuth(), stored())
    }

    // m2: a debug build logs in over plain http wherever it pairs, not only on a loopback address.
    @Test fun aDebugSessionLogsInOverPlainHttpToAnyHost() = runBlocking {
        assertIs<BeginLogin.OpenBrowser>(session.beginLogin(base.replace("127.0.0.1", "localhost")))
        assertEquals(1, server.requests.count { it.target == "/api/v1/config" })
        Unit
    }

    // m1: as shipped, the session takes plain http to loopback for no secure server: no login starts and no bearer token leaves.
    @Test fun theShippedSessionRefusesPlainHttpEvenOnLoopback() = runBlocking {
        login()
        val requests = server.requests.size
        val shipped = AuthSession(store, OidcClient(policy = debug), ViewerApi(headers, debug), uris, sessionScope) { now }
        assertIs<InsecureServerException>(assertIs<BeginLogin.Failed>(shipped.beginLogin(base)).error)
        var called = false
        assertFailsWith<ViewerApiError.Unauthorized> { shipped.authorized { _, _ -> called = true } }
        assertFalse(called); assertEquals(requests, server.requests.size)
        assertEquals(AuthState.LoggedOut(AuthMessage.SESSION_EXPIRED), shipped.state.value)
    }

    @Test fun aReleaseSendsNoBearerTokenToASessionServerWithoutHttps() = runBlocking {
        val endpoints = OidcEndpoints(base, "$base/oauth/v2/authorize", "$base/oauth/v2/token", null, "$base/oauth/v2/revoke")
        store.write(StoredAuth(Session("http://192.0.2.14:8080", "app", endpoints, "ACCESS-1", now + 900_000, 900_000, "R1", "jan")))
        val release = AuthSession(store, OidcClient(), ViewerApi(headers), uris, sessionScope) { now }
        var called = false
        assertFailsWith<ViewerApiError.Unauthorized> { release.authorized { _, _ -> called = true } }
        assertFalse(called); assertEquals(AuthState.LoggedOut(AuthMessage.SESSION_EXPIRED), release.state.value); assertEquals(StoredAuth(), stored())
    }

    @Test fun aServerWithAnotherAppClientEndsTheSessionWithoutSendingTheRefreshToken() = runBlocking {
        login()
        appClientId = "other-app"
        assertFailsWith<ViewerApiError.Unauthorized> { callWithAFailingFirstToken() }
        assertEquals(AuthState.LoggedOut(AuthMessage.SESSION_EXPIRED), session.state.value); assertTrue(grants("refresh_token").isEmpty())
    }

    @Test fun aConfigWithoutAnAppClientKeepsTheSession() = runBlocking {
        login()
        appClientId = ""
        assertFailsWith<ViewerApiError.Network> { callWithAFailingFirstToken() }
        configAnswer = { json(200, """{"issuer":"$base","client_id":"web"}""") }
        assertFailsWith<ViewerApiError.Network> { callWithAFailingFirstToken() }
        assertEquals(AuthState.LoggedIn(base, "jan"), session.state.value); assertTrue(grants("refresh_token").isEmpty())
    }

    @Test fun a401WithoutTheServersErrorKeepsTheSession() = runBlocking {
        login()
        streamsAnswer = { TestResponse(401, "<html>Sign in to the Wi-Fi</html>".encodeToByteArray(), "text/html") }
        assertFailsWith<ViewerApiError.Unexpected> { session.authorized { s, t -> ViewerApi(headers, ServerUrlPolicy(allowHttp = true)).streams(s, t) } }
        assertEquals(AuthState.LoggedIn(base, "jan"), session.state.value); assertTrue(grants("refresh_token").isEmpty())
        assertEquals("R1", stored().session?.refreshToken)
    }

    @Test fun theServers401AfterTheRefreshEndsTheSession() = runBlocking {
        login()
        streamsAnswer = { json(401, """{"error":"invalid_token","message":"missing or invalid bearer token"}""") }
        assertFailsWith<ViewerApiError.Unauthorized> { session.authorized { s, t -> ViewerApi(headers, ServerUrlPolicy(allowHttp = true)).streams(s, t) } }
        assertEquals(AuthState.LoggedOut(AuthMessage.SESSION_EXPIRED), session.state.value); assertEquals(1, grants("refresh_token").size)
    }

    @Test fun aNewLoginRevokesTheRefreshTokenItReplaces() = runBlocking {
        login()
        codeAnswer = { tokens("ACCESS-9", "R9") }
        assertEquals(LoginResult.SUCCESS, session.completeLogin(redirect(begin())))
        assertEquals("R9", stored().session?.refreshToken)
        waitFor("revocation") { revocations().isNotEmpty() }
        assertEquals("R1", form(revocations().single())["token"])
    }

    @Test fun aLogoutWhileALoginIsPendingSpendsIt() = runBlocking {
        val open = begin()
        assertNull(session.logOut())
        assertEquals(AuthState.LoggedOut(null), session.state.value); assertEquals(StoredAuth(), stored())
        assertFalse(session.expects(redirect(open))); assertEquals(LoginResult.IGNORED, session.completeLogin(redirect(open)))
        assertTrue(grants("authorization_code").isEmpty())
    }

    @Test fun aUserLogoutEndsTheIdentityProviderSession() = runBlocking {
        login()
        val url = assertNotNull(session.logOut())
        assertTrue(url.startsWith("$base/oidc/v1/end_session?"), url)
        assertEquals(mapOf("client_id" to "app", "post_logout_redirect_uri" to "pl.rdest.screenstream.dev:/auth/logout"), query(url) - "state")
        assertEquals(43, query(url).getValue("state").length)
        assertEquals(AuthState.LoggedOut(null), session.state.value); assertEquals(StoredAuth(), stored())
        waitFor("revocation") { revocations().isNotEmpty() }
        assertEquals("R1", form(revocations().single())["token"])
    }

    @Test fun anAutomaticLogoutOpensNoBrowser() = runBlocking {
        login()
        refreshAnswer = { json(400, """{"error":"invalid_grant"}""") }
        assertFailsWith<ViewerApiError.Unauthorized> { callWithAFailingFirstToken() }
        waitFor("revocation") { revocations().isNotEmpty() }
        assertNull(session.logOut()); assertTrue(server.requests.none { it.target.startsWith("/oidc/v1/end_session") })
    }

    @Test fun theStateFollowsTheStoreFromTheFirstLoad() = runBlocking {
        assertEquals(AuthState.Loading, session.state.value)
        session.load()
        assertEquals(AuthState.LoggedOut(null), session.state.value); assertFalse(session.loggedIn.first())
        login()
        assertTrue(session.loggedIn.first())
        storeJobs.forEach { it.cancelAndJoin() }
        store = newStore(); session = newSession()
        session.load()
        assertEquals(AuthState.LoggedIn(base, "jan"), session.state.value)
    }

    @Test fun onlyAReturnWithThePendingLoginsStateIsExpected() = runBlocking {
        assertFalse(session.expects("$callback?code=c1&state=s"))
        val open = begin()
        val state = query(open.url).getValue("state")
        assertTrue(session.expects(redirect(open))); assertTrue(session.expects("$callback?error=access_denied&state=$state"))
        listOf(null, "", redirect(open, state = "x$state"), "$callback?error=access_denied", "$callback?error=access_denied&state=x",
            "$callback?state=$state", "https://evil.example/auth?code=c1&state=$state")
            .forEach { assertFalse(session.expects(it), "$it") }
        assertTrue(grants("authorization_code").isEmpty())
        assertEquals(LoginResult.SUCCESS, session.completeLogin(redirect(open)))
        assertFalse(session.expects(redirect(open)))
    }

    @Test fun aReturnAfterAProcessRestartIsExpected() = runBlocking {
        val open = begin()
        storeJobs.forEach { it.cancelAndJoin() }
        store = newStore(); session = newSession()
        assertTrue(session.expects(redirect(open))); assertEquals(AuthState.Loading, session.state.value)
    }

    // The app is logged out before the browser opens, so a logout return changes nothing and only brings the app back.
    @Test fun aLogoutReturnIsExpectedWhateverItsState() = runBlocking {
        listOf("pl.rdest.screenstream.dev:/auth/logout", "pl.rdest.screenstream.dev:/auth/logout?state=s").forEach { assertTrue(session.expects(it), it) }
        login()
        val state = query(assertNotNull(session.logOut())).getValue("state")
        storeJobs.forEach { it.cancelAndJoin() }
        store = newStore(); session = newSession()
        listOf("pl.rdest.screenstream.dev:/auth/logout?state=$state", "pl.rdest.screenstream.dev:/auth/logout?state=x$state").forEach { assertTrue(session.expects(it), it) }
        listOf("pl.rdest.screenstream.dev:/auth/logoutx", "pl.rdest.screenstream.dev://host/auth/logout", "pl.rdest.screenstream:/auth/logout")
            .forEach { assertFalse(session.expects(it), it) }
        assertEquals(LoginResult.IGNORED, session.completeLogin("pl.rdest.screenstream.dev:/auth/logout")); assertEquals(StoredAuth(), stored())
    }

    @Test fun checkingAReturnDoesNotWaitForATokenRequest() = runBlocking {
        login()
        val open = begin()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        sealing = entered to release
        val refreshing = async(Dispatchers.IO) { callWithAFailingFirstToken() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val expected = withTimeoutOrNull(2_000) { session.expects(redirect(open)) }
        sealing = null; release.countDown()
        assertEquals(true, expected); assertEquals("ACCESS-2", refreshing.await())
    }

    @Test fun aReturnIsNotExpectedWhileTheKeystoreCannotOpenTheSession() = runBlocking {
        val open = begin()
        storeJobs.forEach { it.cancelAndJoin() }
        store = newStore(); session = newSession()
        keyUnavailable = true
        assertFalse(session.expects(redirect(open)))
        keyUnavailable = false
        assertTrue(session.expects(redirect(open)))
    }

    @Test fun noSecretReachesTheLogTheStateOrAnError() {
        val failures = mutableListOf<Throwable>()
        lateinit var open: BeginLogin.OpenBrowser
        val lines = TestLogger.capture {
            runBlocking {
                open = begin()
                session.completeLogin("$callback?code=CODE-SECRET&state=${query(open.url).getValue("state")}")
                callWithAFailingFirstToken()
                refreshAnswer = { json(503, """{"error":"temporarily_unavailable"}""") }
                failures += assertFailsWith<ViewerApiError.Network> { session.authorized<Unit> { _, _ -> throw ViewerApiError.Unauthorized() } }
                refreshAnswer = { json(400, """{"error":"invalid_grant"}""") }
                failures += assertFailsWith<ViewerApiError.Unauthorized> { session.authorized<Unit> { _, _ -> throw ViewerApiError.Unauthorized() } }
                session.logOut()
            }
        }
        val verifier = form(grants("authorization_code").single()).getValue("code_verifier")
        val texts = lines + failures.map { it.stackTraceToString() } +
                listOf(open.toString(), AuthState.LoggedIn(base, "jan").toString(), BeginLogin.Failed(failures.first()).toString())
        listOf("ACCESS-1", "ACCESS-2", idToken(), "CODE-SECRET", verifier, query(open.url).getValue("state"))
            .forEach { secret -> assertTrue(texts.none { it.contains(secret) }, secret) }
        assertTrue(texts.none { Regex("""\bR\d\b""").containsMatchIn(it) }, texts.joinToString("\n"))
        assertFalse(AuthState.LoggedIn(base, "jan").toString().contains("jan"))
    }
}
