package info.dvkr.screenstream.viewer.views

import info.dvkr.screenstream.viewer.ViewerApiError
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals

class ViewRowsTest {

    private val akcja = ViewSummary("v1", "Akcja Odra", 6)
    private val cwiczenia = ViewSummary("v2", "Ćwiczenia", 3)
    private val powodz = SharedViewSummary("v3", "Powódź", 9, "Jan K.")

    @Test fun ownViewsComeFirstThenTheSharedOnesUnderTheirHeader() = assertEquals(
        listOf(ViewRow.Own("v1", "Akcja Odra", 6), ViewRow.Own("v2", "Ćwiczenia", 3), ViewRow.SharedHeader, ViewRow.Shared("v3", "Powódź", 9, "Jan K.")),
        ViewRows.build(ViewList(listOf(akcja, cwiczenia), listOf(powodz)))
    )

    @Test fun noSharedHeaderWithoutSharedViews() {
        assertEquals(listOf(ViewRow.Own("v2", "Ćwiczenia", 3), ViewRow.Own("v1", "Akcja Odra", 6)), ViewRows.build(ViewList(listOf(cwiczenia, akcja), emptyList())))
        assertEquals(listOf(ViewRow.SharedHeader, ViewRow.Shared("v3", "Powódź", 9, "Jan K.")), ViewRows.build(ViewList(emptyList(), listOf(powodz))))
        assertEquals(emptyList(), ViewRows.build(ViewList(emptyList(), emptyList())))
    }

    @Test fun aRepeatedViewIsShownOnce() = assertEquals(
        listOf(ViewRow.Own("v1", "Akcja Odra", 6), ViewRow.SharedHeader, ViewRow.Shared("v3", "Powódź", 9, "Jan K.")),
        ViewRows.build(
            ViewList(
                own = listOf(akcja, akcja.copy(name = "Inna")),
                shared = listOf(SharedViewSummary("v1", "Akcja Odra", 6, "Ktoś"), powodz, powodz.copy(ownerName = "Ktoś"))
            )
        )
    )

    @Test fun aSharedListOfRepeatsOnlyHasNoHeader() =
        assertEquals(listOf(ViewRow.Own("v1", "Akcja Odra", 6)), ViewRows.build(ViewList(listOf(akcja), listOf(SharedViewSummary("v1", "Akcja Odra", 6, "Ktoś")))))

    @Test fun aFailedRefreshKeepsTheRows() {
        val rows = listOf(ViewRow.Own("v1", "Akcja Odra", 6))
        assertEquals(ViewListState.Rows(rows, true), ViewListState.next(ViewListState.Rows(rows, false), Result.failure(ViewerApiError.Network(IOException()))))
        assertEquals(ViewListState.Rows(rows, true), ViewListState.next(ViewListState.Rows(rows, true), Result.failure(IllegalStateException())))
    }

    @Test fun eachReadDecidesTheListLikeTheStreamList() {
        val failure = Result.failure<ViewList>(ViewerApiError.Network(IOException()))
        val none = Result.success(ViewList(emptyList(), emptyList()))
        val some = Result.success(ViewList(listOf(akcja), emptyList()))
        val rows = ViewListState.Rows(listOf(ViewRow.Own("v1", "Akcja Odra", 6)), false)
        listOf(ViewListState.Loading, ViewListState.Empty, ViewListState.Failed, rows.copy(refreshFailed = true)).forEach { previous ->
            assertEquals(ViewListState.Empty, ViewListState.next(previous, none), "$previous")
            assertEquals(rows, ViewListState.next(previous, some), "$previous")
        }
        listOf(ViewListState.Loading, ViewListState.Empty, ViewListState.Failed).forEach { previous ->
            assertEquals(ViewListState.Failed, ViewListState.next(previous, failure), "$previous")
        }
    }

    @Test fun deleteWarningNamesTheTeamsAndTheLink() {
        assertEquals(DeleteWarning(listOf("Zespół A"), true, false), DeleteWarning.of(Result.success(ViewSharing(listOf("Zespół A"), true))))
        assertEquals(DeleteWarning(emptyList(), false, false), DeleteWarning.of(Result.success(ViewSharing(emptyList(), false))))
    }

    @Test fun anUncheckedSharingSaysSo() {
        listOf(ViewerApiError.Network(IOException()), ViewerApiError.Unexpected(500, ""), IllegalStateException()).forEach {
            assertEquals(DeleteWarning(emptyList(), false, true), DeleteWarning.of(Result.failure(it)), "$it")
        }
    }
}
