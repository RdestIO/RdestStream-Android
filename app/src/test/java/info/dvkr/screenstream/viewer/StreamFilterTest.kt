package info.dvkr.screenstream.viewer

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The filter of both stream lists (spec 10.2): name, team and live state, combined; the team picker's choices and when it hides. */
class StreamFilterTest {

    private val pl = Locale.forLanguageTag("pl")

    private fun row(id: String, name: String, team: String? = null, live: Boolean = true) = StreamRow(id, name, team, live, null, false)

    private val lodz = row("1", "Łódź Północ", team = "Ratownicy")
    private val zuraw = row("2", "Dron Żuraw", team = "Ratownicy", live = false)
    private val zurawPlain = row("3", "dron zuraw", team = "Straż")
    private val camera = row("4", "Kamera 1")
    private val rows = listOf(lodz, zuraw, zurawPlain, camera)

    private fun shown(filter: StreamFilter, rows: List<StreamRow> = this.rows): List<String> = filter.applyTo(rows, pl).rows.map { it.id }

    @Test fun aQueryMatchesAPartOfTheNameWhateverItsCaseAndDiacritics() {
        assertEquals(listOf("1"), shown(StreamFilter(query = "lodz")))
        assertEquals(listOf("1"), shown(StreamFilter(query = "ŁÓDŹ")))
        assertEquals(listOf("1"), shown(StreamFilter(query = "polnoc")))
        assertEquals(listOf("2", "3"), shown(StreamFilter(query = "Żuraw")))
        assertEquals(listOf("2", "3"), shown(StreamFilter(query = "ZURAW")))
        assertEquals(listOf("4"), shown(StreamFilter(query = "mera")))
        assertEquals(emptyList(), shown(StreamFilter(query = "dron x")))
    }

    @Test fun aQueryIsTakenWithoutTheSpacesAroundItAndABlankOneShowsEverything() {
        assertEquals(listOf("2", "3"), shown(StreamFilter(query = " dron ")))
        assertEquals(listOf("1", "2", "3", "4"), shown(StreamFilter(query = "   ")))
        assertEquals(listOf("1", "2", "3", "4"), shown(StreamFilter()))
        assertEquals(emptyList(), shown(StreamFilter(query = "dron  zuraw")))
    }

    @Test fun lettersWithAStrokeFoldToTheirBaseLetter() {
        assertEquals("lodz polnoc", StreamFilter.fold("ŁÓDŹ Północ"))
        assertEquals("dorte", StreamFilter.fold("Đørte"))
    }

    @Test fun aTeamChoiceShowsThatTeamsStreamsOrThoseWithoutATeam() {
        assertEquals(listOf("1", "2", "3", "4"), shown(StreamFilter(team = TeamChoice.All)))
        assertEquals(listOf("1", "2"), shown(StreamFilter(team = TeamChoice.Team("Ratownicy"))))
        assertEquals(listOf("3"), shown(StreamFilter(team = TeamChoice.Team("Straż"))))
        assertEquals(listOf("4"), shown(StreamFilter(team = TeamChoice.NoTeam)))
    }

    @Test fun onlineOnlyLeavesTheLiveStreams() = assertEquals(listOf("1", "3", "4"), shown(StreamFilter(onlineOnly = true)))

    @Test fun theFiltersCombine() {
        assertEquals(listOf("2"), shown(StreamFilter(query = "zuraw", team = TeamChoice.Team("Ratownicy"))))
        assertEquals(emptyList(), shown(StreamFilter(query = "zuraw", team = TeamChoice.Team("Ratownicy"), onlineOnly = true)))
        assertEquals(listOf("3"), shown(StreamFilter(query = "zuraw", onlineOnly = true)))
    }

    @Test fun theRowsKeepTheirOrder() {
        val reversed = rows.reversed()
        assertEquals(listOf("4", "3", "2", "1"), shown(StreamFilter(), reversed))
    }

