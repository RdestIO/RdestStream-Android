package info.dvkr.screenstream.network

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.common.net.ServerUrlRefusedException
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.identity.TestHttpServer
import info.dvkr.screenstream.identity.TestResponse
import info.dvkr.screenstream.pairing.PairingApi
import info.dvkr.screenstream.pairing.PairingApiError
import info.dvkr.screenstream.update.AppUpdateApi
import info.dvkr.screenstream.update.AppUpdateError
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.upload.UploadApi
import info.dvkr.screenstream.viewer.ViewerApi
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ServerUrlGuardTest {

    private val server = TestHttpServer()
    private val release = ServerUrlPolicy(allowHttp = false)
    private val debug = ServerUrlPolicy(allowHttp = true)
    private val headers = AppHeaders(emptyList(), pairedServer = { null }) { null }

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()
    @AfterTest fun tearDown() = server.close()

    private fun client(policy: ServerUrlPolicy) = HttpClient(CIO) { expectSuccess = false; refuseDisallowedServers(policy) }

    @Test fun releaseSendsNothingToAPlainHttpServer() = runBlocking {
        client(release).use { c -> assertFailsWith<ServerUrlRefusedException> { c.get("${server.baseUrl}/api/v1/config") } }
        assertTrue(server.requests.isEmpty())
    }

    @Test fun debugReachesAPlainHttpServer() = runBlocking {
        client(debug).use { c -> assertEquals(200, c.get("${server.baseUrl}/api/v1/config").status.value) }
        assertEquals(1, server.requests.size)
    }

    @Test fun anAddressWithUserInfoIsRefusedInBothVariants() = runBlocking {
        val withUser = server.baseUrl.replace("http://", "http://user:secret@")
        listOf(release, debug).forEach { policy -> client(policy).use { c -> assertFailsWith<ServerUrlRefusedException> { c.get(withUser) } } }
        assertTrue(server.requests.isEmpty())
    }

    // Pairing, the device endpoints, uploads, updates and the viewer API: each client refuses plain http by default (fail closed).
    @Test fun everyServerClientRefusesPlainHttpWithoutTheDebugPolicy() = runBlocking {
        val pairing = assertFailsWith<PairingApiError.InsecureServer> { PairingApi(headers).pair(server.baseUrl, "123456", "Phone") }
        assertIs<ServerUrlRefusedException>(pairing.cause)
        assertFailsWith<PairingApiError.InsecureServer> { PairingApi(headers, release).getConfig(server.baseUrl, "t") }
        assertFailsWith<AppUpdateError.Network> { AppUpdateApi(headers).getAppUpdate(server.baseUrl) }
        assertFailsWith<Exception> { UploadApi(headers).service(server.baseUrl, "t").status("u1") }
        assertFailsWith<Exception> { ViewerApi(headers).config(server.baseUrl) }
        assertTrue(server.requests.isEmpty())
    }

    // The pairing, upload and update clients follow redirects; each hop passes the guard, not only the first request.
    @Test fun aRedirectHopIsCheckedLikeTheFirstRequest() = runBlocking {
        val target = TestHttpServer()
        val withUser = target.baseUrl.replace("http://", "http://user:secret@")
        TestHttpServer { TestResponse(status = 302, headers = listOf("Location" to "$withUser/api/v1/app")) }.use { first ->
            assertFailsWith<AppUpdateError.Network> { AppUpdateApi(headers, debug).getAppUpdate(first.baseUrl) }
            assertEquals(1, first.requests.size)
        }
        target.use { assertTrue(it.requests.isEmpty()) }
    }

    // m9: an address the policy refuses for any reason is reported as refused, not as a network failure.
    @Test fun thePairingClientReportsAnAddressWithUserInfoAsRefused() = runBlocking {
        val withUser = server.baseUrl.replace("http://", "http://user:secret@")
        val failure = assertFailsWith<PairingApiError> { PairingApi(headers, debug).pair(withUser, "123456", "Phone") }
        assertIs<PairingApiError.InsecureServer>(failure)
        assertTrue(server.requests.isEmpty())
    }

    @Test fun theDebugPolicyLetsThePairingClientReachAPlainHttpServer() = runBlocking {
        assertFailsWith<PairingApiError.PinNotFound> {
            TestHttpServer { TestResponse(status = 404, body = """{"error":"pin_not_found"}""".encodeToByteArray()) }.use { s ->
                PairingApi(headers, debug).pair(s.baseUrl, "123456", "Phone")
            }
        }
        Unit
    }
}
