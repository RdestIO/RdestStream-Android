package info.dvkr.screenstream.common.settings

import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SealedSettingTest {

    /** XOR and base64 with a marker: reversible, and the secret never appears in what it returns. */
    private class FakeSecrets(private val mask: Int = 0x5A) : SettingsSecrets {
        override fun seal(plain: String): String = "x:" + Base64.Default.encode(plain.encodeToByteArray().map { (it.toInt() xor mask).toByte() }.toByteArray())
        override fun open(sealed: String): String? = sealed.takeIf { it.startsWith("x:") }
            ?.let { Base64.Default.decode(it.removePrefix("x:")).map { b -> (b.toInt() xor mask).toByte() }.toByteArray().decodeToString() }
    }

    private object LockedSecrets : SettingsSecrets {
        override fun seal(plain: String): String = throw SecretsUnavailableException(IllegalStateException("locked"))
        override fun open(sealed: String): String? = throw SecretsUnavailableException(IllegalStateException("locked"))
    }

    private val plainKey = stringPreferencesKey("DEVICE_TOKEN")
    private val sealedKey = stringPreferencesKey("DEVICE_TOKEN_SEALED")
    private val dir = Files.createTempDirectory("sealed-setting").toFile()
    private val file = File(dir, "pairing_settings.preferences_pb")
    private val secret = "TOKEN-SECRET-123"

    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private suspend fun <T> withStore(migrations: List<DataMigration<Preferences>> = emptyList(), block: suspend (DataStore<Preferences>) -> T): T {
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(migrations = migrations, scope = CoroutineScope(Dispatchers.IO + job)) { file }
        try { return block(store) } finally { job.cancelAndJoin() }
    }

    private fun fileText(): String = String(file.readBytes(), Charsets.ISO_8859_1)

    @Test fun aWrittenSecretReadsBackAndIsNotInTheFile() = runBlocking {
        val setting = SealedSetting(plainKey, sealedKey, FakeSecrets())
        withStore { store -> store.edit { setting.write(it, secret) } }
        assertFalse(fileText().contains(secret))
        assertFalse(fileText().contains("DEVICE_TOKEN\u0012"), "no clear-text key")
        assertEquals(secret, withStore { setting.read(it.data.first()) })
    }

    @Test fun anEmptyValueRemovesBothKeys() = runBlocking {
        val setting = SealedSetting(plainKey, sealedKey, FakeSecrets())
        withStore { store -> store.edit { it[plainKey] = secret; setting.write(it, secret) } }
        withStore { store -> store.edit { setting.write(it, "") } }
        val stored = withStore { it.data.first() }
        assertNull(stored[plainKey]); assertNull(stored[sealedKey])
    }

    @Test fun aPlainTextValueOfAnOlderReleaseIsSealedOnTheFirstReadAndTheClearTextRemoved() = runBlocking {
        withStore { store -> store.edit { it[plainKey] = secret; it[stringPreferencesKey("STREAM_NAME")] = "Kamera" } }
        assertTrue(fileText().contains(secret), "the fixture is a clear-text store")

        val setting = SealedSetting(plainKey, sealedKey, FakeSecrets())
        val read = withStore(listOf(setting.migration())) { store -> store.data.first().let { setting.read(it) to it } }
        assertEquals(secret, read.first)
        assertNull(read.second[plainKey])
        assertEquals("Kamera", read.second[stringPreferencesKey("STREAM_NAME")])
        assertFalse(fileText().contains(secret))
    }

    @Test fun whileTheKeyIsUnavailableTheClearTextValueStaysForTheNextStart() = runBlocking {
        withStore { store -> store.edit { it[plainKey] = secret } }
        var told = 0
        val locked = SealedSetting(plainKey, sealedKey, LockedSecrets)
        val stored = withStore(listOf(locked.migration { told++ })) { it.data.first() }
        assertEquals(secret, stored[plainKey]); assertEquals(1, told)
        assertEquals(secret, locked.read(stored))

        val setting = SealedSetting(plainKey, sealedKey, FakeSecrets())
        assertEquals(secret, withStore(listOf(setting.migration())) { setting.read(it.data.first()) })
        assertFalse(fileText().contains(secret))
    }

    @Test fun aSealedRecordOfAnotherKeyReadsAsNothing() = runBlocking {
        withStore { store -> store.edit { SealedSetting(plainKey, sealedKey, FakeSecrets()).write(it, secret) } }
        val other = object : SettingsSecrets by FakeSecrets(mask = 0x11) {
            override fun open(sealed: String): String? = null
        }
        assertEquals("", withStore { SealedSetting(plainKey, sealedKey, other).read(it.data.first()) })
    }

    @Test fun aKeyThatCannotBeUsedIsReportedNotReadAsNothing() = runBlocking {
        withStore { store -> store.edit { SealedSetting(plainKey, sealedKey, FakeSecrets()).write(it, secret) } }
        val stored = withStore { it.data.first() }
        assertFailsWith<SecretsUnavailableException> { SealedSetting(plainKey, sealedKey, LockedSecrets).read(stored) }
        Unit
    }
}
