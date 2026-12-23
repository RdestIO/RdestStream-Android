package info.dvkr.screenstream.pairing

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * No server address is compiled in: the device learns it by pairing. The composables and the update controller are not run by a JVM test,
 * so their use of the paired server is pinned in the source text.
 */
class NoBuiltInServerContractTest {

    private val root: File = listOf(File(".."), File(".")).firstOrNull { File(it, "settings.gradle.kts").isFile }
        ?: error("repository root not found from ${File("").absolutePath}")

    private fun source(path: String): String = File(root, "app/src/main/$path").readText()

    @Test fun thePairingScreenAlwaysAsksForTheServerAddress() {
        val screen = source("java/info/dvkr/screenstream/pairing/PairingScreen.kt")
        assertFalse("showServerUrlField" in screen)
        assertEquals(1, screen.split("label = { Text(text = stringResource(R.string.app_pairing_server_url)) }").size - 1)
        assertFalse("showServerUrlField" in source("java/info/dvkr/screenstream/ui/tabs/stream/StreamTabContent.kt"))
    }

    @Test fun theUpdaterAsksOnlyThePairedServer() {
        val controller = source("java/info/dvkr/screenstream/update/AppUpdateController.kt")
        assertFalse(".serverBaseUrl" in controller)
        assertEquals(3, controller.split("pairingSettings.data.value.pairedServer()").size - 1)
    }

    @Test fun theAboutTabOffersUpdatesOnlyWhenPaired() {
        val tab = source("java/info/dvkr/screenstream/ui/tabs/about/AboutTabContent.kt")
            .substringAfter("public fun AboutTabContent(").substringBefore("private fun AppUpdateContent(")
        assertEquals(1, tab.split("AppUpdateContent(").size - 1)
        assertTrue(tab.substringBefore("AppUpdateContent(").trimEnd().endsWith("if (pairing.value.pairedServer() != null) {"))
    }

    @Test fun theAppHeadersFollowThePairing() =
        assertTrue("pairedServer = { pairing.data.value.pairedServer() }" in source("java/info/dvkr/screenstream/AppKoinModule.kt"))

    // The About tab links the maintainer's website; no other main source of any module names one of the maintainer's hosts.
    @Test fun noMainSourceNamesAMaintainerHost() {
        val allowed = mapOf(
            "app/src/main/java/info/dvkr/screenstream/ui/tabs/about/AboutTabContent.kt" to 1,
            "app/src/main/res/values/strings.xml" to 1
        )
        val found = root.listFiles().orEmpty().filter { File(it, "src/main").isDirectory }
            .flatMap { module -> File(module, "src/main").walk().filter { it.isFile && it.extension in setOf("kt", "java", "xml") }.toList() }
            .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText().split("rdest.io").size - 1 }
            .filterValues { it > 0 }
        assertEquals(allowed, found)
    }
}
