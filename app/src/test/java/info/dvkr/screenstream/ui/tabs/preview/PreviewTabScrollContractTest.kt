package info.dvkr.screenstream.ui.tabs.preview

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Preview tab's list position across tab switches, which needs a composition no JVM test runs. Pinned in the source text; the rule
 * itself is run in StreamListScrollTest.
 */
class PreviewTabScrollContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    private val content = file("java/info/dvkr/screenstream/ui/ScreenStreamContent.kt").readText()
    private val tab = file("java/info/dvkr/screenstream/ui/tabs/preview/PreviewTabContent.kt").readText()

    private fun assertIn(source: String, vararg fragments: String) = fragments.forEach { assertTrue(it in source, "Missing: $it") }

    private fun body(source: String, start: String, end: String): String = source.substringAfter(start).substringBefore(end)

    @Test
    fun theListStateLivesAboveTheTabSwitch() {
        val main = body(content, "private fun MainContent(", "AnimatedContent(")
        assertTrue("val previewListState = rememberLazyListState()" in main)
        assertIn(content, "PreviewTabContent(covered = tabsCovered, listState = previewListState, modifier = Modifier.fillMaxSize())")
        assertFalse("rememberLazyListState()" in tab)
    }

    @Test
    fun aListAtItsTopStillStaysAtItsTop() =
        assertIn(tab, "if (atTop.value) listState.requestScrollToItem(0)", "staysAtTop(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)")

    // The rule itself: PreviewTabLogoutScrollTest.
    @Test
    fun aLogoutPutsTheListBackOnTop() {
        assertIn(tab, "LaunchedEffect(loggedIn) { listState.topWhenLoggedOut(loggedIn) }")
        assertFalse("scrollToItem(0)" in tab.replace("requestScrollToItem(0)", ""))
    }
}
