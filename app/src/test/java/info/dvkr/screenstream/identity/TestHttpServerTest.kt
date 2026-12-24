package info.dvkr.screenstream.identity

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.parameters
import kotlinx.coroutines.runBlocking
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith

class TestHttpServerTest {

    @Test fun aCioClientReachesTheLocalServer() = runBlocking {
        TestHttpServer().use { server ->
            HttpClient(CIO).use { client ->
                assertEquals(200, client.get("${server.baseUrl}/api/v1/x?a=1") { header("X-Probe", "1") }.status.value)
            }
            val request = server.requests.single()
            assertEquals("GET", request.method); assertEquals("/api/v1/x?a=1", request.target); assertEquals("1", request.headers["x-probe"])
        }
    }

    @Test fun aPostBodyIsRecorded() = runBlocking {
        TestHttpServer().use { server ->
            HttpClient(CIO).use { it.submitForm("${server.baseUrl}/t", parameters { append("a", "1 2") }) }
            assertEquals("a=1+2", server.requests.single().body.decodeToString())
        }
    }

    @Test fun afterResetConnectionsNoRequestIsAnsweredAndThePortStaysTaken() = runBlocking {
        TestHttpServer().use { server ->
            HttpClient(CIO).use { client ->
                assertEquals(200, client.get("${server.baseUrl}/a").status.value)
                server.resetConnections()
                repeat(3) { assertFails { client.get("${server.baseUrl}/b") } }
            }
            Socket(InetAddress.getLoopbackAddress(), server.port).use { socket ->
                socket.soTimeout = 10_000
                assertFailsWith<SocketException> { socket.getInputStream().read() }
            }
            assertFailsWith<BindException> { ServerSocket(server.port, 1, InetAddress.getLoopbackAddress()).close() }
            assertEquals(listOf("/a"), server.requests.map { it.target })
        }
    }
}
