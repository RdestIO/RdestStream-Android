package info.dvkr.screenstream.pairing

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import info.dvkr.screenstream.auth.AesGcmBox
import info.dvkr.screenstream.auth.BoxSettingsSecrets
import info.dvkr.screenstream.common.settings.SecretsUnavailableException
import info.dvkr.screenstream.common.settings.SettingsSecrets
import info.dvkr.screenstream.upload.TestLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.security.KeyStoreException
import javax.crypto.KeyGenerator
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PairingSettingsSealingTest {

    private val dir = Files.createTempDirectory("pairing-settings").toFile()
    private val file = File(dir, "pairing_settings.preferences_pb")
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val secrets = BoxSettingsSecrets(AesGcmBox { key })
    private val token = "DEVICE-TOKEN-SECRET-1"

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private suspend fun <T> withSettings(s: SettingsSecrets = secrets, block: suspend (PairingSettingsImpl) -> T): T {
        val job = SupervisorJob()
        try { return block(PairingSettingsImpl(s, CoroutineScope(Dispatchers.IO + job), retryDelayMs = { 20 }) { file }) } finally { job.cancelAndJoin() }
    }

    private suspend fun PairingSettingsImpl.awaitLoaded(): PairingSettings.Data { loaded.first { it }; return data.value }

    private fun fileText() = String(file.readBytes(), Charsets.ISO_8859_1)

    @Test fun theTokenIsStoredSealedAndReadBack() = runBlocking {
        withSettings { it.awaitLoaded(); it.updateData { copy(serverBaseUrl = "https://stream.example.com", deviceToken = token) } }
        assertFalse(fileText().contains(token))
        assertTrue(fileText().contains("https://stream.example.com"))
        val read = withSettings { it.awaitLoaded() }
        assertEquals(token, read.deviceToken)
        assertEquals("https://stream.example.com", read.pairedServer())
    }

    @Test fun aClearTextTokenOfAnOlderReleaseIsSealedOnTheFirstStart() = runBlocking {
        val job = SupervisorJob()
        PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }.edit {
            it[PairingSettings.Key.SERVER_BASE_URL] = "https://stream.example.com"; it[PairingSettings.Key.DEVICE_TOKEN] = token
        }
        job.cancelAndJoin()
        assertTrue(fileText().contains(token))

        assertEquals(token, withSettings { it.awaitLoaded() }.deviceToken)
        assertFalse(fileText().contains(token))
        assertEquals(token, withSettings { it.awaitLoaded() }.deviceToken)
    }

    @Test fun unpairingRemovesTheSealedToken() = runBlocking {
        withSettings { it.awaitLoaded(); it.updateData { copy(serverBaseUrl = "https://stream.example.com", deviceToken = token) } }
        withSettings { it.awaitLoaded(); it.updateData { copy(deviceToken = PairingSettings.Default.DEVICE_TOKEN) } }
        val read = withSettings { it.awaitLoaded() }
        assertEquals("", read.deviceToken); assertEquals("https://stream.example.com", read.serverBaseUrl)
        assertFalse(fileText().contains("DEVICE_TOKEN_SEALED"))
    }

    private val sealFails = object : SettingsSecrets {
        override fun seal(plain: String): String = throw SecretsUnavailableException(KeyStoreException("busy"))
        override fun open(sealed: String): String? = secrets.open(sealed)
    }

    // `Any`, not the declared type: the same test ran against the version that returned nothing.
    @Test fun aWriteThatSealsReportsSuccess() = runBlocking {
        val result: Any = withSettings { it.awaitLoaded(); it.updateData { copy(serverBaseUrl = "https://stream.example.com", deviceToken = token) } }
        assertEquals(true, result)
    }

    @Test fun aWriteTheKeyCannotSealReportsFailureAndWritesNothing() = runBlocking {
        val result: Any = withSettings(sealFails) { it.awaitLoaded(); it.updateData { copy(serverBaseUrl = "https://stream.example.com", deviceToken = token) } }
        assertEquals(false, result)
        val read = withSettings { it.awaitLoaded() }
        assertEquals("", read.deviceToken)
        assertEquals(PairingSettings.Default.SERVER_BASE_URL, read.serverBaseUrl)
    }

    // A Keystore that cannot be used must not make a paired device look unpaired, nor wipe the stored token.
    @Test fun whileTheKeyCannotBeUsedNothingIsPublishedOrWritten() = runBlocking {
        withSettings { it.awaitLoaded(); it.updateData { copy(serverBaseUrl = "https://stream.example.com", deviceToken = token) } }
        val locked = object : SettingsSecrets {
            override fun seal(plain: String): String = throw SecretsUnavailableException(KeyStoreException("busy"))
            override fun open(sealed: String): String? = throw SecretsUnavailableException(KeyStoreException("busy"))
        }
        withSettings(locked) { settings ->
            delay(300)
            assertFalse(settings.loaded.value)
            withTimeout(5_000) { settings.updateData { copy(deviceToken = "") } }
        }
        assertEquals(token, withSettings { it.awaitLoaded() }.deviceToken)
    }

    // m12: a key the Keystore could not use at the first read is tried again, so the pairing loads without an app restart.
    @Test fun aKeyThatBecomesUsableIsReadWithoutARestart() = runBlocking {
        withSettings { it.awaitLoaded(); it.updateData { copy(serverBaseUrl = "https://stream.example.com", deviceToken = token) } }
        val failures = java.util.concurrent.atomic.AtomicInteger(2)
        val flaky = object : SettingsSecrets {
            override fun seal(plain: String): String = secrets.seal(plain)
            override fun open(sealed: String): String? =
                if (failures.getAndDecrement() > 0) throw SecretsUnavailableException(KeyStoreException("busy")) else secrets.open(sealed)
        }
        val read = withSettings(flaky) { withTimeout(10_000) { it.awaitLoaded() } }
        assertEquals(token, read.deviceToken)
    }
}
