package info.dvkr.screenstream.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import info.dvkr.screenstream.upload.TestLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AuthStoreTest {

    private val dir = Files.createTempDirectory("auth-store").toFile()
    private val file = File(dir, "auth_session.preferences_pb")
    private val keyA = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val keyB = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val endpoints = OidcEndpoints(
        "https://auth.example.com", "https://auth.example.com/oauth/v2/authorize", "https://auth.example.com/oauth/v2/token",
        "https://auth.example.com/oidc/v1/end_session", "https://auth.example.com/oauth/v2/revoke"
    )
    private val session = Session("https://stream.example.com", "123@ss", endpoints, "ACCESS-1", 1_000_000L, 3_600_000L, "REFRESH-1", "jan")
    private val pending = PendingLogin("https://stream.example.com", "123@ss", endpoints, "STATE-1", "VERIFIER-1", 1_000L)

    private suspend fun <T> withStore(key: SecretKey, block: suspend (AuthStore) -> T): T = withStore(AesGcmBox { key }) { store, _ -> block(store) }

    private suspend fun <T> withStore(box: SecretBox, block: suspend (AuthStore, DataStore<Preferences>) -> T): T {
        val job = SupervisorJob(); val scope = CoroutineScope(Dispatchers.IO + job)
        val dataStore = AuthStore.dataStore(scope) { file }
        try { return block(AuthStore(dataStore, box), dataStore) } finally { job.cancelAndJoin() }
    }

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    @Test fun anEmptyStoreIsLoggedOut() = runBlocking { withStore(keyA) { assertEquals(StoredAuth(), it.read()) } }

    @Test fun aSessionSurvivesARestart() = runBlocking {
        withStore(keyA) { it.write(StoredAuth(session = session)) }; assertEquals(StoredAuth(session = session), withStore(keyA) { it.read() })
    }

    @Test fun aPendingLoginSurvivesARestart() = runBlocking {
        withStore(keyA) { it.write(StoredAuth(pending = pending)) }; assertEquals(StoredAuth(pending = pending), withStore(keyA) { it.read() })
    }

    // The value is base64, which has no '-': the markers are looked for in the file and in the value decoded.
    private suspend fun storedTexts(): List<String> {
        val value = withStore(AesGcmBox { keyA }) { _, dataStore -> assertNotNull(dataStore.data.first()[AuthStore.KEY]) }
        return listOf(String(file.readBytes(), Charsets.ISO_8859_1), String(Base64.Default.decode(value), Charsets.ISO_8859_1))
    }

    @Test fun theFileHoldsNoTokenInClearText() = runBlocking {
        withStore(keyA) { it.write(StoredAuth(session = session)) }
        storedTexts().forEach { text -> listOf("ACCESS-1", "REFRESH-1").forEach { assertFalse(text.contains(it), it) } }
    }

    @Test fun theFileHoldsNoPendingSecretInClearText() = runBlocking {
        withStore(keyA) { it.write(StoredAuth(pending = pending)) }
        storedTexts().forEach { text -> listOf("STATE-1", "VERIFIER-1").forEach { assertFalse(text.contains(it), it) } }
    }

    @Test fun twoWritesOfOneSessionStoreDifferentValues() = runBlocking {
        val box = AesGcmBox { keyA }
        val values = (1..2).map { withStore(box) { store, dataStore -> store.write(StoredAuth(session = session)); dataStore.data.first()[AuthStore.KEY] } }
        assertNotEquals(values[0], values[1])
    }

    @Test fun aRecordTheKeyCannotOpenReadsAsLoggedOutAndIsCleared() = runBlocking {
        withStore(keyA) { it.write(StoredAuth(session = session)) }
        assertEquals(StoredAuth(), withStore(keyB) { it.read() }); assertEquals(StoredAuth(), withStore(keyA) { it.read() })
    }

    @Test fun aKeyThatCannotBeLoadedNowLeavesTheRecord() = runBlocking {
        withStore(keyA) { it.write(StoredAuth(session = session)) }
        val lines = TestLogger.capture {
            assertFailsWith<KeyUnavailableException> { runBlocking { withStore(AesGcmBox { throw KeyStoreException("key lost") }) { store, _ -> store.read() } } }
        }
        assertEquals(1, lines.size); assertEquals(StoredAuth(session = session), withStore(keyA) { it.read() })
    }

    @Test fun aWriteWithAKeyThatCannotBeUsedReplacesTheKeyAndTheRecordOpens() = runBlocking {
        var key: SecretKey? = null
        var replaced = 0
        val box = KeyReplacingBox(AesGcmBox { key ?: throw UnrecoverableKeyException("key unusable") }) { replaced++; key = keyB }
        withStore(box) { store, _ -> store.write(StoredAuth(session = session)) }
        assertEquals(1, replaced); assertEquals(StoredAuth(session = session), withStore(keyB) { it.read() })
    }

    @Test fun aWriteThatFailsAgainAfterTheKeyIsReplacedThrows() = runBlocking {
        var replaced = 0
        val box = KeyReplacingBox(AesGcmBox { throw UnrecoverableKeyException("key unusable") }) { replaced++ }
        assertFailsWith<UnrecoverableKeyException> { withStore(box) { store, _ -> store.write(StoredAuth(session = session)) } }
        assertEquals(1, replaced)
    }

    // Only the value that did not open is removed: a record written meanwhile stays.
    @Test fun aRecordWrittenWhileTheOldOneFailsToOpenIsKept() = runBlocking {
        withStore(keyA) { it.write(StoredAuth(session = session)) }
        lateinit var current: DataStore<Preferences>
        val writesWhileOpening = object : SecretBox {
            private val otherKey = AesGcmBox { keyB }
            override fun seal(plain: ByteArray): ByteArray = otherKey.seal(plain)
            override fun open(sealed: ByteArray): ByteArray? =
                otherKey.open(sealed).also { runBlocking { current.edit { it[AuthStore.KEY] = "WRITTEN-MEANWHILE" } } }
        }
        withStore(writesWhileOpening) { store, dataStore ->
            current = dataStore
            assertEquals(StoredAuth(), store.read())
            assertEquals("WRITTEN-MEANWHILE", dataStore.data.first()[AuthStore.KEY])
        }
    }

    @Test fun anUnparsableRecordIsClearedWithOneWarningThatQuotesNothing() = runBlocking {
        val box = AesGcmBox { keyA }
        listOf(Base64.Default.encode(box.seal("""{"session":{"accessToken":"ACCESS-1"""".encodeToByteArray())), "ACCESS-1 is not base64").forEach { value ->
            withStore(box) { _, dataStore -> dataStore.edit { it[AuthStore.KEY] = value } }
            val lines = TestLogger.capture { runBlocking { assertEquals(StoredAuth(), withStore(keyA) { it.read() }) } }
            assertEquals(1, lines.size, value); assertFalse(lines.single().contains("ACCESS-1"), value)
            withStore(box) { _, dataStore -> assertNull(dataStore.data.first()[AuthStore.KEY], value) }
        }
    }

    @Test fun aDamagedFileReadsAsLoggedOut() = runBlocking { file.writeBytes(byteArrayOf(-1, 0, 19, 55)); assertEquals(StoredAuth(), withStore(keyA) { it.read() }) }

    @Test fun aFileThatCannotBeReadReadsAsLoggedOut() = runBlocking { file.mkdirs(); assertEquals(StoredAuth(), withStore(keyA) { it.read() }) }

    @Test fun writingAnEmptyRecordRemovesTheEntry() = runBlocking {
        withStore(keyA) { it.write(StoredAuth(session = session)); it.write(StoredAuth()) }
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("AUTH"))
    }

    @Test fun theRecordsPrintNoSecret() {
        assertFalse(session.toString().contains("ACCESS-1")); assertFalse(pending.toString().contains("VERIFIER-1")); assertFalse(pending.toString().contains("STATE-1"))
        val printed = StoredAuth(session, pending).toString()
        listOf("ACCESS-1", "REFRESH-1", "STATE-1", "VERIFIER-1").forEach { assertFalse(printed.contains(it), printed) }
    }
}
