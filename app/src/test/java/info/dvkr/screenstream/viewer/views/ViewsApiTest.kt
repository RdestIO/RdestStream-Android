package info.dvkr.screenstream.viewer.views

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.identity.AppIdentity
import info.dvkr.screenstream.identity.RecordedRequest
import info.dvkr.screenstream.identity.TestHttpServer
import info.dvkr.screenstream.identity.TestResponse
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.viewer.ViewerApi
import info.dvkr.screenstream.viewer.ViewerApiError
import info.dvkr.screenstream.viewer.ViewerStream
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ViewsApiTest {

    private val installId = "3f0b6c1e-8a51-4d0e-9f3a-2c7d5b9e1a42"
    private val headers = AppHeaders(AppIdentity("1.12.0", 42, 30, "11", "Bullitt", "S62 Pro").headers(), pairedServer = { "http://127.0.0.1" }) { installId }
    private val appHeaders = mapOf(
        "x-rdest-app-version" to "1.12.0", "x-rdest-app-version-code" to "42", "x-rdest-install-id" to installId,
        "x-rdest-android-sdk" to "30", "x-rdest-android-release" to "11", "x-rdest-device-model" to "Bullitt S62 Pro"
    )
    @Volatile private var answer: (RecordedRequest) -> TestResponse = { valid(it) }
    private val server = TestHttpServer { answer(it) }
    private val api = ViewerApi(headers, ServerUrlPolicy(allowHttp = true))

    private val listJson = """{"views":[{"id":"v1","name":"Akcja Odra","stream_count":6,"created_at":"2026-12-01T10:00:00Z"}],""" +
            """"shared":[{"id":"v2","name":"Powódź","stream_count":9,"created_at":"2026-12-02T10:00:00Z","owner_name":"Jan K.","teams":[]}]}"""
    private val detailJson = """{"id":"v1","name":"Akcja Odra","editable":true,"owner_name":"Jan K.","streams":[
        {"id":"s2","name":"Dron 2","kind":"device","comment":"","path":"s-2","online":true,"stop_reason":null,"stop_reason_at":null,"accessible":true},
        {"id":"s9","name":"Dron 9","kind":"device","comment":"","online":false,"stop_reason":null,"stop_reason_at":null,"accessible":false},
        {"id":"s1","name":"Brama","kind":"external","comment":"wjazd","path":"s-1","online":false,"stop_reason":"device_stop","stop_reason_at":"2026-12-09T10:00:00Z","accessible":true}
    ]}"""
    private val sharesJson = """{"teams":[{"id":"t1","name":"Zespół A","color":"#fff"}]}"""
    private val publicJson = """{"published":true,"slug":"x","url":"/p/x"}"""
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + "JPEG-MARKER".encodeToByteArray() + byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    private fun json(status: Int, body: String) = TestResponse(status, body.encodeToByteArray())
    private fun serverError(status: Int, code: String) = json(status, """{"error":"$code","message":"m"}""")
    private fun picture(bytes: ByteArray) = TestResponse(200, bytes, "image/jpeg", listOf("Cache-Control" to "no-store"))

    /** What the server answers to each views call. */
    private fun valid(r: RecordedRequest): TestResponse = when {
        r.target.endsWith("/thumbnail") -> picture(jpeg)
        r.target.endsWith("/shares") -> json(200, sharesJson)
        r.target.endsWith("/public") -> json(200, publicJson)
        r.target == "/api/v1/views" && r.method == "GET" -> json(200, listJson)
        r.target == "/api/v1/views" && r.method == "POST" -> json(201, """{"id":"v3","name":"TEST A","stream_count":2,"created_at":"2026-12-09T12:00:00Z"}""")
        r.method == "GET" -> json(200, detailJson)
        r.method == "PUT" -> json(200, """{"id":"v1","name":"TEST B","stream_count":6,"created_at":"2026-12-01T10:00:00Z"}""")
        r.method == "DELETE" -> TestResponse(204, ByteArray(0))
        else -> serverError(405, "method_not_allowed")
    }

    /** A views call and the requests it makes. */
    private data class Call(val name: String, val requests: List<String>, val run: suspend (baseUrl: String, token: String) -> Unit)

    private val calls = listOf(
        Call("views", listOf("GET /api/v1/views")) { b, t -> api.views(b, t) },
        Call("view", listOf("GET /api/v1/views/v1")) { b, t -> api.view(b, t, "v1") },
        Call("createView", listOf("POST /api/v1/views")) { b, t -> api.createView(b, t, "TEST A", listOf("s1", "s2")) },
        Call("updateView", listOf("PUT /api/v1/views/v1")) { b, t -> api.updateView(b, t, "v1", "TEST B", null) },
        Call("deleteView", listOf("DELETE /api/v1/views/v1")) { b, t -> api.deleteView(b, t, "v1") },
        Call("viewSharing", listOf("GET /api/v1/views/v1/shares", "GET /api/v1/views/v1/public")) { b, t -> api.viewSharing(b, t, "v1") },
        Call("thumbnail", listOf("GET /api/v1/streams/s1/thumbnail")) { b, t -> api.thumbnail(b, t, "s1") }
    )

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()
    @AfterTest fun tearDown() = server.close()

    @Test fun theListHasOwnAndSharedViews() = runBlocking {
        assertEquals(
            ViewList(listOf(ViewSummary("v1", "Akcja Odra", 6)), listOf(SharedViewSummary("v2", "Powódź", 9, "Jan K."))),
            api.views(server.baseUrl, "t")
        )
        val r = server.requests.single()
        assertEquals("GET", r.method); assertEquals("/api/v1/views", r.target); assertEquals("Bearer t", r.headers["authorization"])
    }

    @Test fun aViewCarriesItsStreamsInOrderWithAccess() = runBlocking {
        val detail = api.view(server.baseUrl, "t", "v1")
        assertEquals(
            ViewDetail(
                "v1", "Akcja Odra", editable = true, ownerName = "Jan K.", streams = listOf(
                    ViewStreamEntry("s2", "Dron 2", "device", "s-2", online = true, stopReason = null, accessible = true),
                    ViewStreamEntry("s9", "Dron 9", "device", null, online = false, stopReason = null, accessible = false),
                    ViewStreamEntry("s1", "Brama", "external", "s-1", online = false, stopReason = "device_stop", accessible = true)
                )
            ),
            detail
        )
        assertNull(detail.streams[1].path); assertEquals("", detail.streams[1].toViewerStream().path)
        assertEquals(ViewerStream("s1", "Brama", "s-1", "external", false, "device_stop", null), detail.streams[2].toViewerStream())
        val r = server.requests.single()
        assertEquals("GET", r.method); assertEquals("/api/v1/views/v1", r.target); assertEquals("Bearer t", r.headers["authorization"])
    }

    @Test fun aViewEntryCarriesItsVideoWhenTheServerKnowsIt() = runBlocking {
        answer = {
            json(
                200, """{"id":"v1","name":"Akcja Odra","editable":true,"owner_name":"Jan K.","streams":[""" +
                    """{"id":"s2","name":"Dron 2","kind":"device","path":"s-2","online":true,"accessible":true,"width":1920,"height":1080,"fps":59.94},""" +
                    """{"id":"s3","name":"Dron 3","kind":"device","path":"s-3","online":true,"accessible":true,"width":null,"height":null,"fps":null},""" +
                    """{"id":"s1","name":"Brama","kind":"external","online":false,"stop_reason":"device_stop","accessible":true}]}"""
            )
        }
        val streams = api.view(server.baseUrl, "t", "v1").streams
        assertEquals(ViewStreamEntry("s2", "Dron 2", "device", "s-2", true, null, true, 1920, 1080, 59.94), streams[0])
        assertEquals(listOf(null, null, null), listOf(streams[1].width, streams[1].height, streams[1].fps))
        assertEquals(listOf(null, null, null), listOf(streams[2].width, streams[2].height, streams[2].fps))
    }

    @Test fun aSharedViewIsNotEditable() = runBlocking {
        answer = { json(200, """{"id":"v2","name":"Powódź","editable":false,"owner_name":"Jan K.","streams":[]}""") }
        assertEquals(ViewDetail("v2", "Powódź", editable = false, ownerName = "Jan K.", streams = emptyList()), api.view(server.baseUrl, "t", "v2"))
    }

    @Test fun aNewViewIsPostedWithItsNameAndStreams() = runBlocking {
        assertEquals(ViewSummary("v3", "TEST A", 2), api.createView(server.baseUrl, "t", "TEST A", listOf("s1", "s2")))
        val r = server.requests.single()
        assertEquals("POST", r.method); assertEquals("/api/v1/views", r.target); assertEquals("Bearer t", r.headers["authorization"])
        assertEquals("application/json", r.headers["content-type"])
        assertEquals("""{"name":"TEST A","stream_ids":["s1","s2"]}""", r.body.decodeToString())
    }

    @Test fun aNameOutsideAsciiIsSentAsUtf8() = runBlocking {
        api.createView(server.baseUrl, "t", "Powódź \"Odra\"", listOf("s1"))
        assertContentEquals("""{"name":"Powódź \"Odra\"","stream_ids":["s1"]}""".encodeToByteArray(), server.requests.single().body)
    }

    @Test fun aRenameSendsOnlyTheName() = runBlocking {
        assertEquals(ViewSummary("v1", "TEST B", 6), api.updateView(server.baseUrl, "t", "v1", "TEST B", null))
        val r = server.requests.single()
        assertEquals("PUT", r.method); assertEquals("/api/v1/views/v1", r.target); assertEquals("Bearer t", r.headers["authorization"])
        assertEquals("application/json", r.headers["content-type"]); assertEquals("""{"name":"TEST B"}""", r.body.decodeToString())
    }

    @Test fun aNewListSendsOnlyTheList() = runBlocking {
        api.updateView(server.baseUrl, "t", "v1", null, listOf("s2", "s1"))
        assertEquals("""{"stream_ids":["s2","s1"]}""", server.requests.single().body.decodeToString())
    }

    @Test fun aNewNameAndListAreSentTogether() = runBlocking {
        api.updateView(server.baseUrl, "t", "v1", "TEST C", listOf("s2"))
        assertEquals("""{"name":"TEST C","stream_ids":["s2"]}""", server.requests.single().body.decodeToString())
    }

    @Test fun noChangeSendsAnEmptyObject() = runBlocking {
        api.updateView(server.baseUrl, "t", "v1", null, null)
        assertEquals("{}", server.requests.single().body.decodeToString())
    }

    @Test fun anEmptyListIsNeverSent() {
        assertFailsWith<IllegalArgumentException> { runBlocking { api.updateView(server.baseUrl, "t", "v1", "TEST B", emptyList()) } }
        assertFailsWith<IllegalArgumentException> { runBlocking { api.updateView(server.baseUrl, "t", "v1", null, emptyList()) } }
        assertTrue(server.requests.isEmpty())
    }

    @Test fun aDeleteIsNoContent() = runBlocking {
        api.deleteView(server.baseUrl, "t", "v1")
        val r = server.requests.single()
        assertEquals("DELETE", r.method); assertEquals("/api/v1/views/v1", r.target); assertEquals("Bearer t", r.headers["authorization"])
    }

    @Test fun theSharingIsReadFromItsTwoAddresses() = runBlocking {
        assertEquals(ViewSharing(listOf("Zespół A"), true), api.viewSharing(server.baseUrl, "t", "v1"))
        assertEquals(listOf("GET /api/v1/views/v1/shares", "GET /api/v1/views/v1/public"), server.requests.map { "${it.method} ${it.target}" })
        assertTrue(server.requests.all { it.headers["authorization"] == "Bearer t" })
    }

    @Test fun aPrivateViewHasNoTeamsAndNoLink() = runBlocking {
        answer = { r -> if (r.target.endsWith("/shares")) json(200, """{"teams":[]}""") else json(200, """{"published":false,"slug":"","url":""}""") }
        assertEquals(ViewSharing(emptyList(), false), api.viewSharing(server.baseUrl, "t", "v1"))
    }

    @Test fun aMissingViewIsGoneNotAMissingStream() {
        answer = { serverError(404, "view_not_found") }
        val reads = listOf<suspend () -> Unit>(
            { api.view(server.baseUrl, "t", "v1") }, { api.updateView(server.baseUrl, "t", "v1", "TEST B", null) },
            { api.deleteView(server.baseUrl, "t", "v1") }, { api.viewSharing(server.baseUrl, "t", "v1") }
        )
        reads.forEach { call ->
            val gone = assertFailsWith<ViewerApiError.Unexpected> { runBlocking { call() } }
            assertEquals(404, gone.status); assertEquals("view_not_found", gone.code); assertEquals(ViewFailure.GONE, ViewFailure.of(gone))
        }
    }

    @Test fun theServersSaveErrorsAreKept() {
        listOf(
            "invalid_name" to ViewFailure.INVALID_NAME, "invalid_streams" to ViewFailure.INVALID_STREAMS,
            "stream_not_visible" to ViewFailure.STREAM_NOT_VISIBLE, "invalid_json" to ViewFailure.OTHER
        ).forEach { (code, failure) ->
            answer = { serverError(400, code) }
            val created = assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.createView(server.baseUrl, "t", "TEST A", listOf("s1")) } }
            val updated = assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.updateView(server.baseUrl, "t", "v1", null, listOf("s1")) } }
            listOf(created, updated).forEach { assertEquals(400, it.status); assertEquals(code, it.code); assertEquals(failure, ViewFailure.of(it), code) }
        }
    }

    @Test fun anExpiredTokenIsUnauthorized() {
        answer = { serverError(401, "invalid_token") }
        calls.forEach { (name, _, call) -> assertFailsWith<ViewerApiError.Unauthorized>(name) { runBlocking { call(server.baseUrl, "t") } } }
    }

    @Test fun aBlockedAccountIsBlocked() {
        answer = { serverError(401, "account_blocked") }
        calls.forEach { (name, _, call) -> assertFailsWith<ViewerApiError.AccountBlocked>(name) { runBlocking { call(server.baseUrl, "t") } } }
    }

    @Test fun aStreamOutsideTheCallersTeamsIsNoAccess() {
        answer = { serverError(403, "not_team_member") }
        calls.forEach { (name, _, call) -> assertFailsWith<ViewerApiError.NoAccess>(name) { runBlocking { call(server.baseUrl, "t") } } }
    }

    // Unlike `streams` and `playback`, a views call reads a 401 whose `error` is not a code as Unexpected too.
    @Test fun a401WithoutTheServersCodeIsNotUnauthorized() {
        listOf(
            TestResponse(401, "<html>Sign in to the Wi-Fi</html>".encodeToByteArray(), "text/html"), json(401, ""), json(401, """{"error":"Token Expired!"}""")
        ).forEach { response ->
            answer = { response }
            calls.filter { it.name != "thumbnail" }.forEach { (name, _, call) ->
                val error = assertFailsWith<ViewerApiError.Unexpected>("$name ${response.body.decodeToString()}") { runBlocking { call(server.baseUrl, "t") } }
                assertEquals(401, error.status); assertEquals("", error.code); assertEquals(ViewFailure.OTHER, ViewFailure.of(error))
            }
        }
    }

    @Test fun otherAnswersKeepTheirStatusAndCode() {
        answer = { serverError(429, "rate_limited") }
        val limited = assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.views(server.baseUrl, "t") } }
        assertEquals(429, limited.status); assertEquals("rate_limited", limited.code)
        answer = { serverError(500, "internal_error") }
        val failed = assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.view(server.baseUrl, "t", "v1") } }
        assertEquals(500, failed.status); assertEquals("internal_error", failed.code)
        answer = { serverError(404, "") }
        val missing = assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.view(server.baseUrl, "t", "v1") } }
        assertEquals(404, missing.status); assertEquals(ViewFailure.OTHER, ViewFailure.of(missing))
    }

    @Test fun anAnswerThatIsNotTheViewIsUnexpected() {
        listOf("""{"error":"x"}""", """{"id":"v1"}""", "<html></html>", "").forEach { body ->
            answer = { json(200, body) }
            val error = assertFailsWith<ViewerApiError.Unexpected>(body) { runBlocking { api.view(server.baseUrl, "t", "v1") } }
            assertEquals(200, error.status); assertEquals("", error.code)
        }
        answer = { json(200, """{"error":"x"}""") }
        assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.views(server.baseUrl, "t") } }
    }

    @Test fun aThumbnailIsAPictureOrNothing() = runBlocking {
        assertContentEquals(jpeg, api.thumbnail(server.baseUrl, "t", "s1"))
        val r = server.requests.single()
        assertEquals("GET", r.method); assertEquals("/api/v1/streams/s1/thumbnail", r.target); assertEquals("Bearer t", r.headers["authorization"])
        answer = { serverError(404, "thumbnail_unavailable") }
        assertNull(api.thumbnail(server.baseUrl, "t", "s1"))
        answer = { serverError(403, "not_team_member") }
        assertFailsWith<ViewerApiError.NoAccess> { api.thumbnail(server.baseUrl, "t", "s1") }
        Unit
    }

    @Test fun aThumbnailFailsLikeThePlaybackOfItsStream() {
        listOf(
            serverError(404, "stream_not_found") to ViewerApiError.StreamNotFound::class, serverError(403, "") to ViewerApiError.NoAccess::class,
            json(404, "") to ViewerApiError.StreamNotFound::class,
            TestResponse(404, "404 page not found\n".encodeToByteArray(), "text/plain") to ViewerApiError.StreamNotFound::class,
            json(401, """{"error":"Token Expired!"}""") to ViewerApiError.Unauthorized::class,
            TestResponse(401, "<html>Sign in to the Wi-Fi</html>".encodeToByteArray(), "text/html") to ViewerApiError.Unexpected::class,
            serverError(500, "internal_error") to ViewerApiError.Unexpected::class
        ).forEach { (response, type) ->
            answer = { response }
            val error = assertFailsWith<ViewerApiError> { runBlocking { api.thumbnail(server.baseUrl, "t", "s1") } }
            assertEquals(type, error::class, response.body.decodeToString())
        }
    }

    @Test fun aThumbnailOverTheSizeLimitIsNotRead() = runBlocking {
        val limit = 1024 * 1024
        val largest = ByteArray(limit) { 7 }.also { it[limit - 2] = 0xFF.toByte(); it[limit - 1] = 0xD9.toByte() }
        answer = { picture(largest) }
        assertContentEquals(largest, api.thumbnail(server.baseUrl, "t", "s1"))
        answer = { picture(ByteArray(limit + 1) { 7 }) }
        val error = assertFailsWith<ViewerApiError.Unexpected> { api.thumbnail(server.baseUrl, "t", "s1") }
        assertEquals(200, error.status); assertEquals("", error.code)
    }

    @Test fun aThumbnailCutShortIsANetworkError() {
        assertFailsWith<ViewerApiError.Network> { rawThumbnail("Content-Length: 1000", jpeg).getOrThrow() }
    }

    // Without a length, only the picture's own end marker tells that the connection closed inside it.
    @Test fun aThumbnailCutShortWithoutALengthIsANetworkError() {
        assertFailsWith<ViewerApiError.Network> { rawThumbnail("Cache-Control: no-store", jpeg.copyOf(jpeg.size - 3)).getOrThrow() }
    }

    @Test fun aChunkedThumbnailCutBetweenChunksIsANetworkError() {
        assertFailsWith<ViewerApiError.Network> { rawThumbnail("Transfer-Encoding: chunked", chunk(jpeg.copyOf(jpeg.size - 3))).getOrThrow() }
    }

    @Test fun aChunkedThumbnailCutInsideAChunkIsANetworkError() {
        val head = "${(jpeg.size + 100).toString(16)}\r\n".toByteArray(Charsets.ISO_8859_1)
        assertFailsWith<ViewerApiError.Network> { rawThumbnail("Transfer-Encoding: chunked", head + jpeg).getOrThrow() }
    }

    @Test fun aWholeChunkedThumbnailIsKept() =
        assertContentEquals(jpeg, rawThumbnail("Transfer-Encoding: chunked", chunk(jpeg) + lastChunk).getOrThrow())

    // ktor-http-cio 3.6 ends a chunked body without its zero-length last chunk with an EOFException, the whole picture included.
    @Test fun aWholeChunkedThumbnailWithoutTheLastChunkIsANetworkError() {
        assertFailsWith<ViewerApiError.Network> { rawThumbnail("Transfer-Encoding: chunked", chunk(jpeg)).getOrThrow() }
    }

    @Test fun aThumbnailWithoutItsEndMarkerIsCutShort() {
        listOf(jpeg.copyOf(jpeg.size - 1), ByteArray(0), "<html>ok</html>".encodeToByteArray()).forEach { body ->
            answer = { picture(body) }
            assertFailsWith<ViewerApiError.Network>(body.decodeToString()) { runBlocking { api.thumbnail(server.baseUrl, "t", "s1") } }
        }
    }

    private fun chunk(bytes: ByteArray): ByteArray =
        "${bytes.size.toString(16)}\r\n".toByteArray(Charsets.ISO_8859_1) + bytes + "\r\n".toByteArray(Charsets.ISO_8859_1)

    private val lastChunk = "0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

    /** The thumbnail of an answer with [framing] and [body] as written, the connection then closed. */
    private fun rawThumbnail(framing: String, body: ByteArray): Result<ByteArray?> =
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { socket ->
            thread(isDaemon = true) {
                runCatching {
                    socket.accept().use { connection ->
                        val input = connection.getInputStream()
                        var tail = 0
                        while (tail != 0x0D0A0D0A) tail = (tail shl 8) or input.read().also { check(it >= 0) }
                        connection.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\n$framing\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                            write(body); flush()
                        }
                    }
                }
            }
            runCatching { runBlocking { api.thumbnail("http://127.0.0.1:${socket.localPort}", "t", "s1") } }
        }

    @Test fun everyCallCarriesTheTokenAndTheAppHeaders() {
        calls.forEach { (name, requests, call) ->
            val before = server.requests.size
            runBlocking { call(server.baseUrl, "t") }
            val made = server.requests.drop(before)
            assertEquals(requests, made.map { "${it.method} ${it.target}" }, name)
            made.forEach { r ->
                assertEquals("Bearer t", r.headers["authorization"], name)
                appHeaders.forEach { (header, value) -> assertEquals(value, r.headers[header], "$name $header") }
            }
        }
    }

    @Test fun anIdIsOnePathSegment() = runBlocking {
        val odd = "a/b?c#d"
        api.view(server.baseUrl, "t", odd); api.updateView(server.baseUrl, "t", odd, "TEST B", null); api.deleteView(server.baseUrl, "t", odd)
        api.viewSharing(server.baseUrl, "t", odd); api.thumbnail(server.baseUrl, "t", odd)
        assertEquals(
            listOf(
                "/api/v1/views/a%2Fb%3Fc%23d", "/api/v1/views/a%2Fb%3Fc%23d", "/api/v1/views/a%2Fb%3Fc%23d", "/api/v1/views/a%2Fb%3Fc%23d/shares",
                "/api/v1/views/a%2Fb%3Fc%23d/public", "/api/v1/streams/a%2Fb%3Fc%23d/thumbnail"
            ),
            server.requests.map { it.target }
        )
    }

    @Test fun aRedirectIsNotFollowedSoTheTokenStaysWithTheServer() {
        TestHttpServer { valid(it) }.use { other ->
            answer = { r -> TestResponse(302, ByteArray(0), headers = listOf("Location" to "${other.baseUrl}${r.target}")) }
            calls.forEach { (name, _, call) ->
                val error = assertFailsWith<ViewerApiError.Unexpected>(name) { runBlocking { call(server.baseUrl, "t") } }
                assertEquals(302, error.status, name)
            }
            assertTrue(other.requests.isEmpty())
        }
    }

    @Test fun anAnswerOverTheSizeLimitIsNotRead() {
        val padding = " ".repeat(1_100_000)
        answer = { r ->
            val answer = valid(r)
            when {
                r.target.endsWith("/thumbnail") -> picture(ByteArray(1_100_000))
                r.method == "DELETE" -> json(404, """{"error":"view_not_found"$padding}""")
                else -> TestResponse(answer.status, answer.body + padding.encodeToByteArray(), answer.contentType)
            }
        }
        calls.forEach { (name, _, call) ->
            val error = assertFailsWith<ViewerApiError.Unexpected>(name) { runBlocking { call(server.baseUrl, "t") } }
            assertEquals("", error.code, name)
        }
        answer = { r -> valid(r).let { TestResponse(it.status, it.body + " ".repeat(1_000_000).encodeToByteArray(), it.contentType) } }
        assertEquals(ViewSummary("v1", "Akcja Odra", 6), runBlocking { api.views(server.baseUrl, "t") }.own.single())
    }

    @Test fun aDeadServerIsANetworkError() {
        server.resetConnections()
        calls.forEach { (name, _, call) -> assertFailsWith<ViewerApiError.Network>(name) { runBlocking { call(server.baseUrl, "t") } } }
    }

    @Test fun noTokenInTheLog() {
        val failures = mutableListOf<Throwable>()
        val lines = TestLogger.capture {
            answer = { valid(it) }
            calls.forEach { (_, _, call) -> runBlocking { call(server.baseUrl, "TOKEN-SECRET") } }
            answer = { json(401, """{"error":"Bearer TOKEN-SECRET"}""") }
            calls.forEach { (name, _, call) -> failures += assertFailsWith<ViewerApiError>(name) { runBlocking { call(server.baseUrl, "TOKEN-SECRET") } } }
            answer = { picture(jpeg + ByteArray(1024 * 1024)) }
            failures += assertFailsWith<ViewerApiError.Unexpected> { runBlocking { api.thumbnail(server.baseUrl, "TOKEN-SECRET", "s1") } }
            server.resetConnections()
            calls.forEach { (name, _, call) -> failures += assertFailsWith<ViewerApiError.Network>(name) { runBlocking { call(server.baseUrl, "TOKEN-SECRET") } } }
        }
        val texts = lines + failures.map { it.stackTraceToString() }
        assertFalse(texts.any { it.contains("TOKEN-SECRET") || it.contains("Bearer") || it.contains("JPEG-MARKER") }, texts.joinToString("\n"))
    }
}
