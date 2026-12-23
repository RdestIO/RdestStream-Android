package info.dvkr.screenstream.viewer

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals

class ListStateTest {

    private val rows = listOf(StreamRow("1", "Dron 2", "Alfa", true, null, false))
    private val rows2 = listOf(StreamRow("2", "Kamera", "Alfa", false, StopReasonText.DEVICE_STOP, true))
    private val failure = Result.failure<List<StreamRow>>(IOException())

    @Test fun theFirstReadGivesTheListOrSaysWhyThereIsNone() {
        assertEquals(ListState.Empty, ListState.next(ListState.Loading, Result.success(emptyList())))
        assertEquals(ListState.Rows(rows, false), ListState.next(ListState.Loading, Result.success(rows)))
        assertEquals(ListState.Failed, ListState.next(ListState.Loading, failure))
    }

    @Test fun aFailedRefreshKeepsTheRowsAndMarksThem() = assertEquals(ListState.Rows(rows, true), ListState.next(ListState.Rows(rows, false), failure))

    @Test fun theNextGoodReadReplacesTheRowsAndTheMark() = assertEquals(ListState.Rows(rows2, false), ListState.next(ListState.Rows(rows, true), Result.success(rows2)))

    @Test fun withoutRowsAFailureIsAnError() {
        assertEquals(ListState.Failed, ListState.next(ListState.Empty, failure))
        assertEquals(ListState.Failed, ListState.next(ListState.Failed, failure))
    }

    @Test fun aGoodReadEndsAnErrorOrAnEmptyList() {
        assertEquals(ListState.Rows(rows, false), ListState.next(ListState.Failed, Result.success(rows)))
        assertEquals(ListState.Empty, ListState.next(ListState.Rows(rows, false), Result.success(emptyList())))
    }
}
