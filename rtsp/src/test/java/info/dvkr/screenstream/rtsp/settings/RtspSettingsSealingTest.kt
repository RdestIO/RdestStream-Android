package info.dvkr.screenstream.rtsp.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import com.elvishew.xlog.LogLevel
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.settings.SecretsUnavailableException
import info.dvkr.screenstream.common.settings.SettingsSecrets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.security.KeyStoreException
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RtspSettingsSealingTest {

    /** Reversible, and the secret never appears in what it returns. */
    private object FakeSecrets : SettingsSecrets {
        override fun seal(plain: String): String = "x:" + Base64.Default.encode(plain.encodeToByteArray().map { (it.toInt() xor 0x5A).toByte() }.toByteArray())
        override fun open(sealed: String): String? = sealed.takeIf { it.startsWith("x:") }
            ?.let { Base64.Default.decode(it.removePrefix("x:")).map { b -> (b.toInt() xor 0x5A).toByte() }.toByteArray().decodeToString() }
    }

    private val dir = Files.createTempDirectory("rtsp-settings").toFile()
    private val file = File(dir, "RTSP_settings.preferences_pb")
    private val address = "rtsps://s-7f3a2b:PUBLISH-SECRET@rtc.example.com:8322/s-7f3a2b"

    @BeforeTest fun setUp() { runCatching { XLog.init(LogLevel.NONE) } }
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private object SealFails : SettingsSecrets {
        override fun seal(plain: String): String = throw SecretsUnavailableException(KeyStoreException("busy"))
        override fun open(sealed: String): String? = FakeSecrets.open(sealed)
    }

    private object OpenFails : SettingsSecrets {
        override fun seal(plain: String): String = FakeSecrets.seal(plain)
        override fun open(sealed: String): String? = throw SecretsUnavailableException(KeyStoreException("locked"))
    }

    private suspend fun <T> withSettings(secrets: SettingsSecrets = FakeSecrets, block: suspend (RtspSettingsImpl) -> T): T {
        val job = SupervisorJob()
        try { return block(RtspSettingsImpl(secrets, CoroutineScope(Dispatchers.IO + job)) { file }) } finally { job.cancelAndJoin() }
    }

    private suspend fun RtspSettingsImpl.address(expected: String): String =
        withTimeout(10_000) { data.first { it.serverAddress == expected }.serverAddress }

    private fun fileText() = String(file.readBytes(), Charsets.ISO_8859_1)

    @Test fun theAddressWithItsCredentialsIsStoredSealed() = runBlocking {
        withSettings { it.updateData { copy(serverAddress = address, mode = RtspSettings.Values.Mode.CLIENT) } }
        assertFalse(fileText().contains("PUBLISH-SECRET"))
        assertFalse(fileText().contains("rtc.example.com"))
        assertEquals(address, withSettings { it.address(address) })
    }

    @Test fun aClearTextAddressOfAnOlderReleaseIsSealedOnTheFirstRead() = runBlocking {
        val job = SupervisorJob()
        PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }.edit { it[RtspSettings.Key.SERVER_ADDRESS] = address }
        job.cancelAndJoin()
        assertTrue(fileText().contains("PUBLISH-SECRET"))

        assertEquals(address, withSettings { it.address(address) })
        assertFalse(fileText().contains("PUBLISH-SECRET"))
    }

    // `Any`, not the declared type: the same test ran against the version that returned nothing.
    @Test fun aWriteThatSealsReportsSuccess() = runBlocking {
        val result: Any = withSettings { it.updateData { copy(serverAddress = address) } }
        assertEquals(true, result)
    }

    @Test fun aWriteTheKeyCannotSealReportsFailureAndWritesNothing() = runBlocking {
        val result: Any = withSettings(SealFails) { it.updateData { copy(serverAddress = address) } }
        assertEquals(false, result)
        assertFalse(file.exists() && fileText().contains("rtc.example.com"))
        assertFalse(file.exists() && fileText().contains("SERVER_ADDRESS_SEALED"))
    }

    // `loaded` separates the stored settings from the defaults; an address whose key cannot be used reads as unreadable, not as none.
    @Test fun loadedFollowsTheFirstReadAndAnUnopenableAddressIsMarked() = runBlocking {
        withSettings { it.updateData { copy(serverAddress = address) } }
        val unreadable = withSettings(OpenFails) { settings -> withTimeout(10_000) { settings.loaded.first { it } }; settings.data.value }
        assertFalse(unreadable.serverAddressReadable)
        assertEquals(RtspSettings.Default.SERVER_ADDRESS, unreadable.serverAddress)

        val readable = withSettings { settings -> withTimeout(10_000) { settings.loaded.first { it } }; settings.data.value }
        assertTrue(readable.serverAddressReadable)
        assertEquals(address, readable.serverAddress)
    }

    // m1: the app offers no RTSP server mode; a stored or requested SERVER reads as CLIENT and is not written.
    @Test fun theModeIsAlwaysClient() = runBlocking {
        val job = SupervisorJob()
        PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }.edit {
            it[RtspSettings.Key.MODE] = RtspSettings.Values.Mode.SERVER.name
            it[RtspSettings.Key.KEEP_AWAKE] = !RtspSettings.Default.KEEP_AWAKE
        }
        job.cancelAndJoin()
        val read = withSettings { settings -> withTimeout(10_000) { settings.data.first { it.keepAwake != RtspSettings.Default.KEEP_AWAKE } } }
        assertEquals(RtspSettings.Values.Mode.CLIENT, read.mode)

        withSettings { it.updateData { copy(mode = RtspSettings.Values.Mode.SERVER) } }
        assertFalse(fileText().contains("SERVER"))
    }
}
