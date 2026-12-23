package info.dvkr.screenstream.ui.tabs.preview

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A stream that goes live sorts first, above the row the list showed at its top: a list at its top shows it, a scrolled one stays put. */
class StreamListScrollTest {

    @Test fun aListAtItsTopStaysAtItsTop() = assertTrue(staysAtTop(firstVisibleItemIndex = 0, firstVisibleItemScrollOffset = 0))

    @Test fun aListScrolledDownKeepsItsPlace() {
        assertFalse(staysAtTop(firstVisibleItemIndex = 0, firstVisibleItemScrollOffset = 1))
        assertFalse(staysAtTop(firstVisibleItemIndex = 1, firstVisibleItemScrollOffset = 0))
        assertFalse(staysAtTop(firstVisibleItemIndex = 6, firstVisibleItemScrollOffset = 120))
    }
}
