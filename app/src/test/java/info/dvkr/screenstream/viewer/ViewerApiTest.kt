package info.dvkr.screenstream.viewer

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.identity.AppIdentity
import info.dvkr.screenstream.identity.RecordedRequest
import info.dvkr.screenstream.identity.TestHttpServer
import info.dvkr.screenstream.identity.TestResponse
import info.dvkr.screenstream.upload.TestLogger
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ViewerApiTest {

    private val headers = AppHeaders(AppIdentity("1.12.0", 42, 30, "11", "Bullitt", "S62 Pro").headers(), pairedServer = { "http://127.0.0.1" }) { null }
    @Volatile private var answer: (RecordedRequest) -> TestResponse = { TestResponse() }
    private val server = TestHttpServer { answer(it) }
    private val api = ViewerApi(headers, ServerUrlPolicy(allowHttp = true))
    private val id = "1e8e7c3a-0000-4000-8000-000000000001"
    private val playbackJson =
        """{"whep_url":"http://192.0.2.14:8889/s-7f3a2b/whep","username":"web","password":"1786700000.not-a-real-signature","expires_at":"2026-07-22T12:39:56Z"}"""

    private fun json(status: Int, body: String) = TestResponse(status, body.encodeToByteArray())

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()
    @AfterTest fun tearDown() = server.close()

    @Test fun theConfigCarriesTheAppClientId() = runBlocking {
        answer = { json(200, """{"issuer":"https://auth.example.com","client_id":"web","app_client_id":"app"}""") }
        assertEquals(ServerConfig("https://auth.example.com", "web", "app"), api.config(server.baseUrl))
        val r = server.requests.single(); assertEquals("GET", r.method); assertEquals("/api/v1/config", r.target); assertNull(r.headers["authorization"])
    }

    @Test fun anOlderServerHasNoAppClientId() = runBlocking {
        answer = { json(200, """{"issuer":"https://auth.example.com","client_id":"web"}""") }
        assertEquals("", api.config(server.baseUrl).appClientId)
    }

    @Test fun theStreamListIsRead() = runBlocking {
        answer = {
            json(
                200, """{ "streams": [ {
                  "id": "1e8e7c3a-....", "name": "Kasa 1", "path": "s-7f3a2b", "online": false, "stop_reason": "device_stop",
                  "stop_reason_at": "2026-07-22T12:34:50Z", "device": { "name": "Pixel 8", "last_seen_at": "2026-07-22T12:34:56Z" },
                  "team": { "id": "7c9e...", "name": "Zespół A" }
                }, { "id": "2", "name": "Kamera", "path": "s-2", "kind": "external", "online": true, "stop_reason": null, "stop_reason_at": null, "device": null, "team": null } ] }"""
            )
        }
        assertEquals(
            listOf(
                ViewerStream("1e8e7c3a-....", "Kasa 1", "s-7f3a2b", "device", false, "device_stop", TeamRef("7c9e...", "Zespół A")),
                ViewerStream("2", "Kamera", "s-2", "external", true, null, null)
            ),
            api.streams(server.baseUrl, "t")
        )
        val r = server.requests.single()
        assertEquals("GET", r.method); assertEquals("/api/v1/streams", r.target)
        assertEquals("Bearer t", r.headers["authorization"]); assertEquals("1.12.0", r.headers["x-rdest-app-version"])
    }

    @Test fun playbackIsRequestedForTheStream() = runBlocking {
        answer = { json(200, playbackJson) }
        val playback = api.playback(server.baseUrl, "t", id)
        val r = server.requests.single()
        assertEquals("/api/v1/streams/1e8e7c3a-0000-4000-8000-000000000001/playback", r.target); assertEquals("POST", r.method)
        assertEquals("Bearer t", r.headers["authorization"]); assertEquals("1.12.0", r.headers["x-rdest-app-version"])
        assertEquals("http://192.0.2.14:8889/s-7f3a2b/whep", playback.whepUrl); assertEquals("web", playback.username)
        assertEquals("1786700000.not-a-real-signature", playback.password); assertEquals("2026-07-22T12:39:56Z", playback.expiresAt)
        assertFalse(playback.toString().contains("not-a-real-signature"))
    }

    @Test fun theStreamIdIsOnePathSegment() = runBlocking {
        answer = { json(200, playbackJson) }
        api.playback(server.baseUrl, "t", "a/b?c#d")
        assertEquals("/api/v1/streams/a%2Fb%3Fc%23d/playback", server.requests.single().target)
    }

    @Test fun errorBodiesMapToErrors() {
        answer = { json(401, """{"error":"account_blocked","message":"this account has been deactivated"}""") }
        assertFailsWith<ViewerApiError.AccountBlocked> { runBlocking { api.streams(server.baseUrl, "t") } }
        answer = { json(403, """{"error":"not_team_member"}""") }
        assertFailsWith<ViewerApiError.NoAccess> { runBlocking { api.playback(server.baseUrl, "t", id) } }
        answer = { json(404, """{"error":"stream_not_found"}""") }
        assertFailsWith<ViewerApiError.StreamNotFound> { runBlocking { api.playback(server.baseUrl, "t", id) } }
        answer = { json(401, """{"error":"invalid_token"}""") }
        assertFailsWith<ViewerApiError.Unauthorized> { runBlocking { api.streams(server.baseUrl, "t") } }
        answer = { json(503, """{"error":"Service Unavailable!"}""") }
        val unexpected = assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.config(server.baseUrl) } }
        assertEquals(503, unexpected.status); assertEquals("", unexpected.code)
    }

    @Test fun a401WithoutTheServersErrorIsNotUnauthorized() {
        listOf(
            TestResponse(401, "<html>Sign in to the Wi-Fi</html>".encodeToByteArray(), "text/html"), json(401, ""), json(401, """{"message":"no"}"""),
            json(401, "[]"), json(401, """{"error":5}""")
        ).forEach { response ->
            answer = { response }
            val error = assertFailsWith<ViewerApiError.Unexpected>(response.body.decodeToString()) { runBlocking { api.streams(server.baseUrl, "t") } }
            assertEquals(401, error.status); assertEquals("", error.code)
        }
        answer = { json(401, """{"error":"Token Expired!"}""") }
        assertFailsWith<ViewerApiError.Unauthorized> { runBlocking { api.streams(server.baseUrl, "t") } }
    }

    @Test fun anAnswerOverTheSizeLimitIsNotRead() {
        val padding = " ".repeat(1_100_000)
        answer = { json(200, """{"streams":[]$padding}""") }
        assertEquals(200, assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.streams(server.baseUrl, "t") } }.status)
        answer = { json(401, """{"error":"invalid_token"$padding}""") }
        assertEquals(401, assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.streams(server.baseUrl, "t") } }.status)
        answer = { json(200, """{"streams":[]${" ".repeat(1_000_000)}}""") }
        assertEquals(emptyList(), runBlocking { api.streams(server.baseUrl, "t") })
    }

    @Test fun aDeadServerIsANetworkError() {
        server.resetConnections()
        assertFailsWith<ViewerApiError.Network> { runBlocking { api.config(server.baseUrl) } }
        assertFailsWith<ViewerApiError.Network> { runBlocking { api.streams(server.baseUrl, "t") } }
        assertFailsWith<ViewerApiError.Network> { runBlocking { api.playback(server.baseUrl, "t", id) } }
    }

    @Test fun aRedirectIsNotFollowedSoTheTokenStaysWithTheServer() {
        TestHttpServer { json(200, playbackJson) }.use { other ->
            answer = { r -> TestResponse(302, ByteArray(0), headers = listOf("Location" to "${other.baseUrl}${r.target}")) }
            assertEquals(302, assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.streams(server.baseUrl, "t") } }.status)
            assertEquals(302, assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.playback(server.baseUrl, "t", id) } }.status)
            assertTrue(other.requests.isEmpty())
        }
    }

    @Test fun anAnswerThatDoesNotParseIsUnexpectedAndQuotesNothing() {
        val failures = listOf(
            """{"whep_url":"http://h/whep","username":"web","password":"PASSWORD-SECRET"}""",
            """{"whep_url":"http://h/whep","username":"web","password":"PASSWORD-SECRET","expires_at":""",
            """<html>PASSWORD-SECRET</html>"""
        ).map { body ->
            answer = { json(200, body) }
            assertFailsWith<ViewerApiError.Unexpected>(body) { runBlocking { api.playback(server.baseUrl, "t", id) } }.also { assertEquals(200, it.status); assertEquals("", it.code) }
        }
        answer = { json(200, """{"error":"x"}""") }
        assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.streams(server.baseUrl, "t") } }
        failures.forEach { assertFalse(it.stackTraceToString().contains("PASSWORD-SECRET"), it.stackTraceToString()) }
    }

    @Test fun theTokenReachesNoLogAndNoError() {
        val failures = mutableListOf<Throwable>()
        val lines = TestLogger.capture {
            answer = { json(200, """{"streams":[]}""") }
            runBlocking { api.streams(server.baseUrl, "TOKEN-SECRET") }
            answer = { json(401, """{"error":"Bearer TOKEN-SECRET"}""") }
            failures += assertFailsWith<ViewerApiError.Unauthorized> { runBlocking { api.streams(server.baseUrl, "TOKEN-SECRET") } }
            answer = { json(500, """{"error":"TOKEN-SECRET"}""") }
            failures += assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.playback(server.baseUrl, "TOKEN-SECRET", id) } }
            server.resetConnections()
            failures += assertFailsWith<ViewerApiError.Network> { runBlocking { api.playback(server.baseUrl, "TOKEN-SECRET", id) } }
        }
        val texts = lines + failures.map { it.stackTraceToString() }
        assertTrue(texts.none { it.contains("TOKEN-SECRET") }, texts.joinToString("\n"))
    }
}
