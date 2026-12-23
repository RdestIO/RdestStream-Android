package info.dvkr.screenstream.ui.tabs.preview

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The "Streams" list with the filter of spec 10.2, which needs a composition no JVM test runs. Pinned in the source text: the filter above
 * the list, and what the 1.12 list did before it (refresh, a tap on a live row, the scroll rules) kept for the filtered rows. The filter
 * itself is run in StreamFilterTest.
 */
class StreamListFilterContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    private val tab = file("java/info/dvkr/screenstream/ui/tabs/preview/PreviewTabContent.kt").readText()
    private val viewModel = file("java/info/dvkr/screenstream/ui/tabs/preview/PreviewTabViewModel.kt").readText()
    private val settings = listOf("AppSettings.kt", "AppSettingsImpl.kt").joinToString("\n") { name ->
        val path = "common/src/main/java/info/dvkr/screenstream/common/settings/$name"
        (listOf("../$path", path).map(::File).firstOrNull { it.exists() } ?: error("$path not found from ${File("").absolutePath}")).readText()
    }

    private val list = tab.substringAfter("private fun StreamListContent(").substringBefore("\n}\n")
    private val streams = tab.substringAfter("PreviewSegment.STREAMS -> {").substringBefore("PreviewSegment.VIEWS ->")

    private val bar = file("java/info/dvkr/screenstream/ui/viewer/StreamFilterBar.kt").readText()

    private fun count(source: String, fragment: String): Int = source.windowed(fragment.length).count { it == fragment }

    // Pins below compare code with its white space collapsed, so a reformat alone does not break them.
    private fun squash(source: String): String = source.replace(Regex("\\s+"), " ")

    // Above the list, not one of its rows: the rows, their keys and the scroll rules stay as in 1.12.
    @Test fun theFilterSitsAboveTheListWhileThereAreRows() {
        val filter = streams.indexOf("StreamFilterBar(")
        assertTrue(streams.indexOf("if (list.value is ListState.Rows) {") in 0 until filter, streams)
        assertTrue(filter < streams.indexOf("StreamListContent("), streams)
        assertTrue("val filtered = remember(rows, filter.value) { filter.value.applyTo(rows, Locale.getDefault()) }" in streams, streams)
        assertTrue("shown = filtered.rows," in streams, streams)
        assertFalse("StreamFilterBar(" in list, list)
        assertEquals(1, count(list, "LazyColumn("))
    }

    @Test fun theListShowsTheFilteredRowsAsBefore() {
        assertTrue("items(items = shown, key = { \"stream:\${it.id}\" }, contentType = { \"STREAM\" }) { row ->" in list, list)
        assertTrue("StreamRowItem(row = row, onOpen = { onOpenStream(row) })" in list, list)
        assertFalse("list.rows" in list, list)
        // Only a live row opens its stream, and the tap goes to the view model's open as in 1.12.
        assertTrue(".then(if (row.live) Modifier.clickable(role = Role.Button, onClick = onOpen) else Modifier)" in tab)
        assertTrue("viewModel.open(row)" in streams.substringAfter("onOpenStream = { row ->"))
        assertTrue("fun open(row: StreamRow) { if (row.live.not()) return listed[row.id]?.let(controller::open) }" in squash(viewModel))
    }

    // A pull refreshes the list in every state, the filter's empty result included, which stays in the list beside the refresh error.
    @Test fun aPullStillRefreshesAndAnEmptyResultIsARowOfTheList() {
        assertTrue("PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = modifier) {" in list, list)
        assertTrue("onRefresh = viewModel::refresh," in streams)
        val lazy = list.substringAfter("LazyColumn(")
        val error = lazy.indexOf("item(key = \"refresh-failed\", contentType = \"ERROR\")")
        val empty = lazy.indexOf("item(key = \"filter-empty\", contentType = \"EMPTY\")")
        assertTrue(error in 0 until empty, lazy)
        assertTrue(empty < lazy.indexOf("items(items = shown"), lazy)
        assertTrue("if (shown.isEmpty())" in lazy, lazy)
        assertTrue("R.string.app_preview_empty" in lazy.substringAfter("filter-empty"), lazy)
    }

    // The 1.12 scroll rules run before the list as they did; a changed filter shows its result from the top.
    @Test fun theScrollRulesStayAndAChangedFilterStartsAtTheTop() {
        assertTrue(list.indexOf("if (atTop.value) listState.requestScrollToItem(0)") in 0 until list.indexOf("LazyColumn("), list)
        val controls = squash(streams.substringAfter("StreamFilterBar(").substringBefore("StreamListContent("))
        mapOf("onQuery" to "search", "onTeam" to "chooseTeam", "onOnlineOnly" to "showOnlineOnly").forEach { (callback, call) ->
            assertTrue("$callback = { listState.requestScrollToItem(0) viewModel.$call(it) }" in controls, controls)
        }
    }

    // Spec 10.2: held in the view model's memory, never in the settings; a logout clears it as it puts the list back on top.
    @Test fun theFilterIsHeldInMemoryOnly() {
        assertTrue("private val mutableFilter = MutableStateFlow(StreamFilter())" in viewModel)
        assertTrue("authSession.loggedIn.collect { loggedIn -> if (!loggedIn) mutableFilter.value = StreamFilter() }" in viewModel)
        assertFalse("StreamFilter" in settings || "onlineOnly" in settings)
        assertTrue("val filter = viewModel.filter.collectAsStateWithLifecycle()" in tab)
    }

    // M6: the keyboard does not stay over the single preview a tap on a row opens.
    @Test fun aTapOnARowTakesTheKeyboardAwayBeforeThePreviewOpens() {
        val open = squash(streams.substringAfter("onOpenStream = { row ->").substringBefore("},"))
        assertTrue(open.indexOf("focusManager.clearFocus()") in 0 until open.indexOf("viewModel.open(row)"), open)
        assertTrue(open.indexOf("keyboard?.hide()") in 0 until open.indexOf("viewModel.open(row)"), open)
    }

    // Final review N1: also under any other cover (a full screen from the floating window or a notification, Recordings): keys would go to
    // the hidden field and the first Back would close the keyboard, not the screen over it.
    @Test fun aCoverTakesTheKeyboardAway() {
        val cover = squash(streams.substringAfter("LaunchedEffect(covered) {").substringBefore("StreamListContent("))
        assertTrue(cover.startsWith(" if (covered) { focusManager.clearFocus() keyboard?.hide() } }"), cover)
    }

    // M2: a team the list no longer offers is dropped on the read that shows it gone, so its return does not narrow the list by itself.
    @Test fun aTeamGoneFromTheListIsDroppedFromTheFilter() =
        assertTrue("list.collect { state -> if (state is ListState.Rows) mutableFilter.update { it.settled(state.rows) } }" in squash(viewModel))

    // M1: TalkBack hears a drop-down list, and which team is chosen in it.
    @Test fun thePickerSaysWhatItIsAndWhichTeamIsChosen() {
        assertTrue("role = Role.DropdownList" in bar, bar)
        assertTrue("selected = choice == chosen" in bar, bar)
    }

    // M5: one row from a window 600 dp wide, the breakpoint the navigation rail uses too, whatever the bar's own width.
    @Test fun theControlsShareOneRowFromAMediumWindow() {
        assertTrue("isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)" in bar, bar)
        assertFalse("BoxWithConstraints" in bar, bar)
    }
}
