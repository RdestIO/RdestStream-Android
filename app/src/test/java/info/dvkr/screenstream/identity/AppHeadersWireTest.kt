package info.dvkr.screenstream.identity

import info.dvkr.screenstream.upload.TestLogger
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import kotlinx.coroutines.runBlocking
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppHeadersWireTest {

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @Test fun aNonAsciiModelTravelsAsAscii() = runBlocking {
        val headers = AppHeaders(AppIdentity("1.11.0", 41, 30, "11", "华为", "P30\u0000").headers(), pairedServer = { "http://127.0.0.1" }) { null }
        TestHttpServer().use { server ->
            HttpClient(CIO) { headers.install(this) }.use { it.get("${server.baseUrl}/api/v1/app") }
            val request = server.requests.single()
            assertEquals("%E5%8D%8E%E4%B8%BA P30", request.headers["x-rdest-device-model"])
            assertTrue(request.rawHead.all { it.toInt() in 0x20..0x7E || it.toInt() == 0x0D || it.toInt() == 0x0A })
        }
    }
}
