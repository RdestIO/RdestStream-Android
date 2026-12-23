package info.dvkr.screenstream.pairing

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The WHEP clients are built inside lazy lambdas of the Koin module that no JVM test resolves, so their policy is pinned in the source. */
class ServerAddressContractTest {

    private val root: File = listOf(File(".."), File(".")).firstOrNull { File(it, "settings.gradle.kts").isFile }
        ?: error("repository root not found from ${File("").absolutePath}")

    private fun source(path: String): String = File(root, "app/src/main/java/info/dvkr/screenstream/$path").readText()

    @Test fun theWhepClientsGetTheOneServerUrlPolicyOfTheBuildType() {
        val koin = source("AppKoinModule.kt")
        assertEquals(1, koin.split("ServerUrlPolicy(allowHttp = BuildConfig.DEBUG)").size - 1)
        assertEquals(2, koin.split("whepClients = lazy { WhepHttpSignaling.newClients(serverUrlPolicy = serverUrlPolicy) }").size - 1)
        assertEquals(2, koin.split("val serverUrlPolicy: ServerUrlPolicy = get()").size - 1)
    }
}
