package info.dvkr.screenstream.ui.tabs.preview

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.R
import info.dvkr.screenstream.auth.AuthMessage
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.ui.viewer.StreamFilterBar
import info.dvkr.screenstream.ui.viewer.closeMessageText
import info.dvkr.screenstream.viewer.CloseMessage
import info.dvkr.screenstream.viewer.ListState
import info.dvkr.screenstream.viewer.StreamRow
import info.dvkr.screenstream.viewer.views.PreviewSegment
import org.koin.androidx.compose.koinViewModel
import java.util.Locale

/**
 * [covered]: a screen over the whole app hides the tab while it stays selected. A tap on a live stream opens its preview. [listState] is the
 * list's position, kept by the caller across tab switches; a logout puts it back on top.
 */
@Composable
internal fun PreviewTabContent(
    covered: Boolean,
    listState: LazyListState,
    modifier: Modifier = Modifier,
    viewModel: PreviewTabViewModel = koinViewModel()
) {
    LifecycleResumeEffect(viewModel, covered) {
        viewModel.setVisible(!covered)
        onPauseOrDispose { viewModel.setVisible(false) }
    }

    // Opened here, from the activity that shows the tab now: the address outlives a rotation in the view model.
    val launch = viewModel.browserLaunch.collectAsStateWithLifecycle().value
    val context = LocalContext.current
    LaunchedEffect(launch) {
        if (launch != null) viewModel.onBrowserTried(launch, openInBrowser(context, launch.url))
    }

    val header = viewModel.header.collectAsStateWithLifecycle()
    val loggedIn = header.value is PreviewHeader.LoggedIn
    LaunchedEffect(loggedIn) { listState.topWhenLoggedOut(loggedIn) }

    when (val state = header.value) {
        is PreviewHeader.LoggedIn -> Column(modifier = modifier) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1F)) {
                    Text(
                        text = state.name ?: stringResource(id = R.string.app_preview_signed_in),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium
                    )
                    // The session may be on another server than the paired one.
                    Text(
                        text = state.host,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                // Without a browser only the identity provider's session stays; the app is logged out all the same.
                TextButton(onClick = viewModel::logout) {
                    Text(text = stringResource(id = R.string.app_preview_logout), maxLines = 1)
                }
            }
            val segment = viewModel.segment.collectAsStateWithLifecycle()
            segment.value?.let { selected -> SegmentRow(selected = selected, onSelect = viewModel::selectSegment) }
            HorizontalDivider()
            val closeMessage = viewModel.closeMessage.collectAsStateWithLifecycle()
            closeMessage.value?.let { message -> CloseMessageRow(message = message, onDismiss = viewModel::consumeCloseMessage) }
            when (segment.value) {
                PreviewSegment.STREAMS -> {
                    val list = viewModel.list.collectAsStateWithLifecycle()
                    val refreshing = viewModel.refreshing.collectAsStateWithLifecycle()
                    val filter = viewModel.filter.collectAsStateWithLifecycle()
                    val rows = (list.value as? ListState.Rows)?.rows.orEmpty()
                    val filtered = remember(rows, filter.value) { filter.value.applyTo(rows, Locale.getDefault()) }
                    // Above the list, not one of its rows: the rows, their keys and the scroll rules stay as they were.
                    if (list.value is ListState.Rows) {
                        StreamFilterBar(
                            filter = filter.value,
                            filtered = filtered,
                            // A changed filter shows its result from the top.
                            onQuery = {
                                listState.requestScrollToItem(0)
                                viewModel.search(it)
                            },
                            onTeam = {
                                listState.requestScrollToItem(0)
                                viewModel.chooseTeam(it)
                            },
                            onOnlineOnly = {
                                listState.requestScrollToItem(0)
                                viewModel.showOnlineOnly(it)
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        HorizontalDivider()
                    }
                    val focusManager = LocalFocusManager.current
                    val keyboard = LocalSoftwareKeyboardController.current
                    // Whatever covers the tab (a full screen, Recordings): keys would go to the hidden field of "Search".
                    LaunchedEffect(covered) {
                        if (covered) {
                            focusManager.clearFocus()
                            keyboard?.hide()
                        }
                    }
                    StreamListContent(
                        list = list.value,
                        shown = filtered.rows,
                        refreshing = refreshing.value,
                        onRefresh = viewModel::refresh,
                        // The keyboard of "Search" goes before the preview covers the tab.
                        onOpenStream = { row ->
                            focusManager.clearFocus()
                            keyboard?.hide()
                            viewModel.open(row)
                        },
                        listState = listState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1F)
                    )
                }

                PreviewSegment.VIEWS -> ViewsListContent(
                    covered = covered,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1F)
                )

                null -> Unit
            }
        }

        else -> LoginCard(
            header = state,
            viewModel = viewModel,
            modifier = modifier
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SegmentRow(selected: PreviewSegment, onSelect: (PreviewSegment) -> Unit, modifier: Modifier = Modifier) {
    SingleChoiceSegmentedButtonRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
    ) {
        PreviewSegment.entries.forEachIndexed { index, segment ->
            SegmentedButton(
                selected = segment == selected,
                onClick = { onSelect(segment) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = PreviewSegment.entries.size),
                label = { Text(text = stringResource(id = segment.label()), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            )
        }
    }
}

@StringRes
private fun PreviewSegment.label(): Int = when (this) {
    PreviewSegment.STREAMS -> R.string.app_preview_segment_streams
    PreviewSegment.VIEWS -> R.string.app_preview_segment_views
}

@Composable
private fun CloseMessageRow(message: CloseMessage, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = closeMessageText(message),
                modifier = Modifier
                    .weight(1F)
                    .padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium
            )
            IconButton(onClick = onDismiss) {
                Icon(painter = painterResource(R.drawable.close_24px), contentDescription = stringResource(id = R.string.app_preview_close))
            }
        }
        HorizontalDivider()
    }
}

