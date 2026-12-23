package info.dvkr.screenstream.viewer

import java.text.Collator
import java.text.Normalizer
import java.util.Locale

/** The team picker's choice. Team names are unique on the server, so a name stands for its team. */
internal sealed interface TeamChoice {
    data object All : TeamChoice

    data object NoTeam : TeamChoice

    data class Team(val name: String) : TeamChoice
}

/**
 * What a stream list shows: streams whose name holds [query] (case and diacritics aside, without the spaces around it), of [team], and
 * with [onlineOnly] only the live ones. Held in memory only.
 */
internal data class StreamFilter(val query: String = "", val team: TeamChoice = TeamChoice.All, val onlineOnly: Boolean = false) {

    /** The [rows] this filter shows, in their order, and the team picker's choices for all of [rows], sorted in [locale]'s order. */
    fun applyTo(rows: List<StreamRow>, locale: Locale): FilteredStreams {
        val options = TeamOptions.of(rows, locale)
        val team = options.effective(team)
        val needle = fold(query.trim())
        val shown = rows.filter { row ->
            (needle.isEmpty() || needle in fold(row.name)) && team.matches(row.team) && (!onlineOnly || row.live)
        }
        return FilteredStreams(shown, options, team)
    }

    /** A team choice [rows] no longer offer becomes all teams for good, so the team's return does not narrow the list by itself. */
    fun settled(rows: List<StreamRow>): StreamFilter {
        // The order of the teams does not matter here.
        val effective = TeamOptions.of(rows, Locale.ROOT).effective(team)
        return if (effective == team) this else copy(team = effective)
    }

    companion object {
        private val MARKS = Regex("\\p{Mn}+")

        // Letters with a stroke, which Unicode does not decompose into a base letter and a mark.
        private val STROKES = mapOf('ł' to 'l', 'đ' to 'd', 'ø' to 'o')

        /** [text] in lower case, without diacritics. */
        fun fold(text: String): String = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(MARKS, "")
            .map { STROKES[it] ?: it }
            .joinToString(separator = "")

        private fun TeamChoice.matches(team: String?): Boolean = when (this) {
            TeamChoice.All -> true
            TeamChoice.NoTeam -> team == null
            is TeamChoice.Team -> team == name
        }
    }
}

/** The team picker's choices besides all teams: [teams] by name, and [noTeam] when a stream has none. */
internal data class TeamOptions(val teams: List<String>, val noTeam: Boolean) {

    /** Hidden while the streams are of at most one team and none is without one, or all are without one. */
    val shown: Boolean get() = teams.size + (if (noTeam) 1 else 0) >= 2

    /** All teams, the teams, then no team when a stream has none. */
    val choices: List<TeamChoice> get() = listOf(TeamChoice.All) + teams.map { TeamChoice.Team(it) } + if (noTeam) listOf(TeamChoice.NoTeam) else emptyList()

    /** A choice the picker does not offer counts as all teams. */
    fun effective(choice: TeamChoice): TeamChoice = when {
        !shown -> TeamChoice.All
        choice is TeamChoice.Team && choice.name !in teams -> TeamChoice.All
        choice == TeamChoice.NoTeam && !noTeam -> TeamChoice.All
        else -> choice
    }

    companion object {
        fun of(rows: List<StreamRow>, locale: Locale): TeamOptions {
            val collator = Collator.getInstance(locale).apply { strength = Collator.SECONDARY }
            val teams = rows.mapNotNullTo(HashSet()) { it.team }.sortedWith(compareBy<String, String>(collator) { it }.thenBy { it })
            return TeamOptions(teams, rows.any { it.team == null })
        }
    }
}

/** [team]: the choice in effect. */
internal data class FilteredStreams(val rows: List<StreamRow>, val teams: TeamOptions, val team: TeamChoice)
