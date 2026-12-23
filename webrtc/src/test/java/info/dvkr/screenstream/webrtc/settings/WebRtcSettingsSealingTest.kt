package info.dvkr.screenstream.webrtc.settings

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

class WebRtcSettingsSealingTest {

    /** Reversible, and the secret never appears in what it returns. */
    private object FakeSecrets : SettingsSecrets {
        override fun seal(plain: String): String = "x:" + Base64.Default.encode(plain.encodeToByteArray().map { (it.toInt() xor 0x5A).toByte() }.toByteArray())
        override fun open(sealed: String): String? = sealed.takeIf { it.startsWith("x:") }
            ?.let { Base64.Default.decode(it.removePrefix("x:")).map { b -> (b.toInt() xor 0x5A).toByte() }.toByteArray().decodeToString() }
    }

    private val dir = Files.createTempDirectory("webrtc-settings").toFile()
    private val file = File(dir, "WebRTC_settings.preferences_pb")
    private val secret = "SECRET-SECRET-SECRET"

    @BeforeTest fun setUp() { runCatching { XLog.init(LogLevel.NONE) } }
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private object SealFails : SettingsSecrets {
        override fun seal(plain: String): String = throw SecretsUnavailableException(KeyStoreException("busy"))
        override fun open(sealed: String): String? = FakeSecrets.open(sealed)
    }

    private suspend fun <T> withSettings(secrets: SettingsSecrets = FakeSecrets, block: suspend (WebRtcSettingsImpl) -> T): T {
        val job = SupervisorJob()
        try { return block(WebRtcSettingsImpl(secrets, CoroutineScope(Dispatchers.IO + job)) { file }) } finally { job.cancelAndJoin() }
    }

    private suspend fun WebRtcSettingsImpl.password(expected: String): String =
        withTimeout(10_000) { data.first { it.password == expected }.password }

    private fun fileText() = String(file.readBytes(), Charsets.ISO_8859_1)

    @Test fun thePasswordIsStoredSealed() = runBlocking {
        withSettings { it.updateData { copy(whipUrl = "https://rtc.example.com/s-7f3a2b/whip", username = "s-7f3a2b", password = secret) } }
        assertFalse(fileText().contains(secret))
        assertTrue(fileText().contains("https://rtc.example.com/s-7f3a2b/whip"))
        assertEquals(secret, withSettings { it.password(secret) })
    }

    @Test fun aClearTextPasswordOfAnOlderReleaseIsSealedOnTheFirstRead() = runBlocking {
        val job = SupervisorJob()
        PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }.edit { it[WebRtcSettings.Key.PASSWORD] = secret }
        job.cancelAndJoin()
        assertTrue(fileText().contains(secret))

        assertEquals(secret, withSettings { it.password(secret) })
        assertFalse(fileText().contains(secret))
    }

    // `Any`, not the declared type: the same test ran against the version that returned nothing.
    @Test fun aWriteThatSealsReportsSuccess() = runBlocking {
        val result: Any = withSettings { it.updateData { copy(whipUrl = "https://rtc.example.com/s-7f3a2b/whip", password = secret) } }
        assertEquals(true, result)
    }

    @Test fun aWriteTheKeyCannotSealReportsFailureAndWritesNothing() = runBlocking {
        val result: Any = withSettings(SealFails) { it.updateData { copy(whipUrl = "https://rtc.example.com/s-7f3a2b/whip", password = secret) } }
        assertEquals(false, result)
        assertFalse(file.exists() && fileText().contains("rtc.example.com"))
    }
}