@Composable
private fun LoginCard(
    header: PreviewHeader,
    viewModel: PreviewTabViewModel,
    modifier: Modifier = Modifier
) {
    val starting = viewModel.starting.collectAsStateWithLifecycle()
    val noBrowser = viewModel.noBrowser.collectAsStateWithLifecycle()

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        ElevatedCard(
            modifier = Modifier
                .padding(16.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = stringResource(id = R.string.app_preview_title),
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center
                )

                when (header) {
                    is PreviewHeader.Login -> {
                        val message = if (noBrowser.value) R.string.app_preview_no_browser else header.message?.text()
                        if (message != null) StatusText(text = stringResource(id = message), error = true)
                    }

                    is PreviewHeader.NotSupported -> StatusText(text = stringResource(id = R.string.app_preview_login_unsupported))

                    is PreviewHeader.NeedsHttps -> StatusText(text = stringResource(id = R.string.app_preview_https_required))

                    is PreviewHeader.Ipv6Address -> StatusText(text = stringResource(id = R.string.app_preview_ipv6_address))

                    is PreviewHeader.Unreachable -> {
                        StatusText(text = stringResource(id = R.string.app_preview_server_unreachable), error = true)
                        TextButton(onClick = viewModel::retryConfig, modifier = Modifier.padding(top = 8.dp)) {
                            Text(text = stringResource(id = R.string.app_preview_retry), maxLines = 1)
                        }
                    }

                    PreviewHeader.Loading, PreviewHeader.CompletingLogin, is PreviewHeader.LoggedIn ->
                        CircularProgressIndicator(modifier = Modifier.padding(top = 16.dp))
                }

                // Any server for viewing; the pairing keeps its own. Starts with the paired server.
                if (header is PreviewHeader.Login || header is PreviewHeader.NotSupported || header is PreviewHeader.NeedsHttps ||
                    header is PreviewHeader.Ipv6Address || header is PreviewHeader.Unreachable
                ) {
                    val prefill = viewModel.loginAddress.collectAsStateWithLifecycle().value
                    var address by rememberSaveable(prefill) { mutableStateOf(prefill) }
                    OutlinedTextField(
                        value = address,
                        onValueChange = { address = it },
                        modifier = Modifier
                            .padding(top = 16.dp)
                            .fillMaxWidth(),
                        label = { Text(text = stringResource(R.string.app_pairing_server_url)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { if (starting.value.not()) viewModel.login(address) })
                    )
                    Button(
                        onClick = { viewModel.login(address) },
                        modifier = Modifier.padding(top = 16.dp),
                        enabled = starting.value.not() && address.isNotBlank(),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Text(text = stringResource(id = R.string.app_preview_login), maxLines = 1)
                    }
                }
            }
        }
    }
}

