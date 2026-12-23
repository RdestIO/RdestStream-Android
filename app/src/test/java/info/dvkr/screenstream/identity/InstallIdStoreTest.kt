package info.dvkr.screenstream.identity

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import info.dvkr.screenstream.upload.TestLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class InstallIdStoreTest {

    private val dir = Files.createTempDirectory("install-id").toFile()
    private val file = File(dir, "install_id.preferences_pb")
    private fun canonical(id: String) = assertEquals(UUID.fromString(id).toString(), id)

    private suspend fun <T> withStore(block: suspend (InstallIdStore, DataStore<Preferences>) -> T): T {
        val job = SupervisorJob(); val scope = CoroutineScope(Dispatchers.IO + job)
        val dataStore = InstallIdStore.dataStore(scope) { file }
        try { return block(InstallIdStore(dataStore, scope), dataStore) } finally { job.cancelAndJoin() }
    }

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    @Test fun theIdIsCreatedOnceAsACanonicalUuid() = runBlocking {
        withStore { store, _ -> val id = store.get(); canonical(id); assertEquals(id, store.get()) }
    }
    @Test fun aRestartReadsTheSameId() = runBlocking {
        val id = withStore { store, _ -> store.get() }
        assertEquals(id, withStore { store, _ -> store.get() })
    }
    @Test fun concurrentFirstReadsAgreeOnOneId() = runBlocking {
        withStore { store, _ -> assertEquals(1, (1..20).map { async(Dispatchers.IO) { store.get() } }.awaitAll().toSet().size) }
    }
    @Test fun anInvalidStoredValueIsReplaced() = runBlocking {
        withStore { _, dataStore -> dataStore.edit { it[InstallIdStore.KEY] = "not-a-uuid" } }
        withStore { store, _ -> val id = store.get(); assertNotEquals("not-a-uuid", id); canonical(id); assertEquals(id, store.get()) }
    }
    @Test fun aDamagedFileGivesANewId() = runBlocking {
        file.writeBytes(byteArrayOf(0xFF.toByte(), 0x00, 0x13, 0x37))
        withStore { store, _ -> canonical(store.get()) }
    }
}
