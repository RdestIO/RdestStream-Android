package info.dvkr.screenstream.ui.viewer

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.dvkr.screenstream.R
import info.dvkr.screenstream.ui.tabs.preview.LiveDot
import info.dvkr.screenstream.ui.tabs.preview.StoppedDot
import info.dvkr.screenstream.viewer.StreamRow
import info.dvkr.screenstream.viewer.TeamChoice
import info.dvkr.screenstream.viewer.views.EditorTarget
import info.dvkr.screenstream.viewer.views.OrderDrag
import info.dvkr.screenstream.viewer.views.Recipients
import info.dvkr.screenstream.viewer.views.SavePlan
import info.dvkr.screenstream.viewer.views.ViewDraft
import info.dvkr.screenstream.viewer.views.ViewEditorRequest
import info.dvkr.screenstream.viewer.views.ViewFailure
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.util.Locale

/** The view editor over the whole app while [ViewEditorRequest.target] is set. */
@Composable
internal fun ViewEditorHost(modifier: Modifier = Modifier, request: ViewEditorRequest = koinInject()) {
    val target = request.target.collectAsStateWithLifecycle().value ?: return
    ViewEditorScreen(target = target, modifier = modifier)
}

@Composable
private fun ViewEditorScreen(target: EditorTarget, modifier: Modifier = Modifier, viewModel: ViewEditorViewModel = koinViewModel()) {
    BackHandler { viewModel.back() }
    val state = viewModel.state.collectAsStateWithLifecycle().value
    val ready = state as? EditorState.Ready
    // Here, not in the steps: each step's list is where it was left when the other step was shown.
    val streamsList = rememberLazyListState()
    val orderList = rememberLazyListState()

    Surface(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // In step 2 the arrow goes to step 1, as "Back" does: one action, one name.
                val backLabel = if (ready?.step == EditorStep.ORDER) R.string.app_view_editor_back else R.string.app_pref_back
                IconButton(onClick = viewModel::back) {
                    Icon(painter = painterResource(R.drawable.arrow_back_24px), contentDescription = stringResource(id = backLabel))
                }
                Text(
                    text = stringResource(id = if (target is EditorTarget.Edit) R.string.app_view_editor_edit else R.string.app_view_editor_new),
                    modifier = Modifier
                        .weight(1F)
                        .padding(start = 16.dp, end = 16.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 18.sp,
                    style = MaterialTheme.typography.titleMedium
                )
            }

            when (state) {
                EditorState.Loading -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }

                is EditorState.LoadFailed -> Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(text = stringResource(id = state.failure.text()), color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                    TextButton(onClick = viewModel::retryLoad, modifier = Modifier.padding(top = 8.dp)) {
                        Text(text = stringResource(id = R.string.app_preview_retry), maxLines = 1)
                    }
                }

                is EditorState.Ready -> {
                    val stepModifier = Modifier
                        .fillMaxWidth()
                        .weight(1F)
                    when (state.step) {
                        EditorStep.STREAMS -> StreamsStep(
                            state = state,
                            listState = streamsList,
                            onRename = viewModel::rename,
                            onToggle = viewModel::toggle,
                            onQuery = viewModel::search,
                            onTeam = viewModel::chooseTeam,
                            onOnlineOnly = viewModel::showOnlineOnly,
                            onNameFocused = viewModel::nameFocused,
                            modifier = stepModifier
                        )

                        EditorStep.ORDER -> OrderStep(
                            state = state,
                            listState = orderList,
                            selectedNow = { (viewModel.state.value as? EditorState.Ready)?.draft?.selected.orEmpty() },
                            onMove = viewModel::move,
                            modifier = stepModifier
                        )
                    }
                    EditorActions(state = state, onProceed = viewModel::proceed, onBack = viewModel::back, onSave = viewModel::save)
                }
            }
        }
    }

    ready?.confirm?.let { plan ->
        SaveQuestion(plan = plan, name = ready.draft.trimmedName, onConfirm = viewModel::confirmSave, onDismiss = viewModel::dismissConfirm)
    }
    if (ready?.leaving == true) LeaveQuestion(onConfirm = viewModel::confirmLeave, onDismiss = viewModel::dismissLeave)
}

