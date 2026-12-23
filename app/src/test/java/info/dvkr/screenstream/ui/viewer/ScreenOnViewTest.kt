package info.dvkr.screenstream.ui.viewer

import android.content.ContextWrapper
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Post-device review I1: the grid's keep-screen-on view sets its flag only once attached and clears it at the detach, so the window sees
 * each as a change, also in a new window's first traversal, where a flag set before the attach is counted but never applied.
 */
class ScreenOnViewTest {

    private class Probe : ScreenOnView(ContextWrapper(null)) {
        val set = mutableListOf<Boolean>()

        override fun setKeepScreenOn(keepScreenOn: Boolean) {
            set += keepScreenOn
        }

        fun attach() = onAttachedToWindow()
        fun detach() = onDetachedFromWindow()
    }

    @Test fun theFlagIsSetAfterTheAttachAndClearedAtTheDetach() {
        val view = Probe()
        assertEquals(emptyList(), view.set)
        view.attach()
        assertEquals(listOf(true), view.set)
        view.detach()
        assertEquals(listOf(true, false), view.set)
        view.attach()
        assertEquals(listOf(true, false, true), view.set)
    }
}
