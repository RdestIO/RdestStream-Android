package info.dvkr.screenstream.ui.tabs.preview

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Where the two segments sit in the Preview tab, which needs a composition no JVM test runs. Pinned in the source text; the rules themselves
 * are run in PreviewSegmentTest (the stream list's reads), ViewsListTest (the views list) and StreamListScrollTest (the list position).
 */
class ViewsTabContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    private val tab = file("java/info/dvkr/screenstream/ui/tabs/preview/PreviewTabContent.kt").readText()
    private val tabModel = file("java/info/dvkr/screenstream/ui/tabs/preview/PreviewTabViewModel.kt").readText()
    private val viewsContent = file("java/info/dvkr/screenstream/ui/tabs/preview/ViewsListContent.kt").readText()
    private val viewsModel = file("java/info/dvkr/screenstream/ui/tabs/preview/ViewsViewModel.kt").readText()

    private fun count(source: String, fragment: String): Int = source.windowed(fragment.length).count { it == fragment }

    @Test fun theStreamListStaysAsItWas() {
        val streams = tab.substringAfter("PreviewSegment.STREAMS -> {").substringBefore("PreviewSegment.VIEWS ->")
        assertTrue("StreamListContent(" in streams)
        assertTrue("listState = listState," in streams)
        assertEquals(1, count(tab, "StreamListContent(") - count(tab, "fun StreamListContent("))
    }

    @Test fun theViewsListHasItsOwnFile() {
        assertTrue("PreviewSegment.VIEWS -> ViewsListContent(" in tab)
        assertEquals(1, count(tab, "ViewsListContent("))
        assertFalse("StreamListPoller" in viewsContent)
        // Its own position, forgotten when the segment or the tab changes.
        assertTrue("val listState = rememberLazyListState()" in viewsContent)
        assertFalse("listState" in tab.substringAfter("PreviewSegment.VIEWS -> ViewsListContent(").substringBefore("null ->"))
    }

    @Test fun theViewsListIsNotPolled() {
        listOf(viewsModel, viewsContent).forEach { source ->
            assertFalse("while (true)" in source)
            assertFalse("delay(" in source)
        }
    }

    @Test fun theSegmentDecidesWhetherTheStreamListIsRead() {
        assertEquals(1, count(tabModel, "streamList.setVisible") + count(tabModel, "streamList::setVisible"))
        assertTrue("PreviewSegment.listPolls(shown, segment).collect(streamList::setVisible)" in tabModel)
        assertFalse("streamList" in tabModel.substringAfter("fun setVisible(visible: Boolean) {").substringBefore("\n    }\n"))
    }

    @Test fun aRowOpensItsViewWithThePageSizeOfThisScreen() =
        assertTrue("GridPages.tilesPerPage(LocalConfiguration.current.smallestScreenWidthDp)" in viewsContent)

    // Without it the segment never reads its views.
    @Test fun theListIsReadEachTimeTheSegmentShows() =
        assertTrue("LifecycleResumeEffect(viewModel, covered) {\n        if (!covered) viewModel.shown()" in viewsContent)

    // Final review A.M6: under an open grid (or the editor) the list is not read; it is read when uncovered.
    @Test fun theListIsNotReadWhileSomethingCoversIt() {
        assertTrue("covered = covered," in tab.substringAfter("PreviewSegment.VIEWS -> ViewsListContent(").substringBefore(")"))
        assertTrue("internal fun ViewsListContent(covered: Boolean," in viewsContent)
    }

    // The rule (which row, when it clears) is run in ViewsListTest.
    @Test fun aDeleteUnderWayShowsOnItsRowAndDisablesTheOthersDelete() {
        assertTrue("deletingId = deletingId.value," in viewsContent)
        assertTrue("deleting = deletingId == row.id," in viewsContent)
        assertTrue("deleteEnabled = deletingId == null," in viewsContent)
        val own = viewsContent.substringAfter("private fun OwnViewRow(").substringBefore("\n}\n")
        assertTrue(own.indexOf("if (deleting) {") in 0 until own.indexOf("CircularProgressIndicator(modifier = Modifier.size(24.dp),"), own)
        assertTrue("enabled = deleteEnabled" in own)
    }

    @Test fun theMenuIsNamedAfterItsView() = assertTrue("stringResource(id = R.string.app_views_menu, row.name)" in viewsContent)
}