/** Step 1: the name, the view's streams out of reach, the filter and the user's streams to choose. */
@Composable
private fun StreamsStep(
    state: EditorState.Ready,
    listState: LazyListState,
    onRename: (String) -> Unit,
    onToggle: (String) -> Unit,
    onQuery: (String) -> Unit,
    onTeam: (TeamChoice) -> Unit,
    onOnlineOnly: (Boolean) -> Unit,
    onNameFocused: () -> Unit,
    modifier: Modifier = Modifier
) {
    val draft = state.draft
    // Kept here, not read back from the state: a field fed from a flow loses keys typed between two frames.
    var name by remember { mutableStateOf(draft.name) }
    val filtered = remember(state.rows, state.filter) { state.filter.applyTo(state.rows, Locale.getDefault()) }
    val nameFocus = remember { FocusRequester() }

    // The button was tapped without a name: the field comes into view with the focus. Done also when a scroll by the user cuts it short.
    LaunchedEffect(state.focusName) {
        if (!state.focusName) return@LaunchedEffect
        try {
            listState.animateScrollToItem(0)
            nameFocus.requestFocus()
        } finally {
            onNameFocused()
        }
    }

    LazyColumn(modifier = modifier, state = listState) {
        item(key = "name", contentType = "NAME") {
            val invalid = state.failure == ViewFailure.INVALID_NAME || state.nameMissing
            val nameError = if (invalid) stringResource(id = R.string.app_view_error_name) else null
            OutlinedTextField(
                value = name,
                onValueChange = {
                    name = it
                    onRename(it)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .focusRequester(nameFocus)
                    .semantics { if (nameError != null) error(nameError) },
                readOnly = state.saving,
                label = { Text(text = stringResource(id = R.string.app_view_editor_name)) },
                isError = nameError != null,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                singleLine = true
            )
        }
        // Not to be chosen and outside the filter: the view holds them until its list is sent.
        itemsIndexed(
            items = draft.original?.unavailable.orEmpty(),
            key = { index, _ -> "unavailable:$index" },
            contentType = { _, _ -> "UNAVAILABLE" }
        ) { _, unavailable -> UnavailableRow(name = unavailable) }
        if (state.rows.isNotEmpty()) {
            item(key = "filter", contentType = "FILTER") {
                StreamFilterBar(filter = state.filter, filtered = filtered, onQuery = onQuery, onTeam = onTeam, onOnlineOnly = onOnlineOnly)
            }
        }
        item(key = "streams", contentType = "DIVIDER") { HorizontalDivider(modifier = Modifier.padding(top = 8.dp)) }
        if (filtered.rows.isEmpty()) {
            item(key = "empty", contentType = "EMPTY") {
                Text(
                    text = stringResource(id = R.string.app_preview_empty),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 32.dp),
                    textAlign = TextAlign.Center
                )
            }
        }
        items(items = filtered.rows, key = { "stream:${it.id}" }, contentType = { "STREAM" }) { row ->
            val checked = row.id in draft.selected
            StreamChoiceRow(
                row = row,
                checked = checked,
                enabled = !state.saving && (checked || draft.count < ViewDraft.MAX_STREAMS),
                onToggle = { onToggle(row.id) }
            )
        }
    }
}

/** Step 2: only the chosen streams, in the view's order. */
@Composable
private fun OrderStep(
    state: EditorState.Ready,
    listState: LazyListState,
    selectedNow: () -> List<String>,
    onMove: (from: Int, to: Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val draft = state.draft
    // The row being dragged, by stream id, and how far it is from its place.
    var dragged by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0F) }
    val heights = remember { mutableStateMapOf<String, Int>() }

    // Several drag events can come within one frame: each one reads the order the previous one left.
    fun drag(id: String, delta: Float) {
        val selected = selectedNow()
        val index = selected.indexOf(id)
        if (index < 0) return
        val own = heights[id] ?: 0
        val (to, left) = OrderDrag.settle(index, dragOffset + delta, selected.map { heights[it] ?: own })
        if (to != index) {
            // Kept by position: by key, the list would follow the first row on screen when the dragged row passes it.
            listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
            onMove(index, to)
        }
        dragOffset = left
    }

    LazyColumn(modifier = modifier, state = listState) {
        item(key = "order", contentType = "HEADER") { SectionHeader(text = stringResource(id = R.string.app_view_editor_order)) }
        itemsIndexed(items = draft.selected, key = { _, id -> "order:$id" }, contentType = { _, _ -> "ORDER" }) { index, id ->
            OrderRow(
                id = id,
                name = state.names[id].orEmpty(),
                index = index,
                last = draft.selected.lastIndex,
                dragging = dragged == id,
                offset = if (dragged == id) dragOffset else 0F,
                onMove = onMove,
                onDragStart = {
                    dragged = id
                    dragOffset = 0F
                },
                onDrag = { delta -> drag(id, delta) },
                onDragEnd = {
                    dragged = null
                    dragOffset = 0F
                },
                modifier = Modifier.onSizeChanged { heights[id] = it.height }
            )
        }
    }
}

