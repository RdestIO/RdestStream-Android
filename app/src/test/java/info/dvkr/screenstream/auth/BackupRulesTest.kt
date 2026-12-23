package info.dvkr.screenstream.auth

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals

class BackupRulesTest {

    private val onlyTheAppSettings = setOf("./datastore/app_settings.preferences_pb")

    private fun root(path: String): Element {
        val file = listOf(path, "app/$path").map(::File).firstOrNull { it.isFile } ?: error("$path not found from ${File("").absolutePath}")
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
    }

    private fun Element.elements(tag: String): List<Element> = getElementsByTagName(tag).let { list -> (0 until list.length).map { list.item(it) as Element } }
    private fun Element.includedPaths(): Set<String> = elements("include").map { it.getAttribute("path") }.toSet()

    @Test fun theFullBackupHoldsOnlyTheAppSettings() = assertEquals(onlyTheAppSettings, root("src/main/res/xml/backup_rules.xml").includedPaths())

    @Test fun cloudBackupAndDeviceTransferHoldOnlyTheAppSettings() {
        val rules = root("src/main/res/xml/data_extraction_rules.xml")
        assertEquals(onlyTheAppSettings, rules.includedPaths())
        listOf("cloud-backup", "device-transfer").forEach { section -> assertEquals(onlyTheAppSettings, rules.elements(section).single().includedPaths(), section) }
    }

    @Test fun theManifestAppliesBothRuleFiles() {
        val application = root("src/main/AndroidManifest.xml").elements("application").single()
        assertEquals("@xml/backup_rules", application.getAttribute("android:fullBackupContent"))
        assertEquals("@xml/data_extraction_rules", application.getAttribute("android:dataExtractionRules"))
    }
}
