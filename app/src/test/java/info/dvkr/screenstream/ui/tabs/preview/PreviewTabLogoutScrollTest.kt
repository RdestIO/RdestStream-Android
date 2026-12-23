package info.dvkr.screenstream.ui.tabs.preview

import androidx.compose.foundation.lazy.LazyListState
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A list state restored after a rotation while the login card shows has never been laid out. A logout must put it back on top all the
 * same, or the next account's list opens at the old position.
 */
class PreviewTabLogoutScrollTest {

    private val LazyListState.position: Pair<Int, Int> get() = firstVisibleItemIndex to firstVisibleItemScrollOffset

    @Test
    fun aLogoutPutsAListNeverLaidOutBackOnTopAtOnce() {
        val restored = LazyListState(firstVisibleItemIndex = 7, firstVisibleItemScrollOffset = 30)
        restored.topWhenLoggedOut(loggedIn = false)
        assertEquals(0 to 0, restored.position)
    }

    @Test
    fun aLoggedInListKeepsItsPosition() {
        val restored = LazyListState(firstVisibleItemIndex = 7, firstVisibleItemScrollOffset = 30)
        restored.topWhenLoggedOut(loggedIn = true)
        assertEquals(7 to 30, restored.position)
    }

    // What the logout effect did before: scrollToItem waits for the state's first layout, which a list behind the login card never gets.
    @Test
    fun scrollToItemWaitsForAFirstLayout() = runBlocking {
        val restored = LazyListState(firstVisibleItemIndex = 7, firstVisibleItemScrollOffset = 30)
        assertNull(withTimeoutOrNull(500L) { restored.scrollToItem(0) })
        assertEquals(7 to 30, restored.position)
    }
}