/**
 * Below the list of either step: a save's failure, then in step 1 the counter of the whole choice and "Next" (or "Save" for one stream
 * or none), in step 2 "Back" and "Save".
 */
@Composable
private fun EditorActions(state: EditorState.Ready, onProceed: () -> Unit, onBack: () -> Unit, onSave: () -> Unit, modifier: Modifier = Modifier) {
    val draft = state.draft
    Column(modifier = modifier.fillMaxWidth()) {
        HorizontalDivider()
        state.failure?.let { failure ->
            val text = saveFailureText(failure, state.unchecked)
            Text(
                text = if (text.arg == null) stringResource(id = text.id) else stringResource(id = text.id, text.arg),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp),
                color = MaterialTheme.colorScheme.error,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            when (state.step) {
                EditorStep.STREAMS -> Text(
                    text = stringResource(id = R.string.app_view_editor_count, draft.viewCount),
                    modifier = Modifier.weight(1F),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium
                )

                EditorStep.ORDER -> {
                    TextButton(onClick = onBack, enabled = !state.saving) {
                        Text(text = stringResource(id = R.string.app_view_editor_back), maxLines = 1)
                    }
                    Spacer(modifier = Modifier.weight(1F))
                }
            }
            if (state.saving) CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            when (state.step) {
                EditorStep.STREAMS -> Button(onClick = onProceed, enabled = draft.canGoOn && !state.saving) {
                    val label = if (draft.skipsOrder) R.string.app_view_editor_save else R.string.app_view_editor_next
                    Text(text = stringResource(id = label), maxLines = 1)
                }

                EditorStep.ORDER -> OrderSaveButton(enabled = draft.canSave && !state.saving, onSave = onSave)
            }
        }
    }
}

/**
 * Step 2's "Save", in the place of step 1's "Next". A press that begins within the double-tap timeout after step 2 is first drawn is the
 * second tap of a double tap on "Next" and is dropped. A press that began before step 2 was drawn belongs to "Next" and never gets here.
 */
@Composable
private fun OrderSaveButton(enabled: Boolean, onSave: () -> Unit) {
    val timeout = LocalViewConfiguration.current.doubleTapTimeoutMillis
    var shownAt by remember { mutableStateOf<Long?>(null) }
    // Where the press of the click under way began; null for a click without one (TalkBack, a key).
    var pressedAt by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(Unit) {
        // After the frame that drew step 2.
        withFrameMillis { }
        shownAt = SystemClock.uptimeMillis()
    }
    Button(
        onClick = {
            val press = pressedAt
            pressedAt = null
            if (acceptsPress(press, shownAt, timeout)) onSave()
        },
        modifier = Modifier.pointerInput(Unit) {
            awaitEachGesture { pressedAt = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial).uptimeMillis }
        },
        enabled = enabled
    ) {
        Text(text = stringResource(id = R.string.app_view_editor_save), maxLines = 1)
    }
}

/** A press at [pressedAtMs] (uptime) counts unless it began less than [timeoutMs] after [shownAtMs], or before anything was shown. */
internal fun acceptsPress(pressedAtMs: Long?, shownAtMs: Long?, timeoutMs: Long): Boolean =
    pressedAtMs == null || (shownAtMs != null && pressedAtMs - shownAtMs >= timeoutMs)

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.titleSmall
    )
}

