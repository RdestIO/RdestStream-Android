package info.dvkr.screenstream.common.update

/**
 * One released version and what changed in it, in every language the release notes were written in.
 *
 * [notes] is keyed by a lowercase two-letter language code ("pl", "en"). The server serves whatever
 * the release wrote; the app picks with [ChangelogSelector.notesFor] and never assumes a key exists.
 */
public data class ChangelogEntry(
    public val version: String,
    public val versionCode: Int,
    public val date: String,
    public val notes: Map<String, List<String>>
)

/**
 * Turns the full changelog the server publishes into "what you would get by updating", which is the
 * only question the update card asks.
 *
 * Pure on purpose: this is the part of the feature a JVM test can hold, and the two rules it encodes
 * are both easy to get subtly wrong. Entries at or below the installed version code are not "changes
 * since the installed version" even when their version NAME looks newer, and a language the notes were
 * never written in must degrade to something readable rather than to an empty card.
 */
public object ChangelogSelector {

    /** Fallback order when the requested language is missing, before giving up on the entry. */
    private val FALLBACK_LANGUAGES = listOf("en", "pl")

    /**
     * Entries strictly newer than [installedVersionCode], newest first.
     *
     * Strictly: the installed version's own notes are not "what changes if I update". Version codes
     * are the only ordering the app trusts, because the name is a human label and has been reused
     * across builds before.
     */
    public fun since(installedVersionCode: Int, entries: List<ChangelogEntry>): List<ChangelogEntry> =
        entries.asSequence()
            .filter { it.versionCode > installedVersionCode }
            .distinctBy { it.versionCode }
            .sortedByDescending { it.versionCode }
            .toList()

    /**
     * The notes to show for [entry], given the viewer's [languageTag] ("pl", "pl-PL", "en-GB", …).
     *
     * Matching is on the primary subtag only, so a regional variant reads its own language. When the
     * release did not write that language, English is tried, then Polish, then whatever the entry
     * actually carries: a changelog in the wrong language beats a blank dialog.
     */
    public fun notesFor(entry: ChangelogEntry, languageTag: String): List<String> {
        val primary = languageTag.substringBefore('-').substringBefore('_').lowercase()
        val byPrimary = entry.notes[primary]
        if (byPrimary.isNullOrEmpty().not()) return byPrimary!!
        FALLBACK_LANGUAGES.forEach { fallback ->
            val notes = entry.notes[fallback]
            if (notes.isNullOrEmpty().not()) return notes!!
        }
        return entry.notes.values.firstOrNull { it.isNotEmpty() } ?: emptyList()
    }
}
