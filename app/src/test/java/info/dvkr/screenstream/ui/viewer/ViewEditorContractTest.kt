package info.dvkr.screenstream.ui.viewer

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Where the editor sits over the app and how its rows are moved, which needs a composition no JVM test runs. Pinned in the source text;
 * the rules themselves are run in ViewDraftTest (the draft, the drag) and ViewEditorTest (reads, saves, closing).
 */
class ViewEditorContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    private val content = file("java/info/dvkr/screenstream/ui/ScreenStreamContent.kt").readText()
    private val screen = file("java/info/dvkr/screenstream/ui/viewer/ViewEditorScreen.kt").readText()

    private fun count(source: String, fragment: String): Int = source.windowed(fragment.length).count { it == fragment }

    private fun body(start: String): String = screen.substringAfter(start).substringBefore("\n}\n")

    @Test fun theEditorSitsOverTheTabsAndUnderTheOtherScreens() {
        val main = content.indexOf("MainContent(")
        val editor = content.indexOf("ViewEditorHost(modifier = Modifier.fillMaxSize())")
        assertTrue(main in 0 until editor, "$main, $editor")
        assertTrue(editor < content.indexOf("RecordingsScreenHost("))
        assertEquals(1, count(content, "ViewEditorHost("))
    }

    @Test fun anOpenEditorCoversTheTabs() {
        val covered = content.substringAfter("tabsCovered = ").substringBefore("modifier = modifier")
        assertTrue("editorOpen.value != null" in covered, covered)
        assertTrue("val editorOpen = viewEditorRequest.target.collectAsStateWithLifecycle()" in content)
        assertTrue("PreviewTabContent(covered = tabsCovered, listState = previewListState, modifier = Modifier.fillMaxSize())" in content)
    }

    @Test fun backAsksLikeTheArrowAndRowsMoveByDragAndByAccessibilityActions() {
        assertTrue("BackHandler { viewModel.back() }" in screen)
        assertTrue("IconButton(onClick = viewModel::back)" in screen)
        assertTrue("customActions" in screen)
        assertTrue("R.string.app_view_editor_move_up" in screen && "R.string.app_view_editor_move_down" in screen)
        assertTrue("OrderDrag.settle(" in screen)
        // The gesture belongs to the stream, so it survives the row's move.
        assertTrue(".pointerInput(id)" in screen)
    }

    // A move changes the focused row's state, which TalkBack speaks; the visible number is left out of what it reads.
    @Test fun aRowsPlaceIsItsStateForTalkBack() {
        val row = screen.substringAfter("private fun OrderRow(").substringBefore("\n}\n")
        assertTrue("stateDescription = position" in row, row)
        assertTrue("R.string.app_view_editor_position, index + 1, last + 1" in row, row)
        assertTrue(".clearAndSetSemantics { }" in row, row)
    }

    @Test fun theNameFieldEndsWithDoneAndCarriesItsError() {
        assertTrue("imeAction = ImeAction.Done" in screen)
        assertTrue("capitalization = KeyboardCapitalization.Sentences" in screen)
        assertTrue("error(nameError)" in screen)
    }

    @Test fun theSaveQuestionNamesTheViewAndItsLink() {
        val question = screen.substringAfter("private fun SaveQuestion(").substringBefore("\n}\n")
        assertTrue("R.string.app_view_editor_save_title, name" in question, question)
        assertTrue("if (recipients.published) Text(text = stringResource(id = R.string.app_view_editor_public))" in question, question)
    }

    // TalkBack focuses the row with its name and its actions, not the name's text alone.
    @Test fun theMoveActionsSitOnTheRowTalkBackFocuses() {
        val row = screen.substringAfter("private fun OrderRow(").substringBefore("\n}\n")
        val merged = row.substringAfter(".semantics(mergeDescendants = true) {").substringBefore("\n            },")
        assertTrue("customActions = " in merged, row)
    }

    // A moved row would otherwise drag the list with it when it changes places with the first one on screen: the list keeps its
    // first visible row by key.
    @Test fun aMoveKeepsTheListWhereItIs() {
        val drag = screen.substringAfter("fun drag(id: String, delta: Float) {").substringBefore("\n    }\n")
        assertTrue(
            drag.indexOf("listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)")
                in 0 until drag.indexOf("onMove(index, to)"),
            drag
        )
    }

    // Spec 10.1: the step lives in the editor's state, which outlives a rotation; each step's list keeps its place while the other shows.
    @Test fun theStepComesFromTheStateAndEachStepKeepsItsList() {
        val host = body("private fun ViewEditorScreen(")
        assertTrue("when (state.step) {" in host, host)
        assertFalse("mutableStateOf(EditorStep" in screen)
        assertTrue("val streamsList = rememberLazyListState()" in host && "val orderList = rememberLazyListState()" in host, host)
        assertFalse("rememberLazyListState()" in body("private fun StreamsStep(") + body("private fun OrderStep("))
    }

    // Spec 10.1: the chosen streams in their order are step 2's alone, so a choice in step 1 moves no row.
    @Test fun stepOneShowsNoOrderAndStepTwoOnlyTheChosenStreams() {
        val streams = body("private fun StreamsStep(")
        val order = body("private fun OrderStep(")
        assertTrue("StreamFilterBar(" in streams, streams)
        assertTrue("UnavailableRow(" in streams, streams)
        assertTrue("items(items = filtered.rows, key = { \"stream:\${it.id}\" }" in streams, streams)
        assertFalse("OrderRow(" in streams, streams)
        assertTrue("itemsIndexed(items = draft.selected, key = { _, id -> \"order:\$id\" }" in order, order)
        assertTrue("R.string.app_view_editor_order" in order, order)
        assertFalse("UnavailableRow(" in order || "StreamChoiceRow(" in order || "StreamFilterBar(" in order, order)
        // The counter and a save's failure sit below the list.
        assertFalse("app_view_editor_count" in streams || "saveFailureText(" in streams, streams)
    }

    // Spec 10.2: the filter's empty result in step 1 has the list's own words.
    @Test fun anEmptyFilterResultSaysNoStreams() {
        val streams = body("private fun StreamsStep(")
        assertTrue("if (filtered.rows.isEmpty())" in streams, streams)
        assertTrue("R.string.app_preview_empty" in streams, streams)
    }

    // Spec 10.1 and fix round 1 (I1): step 1's button is "Save" for one stream or none and "Next" for more, enabled without a name.
    @Test fun stepOneSavesOneStreamOrNoneAndGoesOnWithMore() {
        val actions = body("private fun EditorActions(")
        assertTrue("Button(onClick = onProceed, enabled = draft.canGoOn && !state.saving)" in actions, actions)
        assertTrue("val label = if (draft.skipsOrder) R.string.app_view_editor_save else R.string.app_view_editor_next" in actions, actions)
        assertTrue("OrderSaveButton(enabled = draft.canSave && !state.saving, onSave = onSave)" in actions, actions)
        assertTrue("TextButton(onClick = onBack, enabled = !state.saving)" in actions, actions)
        assertTrue("R.string.app_view_editor_back" in actions, actions)
        assertTrue("R.string.app_view_editor_count, draft.viewCount" in actions, actions)
        assertTrue("EditorActions(state = state, onProceed = viewModel::proceed, onBack = viewModel::back, onSave = viewModel::save)" in screen)
    }

    // Final review N6: in step 2 the arrow goes to step 1, as "Back" does: one action, one name.
    @Test fun stepTwosArrowIsNamedAsItsBackButton() {
        assertTrue("val backLabel = if (ready?.step == EditorStep.ORDER) R.string.app_view_editor_back else R.string.app_pref_back" in screen)
        assertTrue("contentDescription = stringResource(id = backLabel)" in screen)
    }

    // A save's failure can name up to 16 streams: in the fixed bar it is kept to three lines.
    @Test fun aLongFailureDoesNotTakeTheList() {
        val failure = body("private fun EditorActions(").substringAfter("saveFailureText(failure, state.unchecked)").substringBefore("\n        }\n")
        assertTrue("maxLines = 3" in failure && "overflow = TextOverflow.Ellipsis" in failure, failure)
    }

    // I1: a tap without a name scrolls to the name field, focuses it and shows the field's error state; no new text.
    @Test fun aTapWithoutANameBringsTheNameFieldIntoFocus() {
        val streams = body("private fun StreamsStep(")
        val effect = streams.substringAfter("LaunchedEffect(state.focusName) {").substringBefore("\n    }\n")
        assertTrue(effect.indexOf("listState.animateScrollToItem(0)") in 0 until effect.indexOf("nameFocus.requestFocus()"), effect)
        assertTrue("onNameFocused()" in effect.substringAfter("finally {"), effect)
        assertTrue(".focusRequester(nameFocus)" in streams, streams)
        assertTrue("state.failure == ViewFailure.INVALID_NAME || state.nameMissing" in streams, streams)
    }

    // Re-review N1: a tick leaves the focus and the keyboard as they are; hiding the keyboard resized the list under the finger.
    @Test fun aTickLeavesTheKeyboardAlone() {
        val streams = body("private fun StreamsStep(")
        assertTrue("onToggle = { onToggle(row.id) }" in streams, streams)
        assertFalse("clearFocus()" in streams || "keyboard?.hide()" in streams, streams)
    }

    // M10: "Online only" acts on what the editor read; each row shows that state as the "Streams" list does.
    @Test fun eachStreamShowsWhetherItIsLive() {
        val row = body("private fun StreamChoiceRow(")
        assertTrue("if (row.live) R.string.app_preview_live else R.string.app_preview_offline" in row, row)
        assertTrue("if (row.live) LiveDot else StoppedDot" in row, row)
    }

    // I2: step 2's "Save" takes the place of step 1's "Next". A press that begins within the double-tap timeout after step 2 is first
    // drawn is the second tap of a double tap on "Next" and saves nothing; a press that began before step 2 was drawn never reaches it.
    @Test fun aSecondTapOnNextDoesNotSave() {
        assertFalse(acceptsPress(pressedAtMs = 1_000, shownAtMs = null, timeoutMs = 300))
        assertFalse(acceptsPress(pressedAtMs = 900, shownAtMs = 1_000, timeoutMs = 300))
        assertFalse(acceptsPress(pressedAtMs = 1_299, shownAtMs = 1_000, timeoutMs = 300))
        assertTrue(acceptsPress(pressedAtMs = 1_300, shownAtMs = 1_000, timeoutMs = 300))
        // No press: TalkBack or a key activated the button.
        assertTrue(acceptsPress(pressedAtMs = null, shownAtMs = 1_000, timeoutMs = 300))
        assertTrue(acceptsPress(pressedAtMs = null, shownAtMs = null, timeoutMs = 300))
        val button = body("private fun OrderSaveButton(")
        assertTrue("val timeout = LocalViewConfiguration.current.doubleTapTimeoutMillis" in button, button)
        assertTrue("awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial).uptimeMillis" in button, button)
        val shown = button.substringAfter("LaunchedEffect(Unit) {").substringBefore("\n    }\n")
        assertTrue(shown.indexOf("withFrameMillis { }") in 0 until shown.indexOf("shownAt = SystemClock.uptimeMillis()"), shown)
        assertTrue("if (acceptsPress(press, shownAt, timeout)) onSave()" in button, button)
    }
}