    @Test fun theTeamsAreSortedByNameInTheLocalesOrder() {
        val teams = listOf(row("a", "A", "Ćwiczenia"), row("b", "B", "czarni"), row("c", "C", "Baza"), row("d", "D", "Ćwiczenia"))
        assertEquals(listOf("Baza", "czarni", "Ćwiczenia"), StreamFilter().applyTo(teams, pl).teams.teams)
        assertFalse(StreamFilter().applyTo(teams, pl).teams.noTeam)
        assertTrue(StreamFilter().applyTo(teams + row("e", "E"), pl).teams.noTeam)
    }

    @Test fun thePickerOffersAllTeamsTheTeamsAndNoTeamOnlyWhenAStreamHasNone() {
        assertEquals(
            listOf(TeamChoice.All, TeamChoice.Team("Ratownicy"), TeamChoice.Team("Straż"), TeamChoice.NoTeam),
            StreamFilter().applyTo(rows, pl).teams.choices
        )
        assertEquals(
            listOf(TeamChoice.All, TeamChoice.Team("Ratownicy"), TeamChoice.Team("Straż")),
            StreamFilter().applyTo(listOf(lodz, zurawPlain), pl).teams.choices
        )
    }

    @Test fun thePickerHidesWithAtMostOneTeamAndNoStreamWithoutOneOrWithOnlyStreamsWithoutATeam() {
        fun picker(vararg teams: String?): Boolean = StreamFilter().applyTo(teams.mapIndexed { i, team -> row("$i", "S$i", team) }, pl).teams.shown
        assertFalse(picker())
        assertFalse(picker("A"))
        assertFalse(picker("A", "A"))
        assertFalse(picker(null))
        assertFalse(picker(null, null))
        assertTrue(picker("A", null))
        assertTrue(picker("A", "B"))
        assertTrue(picker("A", "B", null))
    }

    // The list is read again every 10 s: a choice the picker no longer offers must not leave the list empty with no control to clear it.
    @Test fun aChoiceThePickerDoesNotOfferCountsAsAllTeams() {
        val gone = StreamFilter(team = TeamChoice.Team("Rozwiązany")).applyTo(rows, pl)
        assertEquals(TeamChoice.All, gone.team)
        assertEquals(listOf("1", "2", "3", "4"), gone.rows.map { it.id })

        val noTeamless = listOf(lodz, zuraw, zurawPlain)
        assertEquals(TeamChoice.All, StreamFilter(team = TeamChoice.NoTeam).applyTo(noTeamless, pl).team)
        assertEquals(listOf("1", "2", "3"), shown(StreamFilter(team = TeamChoice.NoTeam), noTeamless))

        val onlyTeamless = listOf(camera, row("5", "Kamera 2"))
        val hidden = StreamFilter(team = TeamChoice.Team("Ratownicy")).applyTo(onlyTeamless, pl)
        assertFalse(hidden.teams.shown)
        assertEquals(TeamChoice.All, hidden.team)
        assertEquals(listOf("4", "5"), hidden.rows.map { it.id })

        assertEquals(TeamChoice.Team("Straż"), StreamFilter(team = TeamChoice.Team("Straż")).applyTo(rows, pl).team)
        assertEquals(TeamChoice.NoTeam, StreamFilter(team = TeamChoice.NoTeam).applyTo(rows, pl).team)
    }

    // A choice dropped once the picker stops offering it stays dropped: a team that comes back does not narrow the list by itself.
    @Test fun aChoiceThePickerNoLongerOffersIsDroppedForGood() {
        val chosen = StreamFilter(query = "dron", team = TeamChoice.Team("Straż"), onlineOnly = true)
        assertEquals(chosen, chosen.settled(rows))
        val dropped = chosen.settled(listOf(lodz, zuraw, camera))
        assertEquals(StreamFilter(query = "dron", team = TeamChoice.All, onlineOnly = true), dropped)
        assertEquals(TeamChoice.All, dropped.settled(rows).team)
        assertEquals(TeamChoice.All, StreamFilter(team = TeamChoice.NoTeam).settled(listOf(lodz, zurawPlain)).team)
        assertEquals(TeamChoice.All, StreamFilter(team = TeamChoice.Team("Ratownicy")).settled(listOf(lodz, zuraw)).team)
        assertEquals(TeamChoice.NoTeam, StreamFilter(team = TeamChoice.NoTeam).settled(rows).team)
    }
}