/** [shown]: the rows of [list] the filter lets through (spec 10.2). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StreamListContent(
    list: ListState,
    shown: List<StreamRow>,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onOpenStream: (StreamRow) -> Unit,
    listState: LazyListState,
    modifier: Modifier = Modifier
) {
    PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = modifier) {
        when (list) {
            ListState.Loading -> ListMessage { CircularProgressIndicator() }

            ListState.Empty -> ListMessage {
                Text(text = stringResource(id = R.string.app_preview_empty), textAlign = TextAlign.Center)
            }

            ListState.Failed -> ListMessage {
                Text(
                    text = stringResource(id = R.string.app_preview_list_error),
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center
                )
                TextButton(onClick = onRefresh, modifier = Modifier.padding(top = 8.dp)) {
                    Text(text = stringResource(id = R.string.app_preview_retry), maxLines = 1)
                }
            }

            is ListState.Rows -> {
                val atTop = remember(listState) {
                    derivedStateOf { staysAtTop(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset) }
                }
                // Here, before the new rows are measured: the measure would keep the first visible row and the row added above it hidden.
                if (atTop.value) listState.requestScrollToItem(0)
                LazyColumn(modifier = Modifier.fillMaxSize(), state = listState) {
                    if (list.refreshFailed) {
                        // Row keys carry a prefix, so no stream id can be this key.
                        item(key = "refresh-failed", contentType = "ERROR") {
                            Text(
                                text = stringResource(id = R.string.app_preview_list_error),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                    // A row of the list, so a pull refreshes it too.
                    if (shown.isEmpty()) {
                        item(key = "filter-empty", contentType = "EMPTY") {
                            Text(
                                text = stringResource(id = R.string.app_preview_empty),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 32.dp),
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                    items(items = shown, key = { "stream:${it.id}" }, contentType = { "STREAM" }) { row ->
                        StreamRowItem(row = row, onOpen = { onOpenStream(row) })
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

/**
 * A list at its very top before new rows are measured stays at its top, so a row added above its first one shows: a stream that went
 * live, the refresh error. A list scrolled down, even partly into its first row, keeps its first visible row.
 */
internal fun staysAtTop(firstVisibleItemIndex: Int, firstVisibleItemScrollOffset: Int): Boolean =
    firstVisibleItemIndex == 0 && firstVisibleItemScrollOffset == 0

/**
 * Logged out, the list goes back on top at once, also before its first layout: a state restored after a rotation behind the login card
 * (scrollToItem would wait for that layout, and the next account's list would open at the old position).
 */
internal fun LazyListState.topWhenLoggedOut(loggedIn: Boolean) {
    if (loggedIn.not()) requestScrollToItem(0)
}

/** Scrolls, so a pull refreshes the list in this state too. */
@Composable
private fun ListMessage(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content
    )
}

@Composable
private fun StreamRowItem(row: StreamRow, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val details = listOfNotNull(
        if (row.thisDevice) stringResource(id = R.string.app_preview_this_device) else null,
        row.stopReason?.let { stringResource(id = it.text) }
    ).joinToString(separator = " · ")

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (row.live) Modifier.clickable(role = Role.Button, onClick = onOpen) else Modifier)
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val liveText = stringResource(id = if (row.live) R.string.app_preview_live else R.string.app_preview_offline)
        Box(
            modifier = Modifier
                .size(10.dp)
                .background(color = if (row.live) LiveDot else StoppedDot, shape = CircleShape)
                .semantics { contentDescription = liveText }
        )
        Column(
            modifier = Modifier
                .weight(1F)
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = row.name,
                    modifier = Modifier.weight(1F),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge
                )
                if (row.team != null) {
                    Text(
                        text = row.team,
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .widthIn(max = 160.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
            if (details.isNotEmpty()) {
                Text(text = details, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (row.live) {
            Icon(
                painter = painterResource(R.drawable.chevron_right_24px),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Spacer(modifier = Modifier.size(24.dp))
        }
    }
}

internal val LiveDot = Color(0xFF43A047)
internal val StoppedDot = Color(0xFF78909C)

@Composable
private fun StatusText(text: String, error: Boolean = false) {
    Text(
        text = text,
        modifier = Modifier.padding(top = 16.dp),
        color = if (error) MaterialTheme.colorScheme.error else Color.Unspecified,
        style = MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Center
    )
}

@StringRes
private fun AuthMessage.text(): Int = when (this) {
    AuthMessage.SESSION_EXPIRED -> R.string.app_preview_session_expired
    AuthMessage.ACCOUNT_BLOCKED -> R.string.app_preview_account_blocked
    AuthMessage.LOGIN_CANCELLED -> R.string.app_preview_login_cancelled
    AuthMessage.LOGIN_FAILED -> R.string.app_preview_login_failed
}

/**
 * In a Custom Tab, or in the browser itself when it has none. False on a device without a browser, and when the start is refused (a
 * browser activity's SecurityException on some ROMs): thrown from the tab's effect, it would end the process and a running broadcast.
 */
internal fun openInBrowser(context: Context, url: String): Boolean = try {
    CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, Uri.parse(url))
    true
} catch (cause: RuntimeException) {
    // The class only: an ActivityNotFoundException's message holds the intent, the login's state with it.
    XLog.w(context.getLog("openInBrowser", "Not opened: ${cause.javaClass.simpleName}"))
    false
}
