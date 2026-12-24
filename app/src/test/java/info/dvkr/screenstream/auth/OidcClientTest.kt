package info.dvkr.screenstream.auth

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.identity.RecordedRequest
import info.dvkr.screenstream.identity.TestHttpServer
import info.dvkr.screenstream.identity.TestResponse
import info.dvkr.screenstream.upload.TestLogger
import kotlinx.coroutines.runBlocking
import java.net.URLDecoder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OidcClientTest {

    @Volatile private var discovery: () -> String = { discoveryJson() }
    @Volatile private var token: (grantType: String) -> TestResponse = { grantType ->
        when (grantType) {
            "authorization_code" -> json(200, """{"access_token":"ACCESS-1","token_type":"Bearer","expires_in":43199,"refresh_token":"R1","id_token":"ID-1"}""")
            "refresh_token" -> json(200, """{"access_token":"ACCESS-2","token_type":"Bearer","expires_in":43199,"refresh_token":"R2","id_token":"ID-2"}""")
            else -> json(400, """{"error":"unsupported_grant_type"}""")
        }
    }
    @Volatile private var revocation: () -> TestResponse = { TestResponse(200, ByteArray(0)) }
    @Volatile private var userinfo: () -> TestResponse = { json(200, """{"sub":"1","email":"j@example.com","name":"Jan Kowalski","preferred_username":"jan"}""") }

    private val server = TestHttpServer { r ->
        when (r.target) {
            "/.well-known/openid-configuration" -> TestResponse(body = discovery().encodeToByteArray())
            "/oauth/v2/token" -> token(form(r)["grant_type"].orEmpty())
            "/oauth/v2/revoke" -> revocation()
            "/oidc/v1/userinfo" -> userinfo()
            else -> TestResponse(404)
        }
    }
    private val base: String
        get() = server.baseUrl

    private val client = OidcClient(policy = ServerUrlPolicy(allowHttp = true))
    private val uri = "pl.rdest.screenstream.dev:/auth/callback/127.0.0.1"
    private val e: OidcEndpoints
        get() = OidcEndpoints(base, "$base/oauth/v2/authorize", "$base/oauth/v2/token", "$base/oidc/v1/end_session", "$base/oauth/v2/revoke", "$base/oidc/v1/userinfo")

    private fun json(status: Int, body: String) = TestResponse(status, body.encodeToByteArray())
    private fun discoveryJson(vararg overrides: Pair<String, String>): String {
        val fields = linkedMapOf(
            "issuer" to base, "authorization_endpoint" to "$base/oauth/v2/authorize", "token_endpoint" to "$base/oauth/v2/token",
            "end_session_endpoint" to "$base/oidc/v1/end_session", "revocation_endpoint" to "$base/oauth/v2/revoke",
            "userinfo_endpoint" to "$base/oidc/v1/userinfo"
        )
        overrides.forEach { (name, value) -> fields[name] = value }
        return fields.entries.joinToString(",", "{", ""","scopes_supported":["openid"]}""") { (name, value) -> "\"$name\":\"$value\"" }
    }
    private fun form(r: RecordedRequest): Map<String, String> = r.body.decodeToString().split('&').filter { it.isNotEmpty() }
        .associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8") }

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()
    @AfterTest fun tearDown() = server.close()

    @Test fun discoveryReadsTheEndpoints() = runBlocking {
        assertEquals(e, client.discover(base))
        val r = server.requests.single(); assertEquals("GET", r.method); assertEquals("/.well-known/openid-configuration", r.target)
    }

    @Test fun anIssuerWithATrailingSlashIsTheSameIssuer() = runBlocking {
        assertEquals(e, client.discover("$base/")); assertEquals("/.well-known/openid-configuration", server.requests.single().target)
    }

    @Test fun theOptionalEndpointsMayBeAbsent() = runBlocking {
        discovery = { """{"issuer":"$base","authorization_endpoint":"$base/a","token_endpoint":"$base/t"}""" }
        assertEquals(OidcEndpoints(base, "$base/a", "$base/t", null, null), client.discover(base))
    }

    @Test fun discoveryOfAnotherIssuerIsRefused() {
        discovery = { discoveryJson("issuer" to "https://other.example") }
        assertFailsWith<OidcError.Protocol> { runBlocking { client.discover(base) } }
    }

    // Endpoints on the issuer's origin do not make another issuer acceptable.
    @Test fun discoveryOfAnotherIssuerOnTheSameOriginIsRefused() {
        discovery = { discoveryJson("issuer" to "$base/other") }
        assertFailsWith<OidcError.Protocol> { runBlocking { client.discover(base) } }
    }

    @Test fun anIssuerOrEndpointWithAFragmentIsRefused() {
        listOf("authorization_endpoint", "token_endpoint", "end_session_endpoint", "revocation_endpoint", "userinfo_endpoint").forEach { name ->
            discovery = { discoveryJson(name to "$base/x#f") }
            assertFailsWith<OidcError.Protocol>(name) { runBlocking { client.discover(base) } }
        }
        val asked = server.requests.size
        assertFailsWith<OidcError.Protocol> { runBlocking { client.discover("$base#f") } }
        assertFailsWith<OidcError.Protocol> { runBlocking { client.refresh(e.copy(tokenEndpoint = "$base/oauth/v2/token#f"), "app", "R1") } }
        assertEquals(asked, server.requests.size)
    }

    // Plain http to a loopback address is for these tests: the app's own client refuses it before any request.
    @Test fun theAppsClientRefusesPlainHttpEvenOnLoopback() {
        val app = OidcClient()
        assertFailsWith<OidcError.Protocol> { runBlocking { app.discover(base) } }
        assertFailsWith<OidcError.Protocol> { runBlocking { app.exchangeCode(e, "app", "c", "v", uri) } }
        assertFailsWith<OidcError.Protocol> { runBlocking { app.refresh(e, "app", "R1") } }
        runBlocking { app.revoke(e, "app", "R1") }
        assertNull(runBlocking { app.userName(e, "ACCESS-1") })
        assertTrue(server.requests.isEmpty())
    }

    @Test fun aPlainHttpEndpointOutsideLoopbackIsRefused() {
        discovery = { discoveryJson("token_endpoint" to "http://auth.example/t") }
        assertFailsWith<OidcError.Protocol> { runBlocking { client.discover(base) } }
    }

    @Test fun anIssuerThePolicyRefusesGetsNoRequest() {
        val release = OidcClient()
        listOf("http://auth.example", "http://localhost:${base.substringAfterLast(':')}", base).forEach { issuer ->
            assertFailsWith<OidcError.Protocol>(issuer) { runBlocking { release.discover(issuer) } }
        }
        listOf("ftp://auth.example", "auth.example", "https://user@auth.example", "http://user@auth.example").forEach { issuer ->
            assertFailsWith<OidcError.Protocol>(issuer) { runBlocking { client.discover(issuer) } }
        }
        assertTrue(server.requests.isEmpty())
    }

    @Test fun anEndpointOffTheIssuersOriginIsRefused() {
        val port = base.substringAfterLast(':').toInt()
        val offOrigin = listOf("http://127.0.0.1:${port + 1}/x", "https://evil.example/x", "http://127.0.0.1:$port@evil.example/x", "http://127.0.0.2:$port/x")
        listOf("authorization_endpoint", "token_endpoint", "end_session_endpoint", "revocation_endpoint", "userinfo_endpoint").forEach { name ->
            offOrigin.forEach { url ->
                discovery = { discoveryJson(name to url) }
                assertFailsWith<OidcError.Protocol>("$name=$url") { runBlocking { client.discover(base) } }
            }
        }
    }

    @Test fun aTokenRequestGoesOnlyToTheIssuersOrigin() {
        val off = e.copy(tokenEndpoint = "https://evil.example/oauth/v2/token", revocationEndpoint = "https://evil.example/oauth/v2/revoke")
        assertFailsWith<OidcError.Protocol> { runBlocking { client.exchangeCode(off, "app", "c", "v", uri) } }
        assertFailsWith<OidcError.Protocol> { runBlocking { client.refresh(off, "app", "R1") } }
        assertFailsWith<OidcError.Protocol> { runBlocking { client.refresh(e.copy(issuer = "http://auth.example"), "app", "R1") } }
        runBlocking { client.revoke(off, "app", "R1") }
        assertNull(runBlocking { client.userName(e.copy(userinfoEndpoint = "https://evil.example/oidc/v1/userinfo"), "ACCESS-1") })
        assertTrue(server.requests.isEmpty())
    }

    @Test fun aRevocationGoesOnlyToTheIssuersOrigin() {
        TestHttpServer().use { other ->
            runBlocking { client.revoke(e.copy(revocationEndpoint = "${other.baseUrl}/oauth/v2/revoke"), "app", "R1") }
            assertTrue(other.requests.isEmpty())
        }
        assertTrue(server.requests.isEmpty())
    }

    @Test fun anAnswerOverTheSizeLimitIsNotRead() {
        val padding = " ".repeat(70_000)
        token = { json(200, """{"access_token":"ACCESS-2",$padding"expires_in":300}""") }
        assertFailsWith<OidcError.Protocol> { runBlocking { client.refresh(e, "app", "R1") } }
        token = { json(400, """{"error":"invalid_grant",$padding"error_description":"x"}""") }
        assertEquals("", assertFailsWith<OidcError.Rejected> { runBlocking { client.refresh(e, "app", "R1") } }.code)
        discovery = { discoveryJson("scope_note" to padding) }
        assertFailsWith<OidcError.Protocol> { runBlocking { client.discover(base) } }
        userinfo = { json(200, """{"preferred_username":"jan",$padding"sub":"1"}""") }
        assertNull(runBlocking { client.userName(e, "ACCESS-1") })

        val within = " ".repeat(60_000)
        token = { json(200, """{"access_token":"ACCESS-2",$within"expires_in":300}""") }
        assertEquals("ACCESS-2", runBlocking { client.refresh(e, "app", "R1") }.accessToken)
    }

    @Test fun theCodeIsExchangedWithTheVerifier() = runBlocking {
        val tokens = client.exchangeCode(e, "app", "CODE-1", "VERIFIER-1", uri)
        assertEquals("ACCESS-1", tokens.accessToken); assertEquals(43199L, tokens.expiresInSec); assertEquals("R1", tokens.refreshToken); assertEquals("ID-1", tokens.idToken)
        val r = server.requests.single()
        assertEquals("POST", r.method); assertEquals("/oauth/v2/token", r.target)
        assertTrue(r.headers["content-type"].orEmpty().startsWith("application/x-www-form-urlencoded"), r.headers["content-type"])
        assertEquals(mapOf("grant_type" to "authorization_code", "code" to "CODE-1", "redirect_uri" to uri, "client_id" to "app", "code_verifier" to "VERIFIER-1"), form(r))
        assertNull(r.headers["authorization"]); assertNull(r.headers["x-rdest-app-version"])
    }

    @Test fun aRefreshSendsTheRefreshToken() = runBlocking {
        val tokens = client.refresh(e, "app", "R1")
        assertEquals("ACCESS-2", tokens.accessToken); assertEquals("R2", tokens.refreshToken); assertEquals("ID-2", tokens.idToken)
        val r = server.requests.single()
        assertEquals(mapOf("grant_type" to "refresh_token", "refresh_token" to "R1", "client_id" to "app"), form(r)); assertNull(r.headers["authorization"])
    }

    @Test fun aRefreshMayOmitTheRefreshAndIdTokens() = runBlocking {
        token = { json(200, """{"access_token":"ACCESS-2","token_type":"Bearer","expires_in":300}""") }
        val tokens = client.refresh(e, "app", "R1")
        assertEquals(300L, tokens.expiresInSec); assertNull(tokens.refreshToken); assertNull(tokens.idToken)
    }

    @Test fun aRejectedGrantIsRejected() {
        token = { json(400, """{"error":"invalid_grant","error_description":"gone"}""") }
        assertEquals("invalid_grant", assertFailsWith<OidcError.Rejected> { runBlocking { client.refresh(e, "app", "R1") } }.code)
        token = { json(401, """{"error":"invalid_client"}""") }
        assertEquals("invalid_client", assertFailsWith<OidcError.Rejected> { runBlocking { client.refresh(e, "app", "R1") } }.code)
        token = { TestResponse(400, "<html>Bad Request</html>".encodeToByteArray(), "text/html") }
        assertEquals("", assertFailsWith<OidcError.Rejected> { runBlocking { client.refresh(e, "app", "R1") } }.code)
    }

    @Test fun aServerErrorOrDeadServerIsUnavailable() {
        listOf(503, 500, 429).forEach { status ->
            token = { json(status, """{"error":"temporarily_unavailable"}""") }
            assertFailsWith<OidcError.Unavailable>("$status") { runBlocking { client.refresh(e, "app", "R1") } }
        }
        server.resetConnections()
        assertNotNull(assertFailsWith<OidcError.Unavailable> { runBlocking { client.refresh(e, "app", "R1") } }.cause)
        assertFailsWith<OidcError.Unavailable> { runBlocking { client.discover(base) } }
    }

    @Test fun anUnexpectedAnswerIsAProtocolError() {
        listOf(
            json(404, "{}"), json(302, "{}"), TestResponse(200, "<html>portal</html>".encodeToByteArray(), "text/html"),
            json(200, """{"token_type":"Bearer","expires_in":300}"""), json(200, """{"access_token":"ACCESS-1","token_type":"Bearer"}"""),
            json(200, """{"access_token":"ACCESS-1","expires_in":0}""")
        ).forEach { answer ->
            token = { answer }
            assertFailsWith<OidcError.Protocol>("${answer.status} ${answer.body.decodeToString()}") { runBlocking { client.refresh(e, "app", "R1") } }
        }
    }

    @Test fun revocationNeverThrows() {
        runBlocking { client.revoke(e, "app", "R1") }
        assertEquals(mapOf("token" to "R1", "token_type_hint" to "refresh_token", "client_id" to "app"), form(server.requests.single()))
        assertEquals("/oauth/v2/revoke", server.requests.single().target); assertNull(server.requests.single().headers["authorization"])
        revocation = { json(500, "{}") }
        runBlocking { client.revoke(e, "app", "R1") }
        server.resetConnections()
        runBlocking { client.revoke(e, "app", "R1") }
        runBlocking { client.revoke(e.copy(revocationEndpoint = null), "app", "R1") }
    }

    @Test fun aClientThatExpectsSuccessStillGetsEveryAnswer() {
        val strict = OidcClient(policy = ServerUrlPolicy(allowHttp = true), configure = { expectSuccess = true })
        token = { json(400, """{"error":"invalid_grant"}""") }
        assertEquals("invalid_grant", assertFailsWith<OidcError.Rejected> { runBlocking { strict.refresh(e, "app", "R1") } }.code)
        token = { json(503, "{}") }
        assertNull(assertFailsWith<OidcError.Unavailable> { runBlocking { strict.refresh(e, "app", "R1") } }.cause)
        userinfo = { json(401, """{"error":"invalid_token"}""") }
        assertNull(runBlocking { strict.userName(e, "ACCESS-1") })
        val lines = TestLogger.capture { revocation = { json(500, "{}") }; runBlocking { strict.revoke(e, "app", "R1") } }
        assertTrue(lines.single().contains("HTTP 500"), lines.toString())
    }

    @Test fun theUserNameIsAskedWithTheAccessToken() = runBlocking {
        assertEquals("jan", client.userName(e, "ACCESS-1"))
        val r = server.requests.single()
        assertEquals("GET", r.method); assertEquals("/oidc/v1/userinfo", r.target); assertEquals("Bearer ACCESS-1", r.headers["authorization"]); assertNull(r.headers["x-rdest-app-version"])
        userinfo = { json(200, """{"sub":"1","email":"j@example.com","preferred_username":" "}""") }
        assertEquals("j@example.com", client.userName(e, "ACCESS-1"))
    }

    @Test fun userinfoDoesNotFollowARedirect() {
        TestHttpServer { json(200, """{"preferred_username":"mallory"}""") }.use { other ->
            userinfo = { TestResponse(302, ByteArray(0), headers = listOf("Location" to "${other.baseUrl}/oidc/v1/userinfo")) }
            assertNull(runBlocking { client.userName(e, "ACCESS-1") })
            assertTrue(other.requests.isEmpty())
        }
    }

    @Test fun withoutAUserInfoAnswerThereIsNoName() {
        listOf(json(401, """{"error":"invalid_token"}"""), json(500, "{}"), json(200, """{"sub":"1"}"""), json(200, "[]"), TestResponse(200, "<html/>".encodeToByteArray(), "text/html"))
            .forEach { answer -> userinfo = { answer }; assertNull(runBlocking { client.userName(e, "ACCESS-1") }, answer.body.decodeToString()) }
        val asked = server.requests.size
        assertNull(runBlocking { client.userName(e.copy(userinfoEndpoint = null), "ACCESS-1") }); assertEquals(asked, server.requests.size)
        server.resetConnections()
        assertNull(runBlocking { client.userName(e, "ACCESS-1") })
    }

    @Test fun tokensNeverReachTheLog() {
        val lines = TestLogger.capture {
            runBlocking { client.exchangeCode(e, "app", "CODE-1", "VERIFIER-1", uri); client.refresh(e, "app", "R1"); client.userName(e, "ACCESS-1") }
            userinfo = { json(500, """{"error":"ACCESS-1"}""") }
            runBlocking { client.userName(e, "ACCESS-1") }
        }
        listOf("CODE-1", "VERIFIER-1", "ACCESS-1", "R1", "ID-1", "ACCESS-2", "R2").forEach { s -> assertTrue(lines.none { it.contains(s) }, s) }
        val printed = TokenSet("ACCESS-1", 60, "R1", "ID-1").toString()
        listOf("ACCESS-1", "R1", "ID-1").forEach { s -> assertFalse(printed.contains(s), printed) }
    }

    @Test fun failuresCarryNoSecret() {
        val failures = mutableListOf<Throwable>()
        val lines = TestLogger.capture {
            token = { json(200, """{"access_token":"ACCESS-SECRET","expires_in":"soon","refresh_token":"REFRESH-SECRET","id_token":"ID-SECRET"}""") }
            failures += assertFailsWith<OidcError.Protocol> { runBlocking { client.exchangeCode(e, "app", "CODE-SECRET", "VERIFIER-SECRET", uri) } }
            token = { json(400, """{"error":"invalid_grant","error_description":"REFRESH-SECRET is revoked"}""") }
            failures += assertFailsWith<OidcError.Rejected> { runBlocking { client.refresh(e, "app", "REFRESH-SECRET") } }
            token = { json(400, """{"error":"REFRESH-SECRET"}""") }
            failures += assertFailsWith<OidcError.Rejected> { runBlocking { client.refresh(e, "app", "REFRESH-SECRET") } }
            revocation = { json(500, """{"error":"REFRESH-SECRET"}""") }
            runBlocking { client.revoke(e, "app", "REFRESH-SECRET") }
            server.resetConnections()
            failures += assertFailsWith<OidcError.Unavailable> { runBlocking { client.exchangeCode(e, "app", "CODE-SECRET", "VERIFIER-SECRET", uri) } }
            runBlocking { client.revoke(e, "app", "REFRESH-SECRET") }
        }
        assertEquals(4, failures.size)
        val texts = lines + failures.map { it.stackTraceToString() }
        listOf("ACCESS-SECRET", "REFRESH-SECRET", "ID-SECRET", "CODE-SECRET", "VERIFIER-SECRET").forEach { s -> assertTrue(texts.none { it.contains(s) }, s) }
    }
}
