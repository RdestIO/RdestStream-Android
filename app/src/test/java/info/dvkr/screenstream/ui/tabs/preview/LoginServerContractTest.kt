package info.dvkr.screenstream.ui.tabs.preview

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.identity.AppIdentity
import info.dvkr.screenstream.identity.TestHttpServer
import info.dvkr.screenstream.identity.TestResponse
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.viewer.ViewerApi
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A login server other than the paired one gets the viewer calls only, without the app's identification headers. */
class LoginServerContractTest {

    private val config = TestResponse(body = """{"issuer":"https://auth.example.com","client_id":"web","app_client_id":"app"}""".encodeToByteArray())
    private val paired = TestHttpServer { config }
    private val other = TestHttpServer { config }

    // Another host than the paired server's 127.0.0.1: the headers follow the host.
    private val otherBase = other.baseUrl.replace("127.0.0.1", "localhost")
    private val headers = AppHeaders(AppIdentity("1.15.0", 48, 30, "11", "Bullitt", "S62 Pro").headers(), pairedServer = { paired.baseUrl }) { null }
    private val api = ViewerApi(headers, ServerUrlPolicy(allowHttp = true))

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()
    @AfterTest fun tearDown() { paired.close(); other.close() }

    @Test fun theIdentificationHeadersGoOnlyToThePairedServer() = runBlocking {
        api.config(otherBase)
        api.config(paired.baseUrl)
        assertNull(other.requests.single().headers["x-rdest-app-version"])
        assertEquals("1.15.0", paired.requests.single().headers["x-rdest-app-version"])
    }

    private fun source(path: String): String =
        listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }?.readText() ?: error("$path not found")

    // The entered address lives in the view model; the pairing, the updater and uploads read the paired server only. A source check: the
    // view model needs a main dispatcher, which a JVM test gets only from kotlinx-coroutines-test, not in the build.
    @Test fun theEnteredAddressIsNeverWrittenToThePairing() {
        val viewModel = source("java/info/dvkr/screenstream/ui/tabs/preview/PreviewTabViewModel.kt")
        assertFalse("pairingSettings.updateData" in viewModel)
        assertTrue("LoginServer.of(entered, loaded, data)" in viewModel)
        val login = viewModel.substringAfter("fun login(address: String) {").substringBefore("\n    }\n")
        assertTrue(login.startsWith("\n        val server = LoginServer.entered(address) ?: return"), login)
        assertTrue("startLogin(server)" in login, login)
        val start = viewModel.substringAfter("private fun startLogin(").substringBefore("\n    }\n")
        assertTrue("authSession.beginLogin(server)" in start, start)
    }

    // The updater, uploads and the device endpoints take their server from the pairing; the login server cannot reach them.
    @Test fun updatesUploadsAndDeviceCallsNeverReadTheLoginServer() {
        listOf(
            "java/info/dvkr/screenstream/update/AppUpdateController.kt",
            "java/info/dvkr/screenstream/upload/UploadController.kt",
            "java/info/dvkr/screenstream/upload/UploadRunner.kt",
            "java/info/dvkr/screenstream/remote/RemoteStopController.kt",
            "java/info/dvkr/screenstream/remote/ServerRecordingController.kt",
            "java/info/dvkr/screenstream/remote/StopReporter.kt"
        ).forEach { path ->
            val text = source(path)
            listOf("AuthSession", "authSession", "LoginServer", "AuthState").forEach { assertFalse(it in text, "$path mentions $it") }
        }
        val updater = source("java/info/dvkr/screenstream/update/AppUpdateController.kt")
        assertEquals(3, Regex("""val baseUrl = pairingSettings\.data\.value\.pairedServer\(\)""").findAll(updater).count())
        assertFalse(Regex("""appUpdateApi\.\w+\((?!\s*baseUrl)""").containsMatchIn(updater), "an update call with another server")
    }
}
