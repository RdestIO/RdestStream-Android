package info.dvkr.screenstream.common.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChangelogSelectorTest {

    private fun entry(code: Int, version: String = "x", vararg notes: Pair<String, List<String>>) =
        ChangelogEntry(version = version, versionCode = code, date = "2026-09-23", notes = notes.toMap())

    private val feed = listOf(
        entry(27, "1.4.1", "pl" to listOf("Autostart bąbelka"), "en" to listOf("Bubble autostart")),
        entry(29, "1.4.3", "pl" to listOf("Pasek Offline znika sam"), "en" to listOf("Offline banner clears itself")),
        entry(28, "1.4.2", "pl" to listOf("Kolor bąbelka"), "en" to listOf("Bubble colour")),
        entry(25, "1.3.4", "pl" to listOf("Aktualizacje w aplikacji"), "en" to listOf("In-app updates"))
    )

    @Test
    fun returnsOnlyNewerEntriesNewestFirst() {
        val selected = ChangelogSelector.since(installedVersionCode = 27, entries = feed)
        assertEquals(listOf(29, 28), selected.map { it.versionCode })
    }

    @Test
    fun theInstalledVersionIsNotAChange() {
        // 29 is what the device runs; "what changes if I update" must not include it.
        val selected = ChangelogSelector.since(installedVersionCode = 29, entries = feed)
        assertTrue(selected.isEmpty())
    }

    @Test
    fun aFreshInstallSeesEverything() {
        assertEquals(listOf(29, 28, 27, 25), ChangelogSelector.since(0, feed).map { it.versionCode })
    }

    @Test
    fun duplicateVersionCodesCollapse() {
        val duplicated = feed + entry(29, "1.4.3-hotfix", "pl" to listOf("Kopia"))
        val selected = ChangelogSelector.since(28, duplicated)
        assertEquals(listOf(29), selected.map { it.versionCode })
        assertEquals("1.4.3", selected.single().version)
    }

    @Test
    fun picksTheViewersLanguageIncludingRegionalVariants() {
        val e = feed.first { it.versionCode == 29 }
        assertEquals(listOf("Pasek Offline znika sam"), ChangelogSelector.notesFor(e, "pl"))
        assertEquals(listOf("Pasek Offline znika sam"), ChangelogSelector.notesFor(e, "pl-PL"))
        assertEquals(listOf("Offline banner clears itself"), ChangelogSelector.notesFor(e, "en-GB"))
    }

    @Test
    fun anUnwrittenLanguageFallsBackInsteadOfShowingNothing() {
        val e = feed.first { it.versionCode == 29 }
        assertEquals(listOf("Offline banner clears itself"), ChangelogSelector.notesFor(e, "de"))

        val plOnly = entry(30, "1.5.0", "pl" to listOf("Tylko po polsku"))
        assertEquals(listOf("Tylko po polsku"), ChangelogSelector.notesFor(plOnly, "de"))

        val exotic = entry(31, "1.5.1", "fr" to listOf("Seulement en français"))
        assertEquals(listOf("Seulement en français"), ChangelogSelector.notesFor(exotic, "en"))
    }

    @Test
    fun anEmptyLanguageListIsTreatedAsMissing() {
        val e = entry(32, "1.5.2", "pl" to emptyList(), "en" to listOf("Only English filled in"))
        assertEquals(listOf("Only English filled in"), ChangelogSelector.notesFor(e, "pl"))
        assertEquals(emptyList(), ChangelogSelector.notesFor(entry(33, "1.5.3"), "pl"))
    }
}
