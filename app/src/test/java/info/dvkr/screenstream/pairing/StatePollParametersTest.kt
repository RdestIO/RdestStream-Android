package info.dvkr.screenstream.pairing

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.common.settings.VideoSourceType
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.identity.AppIdentity
import info.dvkr.screenstream.identity.TestHttpServer
import info.dvkr.screenstream.identity.TestResponse
import info.dvkr.screenstream.remote.PublishReport
import info.dvkr.screenstream.upload.TestLogger
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class StatePollParametersTest {

    private val marker = "2026-12-08T10:00:00.123456789Z"
    private val server = TestHttpServer { TestResponse(body = """{"stop_requested_at":"$marker","record_enabled":true}""".encodeToByteArray()) }
    private val api = PairingApi(AppHeaders(AppIdentity("1.11.0", 41, 30, "11", "Bullitt", "S62 Pro").headers(), pairedServer = { "http://127.0.0.1" }) { null }, ServerUrlPolicy(allowHttp = true))

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @AfterTest fun tearDown() = server.close()

    @Test fun aSingleStateReadCarriesNoParameters() = runBlocking {
        api.getState(server.baseUrl, "t")
        assertEquals("/api/v1/devices/me/state", server.requests.single().target)
    }

    @Test fun aPublicationPollCarriesSourceAndRecording() = runBlocking {
        api.pollState(server.baseUrl, "t", PublishReport(VideoSourceType.SCREEN, true))
        assertEquals("/api/v1/devices/me/state?source=screen&local_recording=1", server.requests.single().target)
    }

    @Test fun aPollWithoutAKnownSourceSendsOnlyRecording() = runBlocking {
        api.pollState(server.baseUrl, "t", PublishReport(null, false))
        assertEquals("/api/v1/devices/me/state?local_recording=0", server.requests.single().target)
    }

    @Test fun thePollStillReadsTheStopMarker() = runBlocking {
        assertEquals(marker, api.pollState(server.baseUrl, "t", PublishReport(VideoSourceType.USB_GRABBER, false)).stopRequestedAt)
    }
}