/** A chosen stream: dragged by its handle, moved a place up or down by the accessibility actions. */
@Composable
private fun OrderRow(
    id: String,
    name: String,
    index: Int,
    last: Int,
    dragging: Boolean,
    offset: Float,
    onMove: (from: Int, to: Int) -> Unit,
    onDragStart: () -> Unit,
    onDrag: (Float) -> Unit,
    onDragEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    val moveUp = stringResource(id = R.string.app_view_editor_move_up)
    val moveDown = stringResource(id = R.string.app_view_editor_move_down)
    val position = stringResource(id = R.string.app_view_editor_position, index + 1, last + 1)
    val currentOnDragStart by rememberUpdatedState(onDragStart)
    val currentOnDrag by rememberUpdatedState(onDrag)
    val currentOnDragEnd by rememberUpdatedState(onDragEnd)
    Surface(
        modifier = modifier
            .zIndex(if (dragging) 1F else 0F)
            .graphicsLayer { translationY = offset }
            .semantics(mergeDescendants = true) {
                stateDescription = position
                customActions = listOfNotNull(
                    if (index > 0) CustomAccessibilityAction(moveUp) { onMove(index, index - 1); true } else null,
                    if (index < last) CustomAccessibilityAction(moveDown) { onMove(index, index + 1); true } else null
                )
            },
        tonalElevation = if (dragging) 3.dp else 0.dp,
        shadowElevation = if (dragging) 3.dp else 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${index + 1}.",
                modifier = Modifier
                    .padding(end = 8.dp)
                    .clearAndSetSemantics { },
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = name,
                modifier = Modifier
                    .weight(1F)
                    .padding(vertical = 12.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge
            )
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .pointerInput(id) {
                        detectVerticalDragGestures(
                            onDragStart = { currentOnDragStart() },
                            onDragEnd = { currentOnDragEnd() },
                            onDragCancel = { currentOnDragEnd() },
                            onVerticalDrag = { change, amount ->
                                change.consume()
                                currentOnDrag(amount)
                            }
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.drag_indicator_24px),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun UnavailableRow(name: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(0.38F)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = name, modifier = Modifier.weight(1F), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
        Text(
            text = stringResource(id = R.string.app_view_editor_unavailable),
            modifier = Modifier.padding(start = 8.dp),
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

@Composable
private fun StreamChoiceRow(row: StreamRow, checked: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(start = 4.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = checked, onCheckedChange = null, modifier = Modifier.padding(12.dp), enabled = enabled)
        // What "Online only" goes by: the state the editor read.
        val liveText = stringResource(id = if (row.live) R.string.app_preview_live else R.string.app_preview_offline)
        Box(
            modifier = Modifier
                .padding(end = 12.dp)
                .size(10.dp)
                .background(color = if (row.live) LiveDot else StoppedDot, shape = CircleShape)
                .semantics { contentDescription = liveText }
        )
        Column(modifier = Modifier.weight(1F)) {
            Text(text = row.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            if (row.team != null) {
                Text(
                    text = row.team,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
private fun SaveQuestion(plan: SavePlan.Replace, name: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(text = stringResource(id = R.string.app_view_editor_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(text = stringResource(id = android.R.string.cancel)) }
        },
        title = { Text(text = stringResource(id = R.string.app_view_editor_save_title, name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (plan.dropsUnavailable > 0) {
                    Text(text = pluralStringResource(R.plurals.app_view_editor_drops, plan.dropsUnavailable, plan.dropsUnavailable))
                }
                when (val recipients = plan.recipients) {
                    is Recipients.Shared -> {
                        if (recipients.teams.isNotEmpty()) {
                            Text(text = stringResource(id = R.string.app_views_delete_teams, recipients.teams.joinToString(separator = ", ")))
                        }
                        if (recipients.published) Text(text = stringResource(id = R.string.app_view_editor_public))
                        Text(text = stringResource(id = R.string.app_view_editor_recipients))
                    }

                    Recipients.Unknown -> Text(text = stringResource(id = R.string.app_views_sharing_unknown), color = MaterialTheme.colorScheme.error)
                    null -> Unit
                }
            }
        },
        shape = MaterialTheme.shapes.large
    )
}

@Composable
private fun LeaveQuestion(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(text = stringResource(id = R.string.app_view_editor_discard)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(text = stringResource(id = android.R.string.cancel)) }
        },
        title = { Text(text = stringResource(id = R.string.app_view_editor_discard_title)) },
        shape = MaterialTheme.shapes.large
    )
}
