package info.dvkr.screenstream.ui.tabs.preview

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.dvkr.screenstream.R
import info.dvkr.screenstream.viewer.grid.GridPages
import info.dvkr.screenstream.viewer.views.ViewListState
import info.dvkr.screenstream.viewer.views.ViewRow
import org.koin.androidx.compose.koinViewModel

/** The Preview tab's views, read each time the segment shows and is not [covered] by a screen over the app; their position is not kept. */
@Composable
internal fun ViewsListContent(covered: Boolean, modifier: Modifier = Modifier, viewModel: ViewsViewModel = koinViewModel()) {
    LifecycleResumeEffect(viewModel, covered) {
        if (!covered) viewModel.shown()
        onPauseOrDispose { }
    }

    val list = viewModel.list.collectAsStateWithLifecycle()
    val refreshing = viewModel.refreshing.collectAsStateWithLifecycle()
    val message = viewModel.message.collectAsStateWithLifecycle()
    val deleting = viewModel.deleting.collectAsStateWithLifecycle()
    val deletingId = viewModel.deletingId.collectAsStateWithLifecycle()
    val perPage = GridPages.tilesPerPage(LocalConfiguration.current.smallestScreenWidthDp)

    Column(modifier = modifier) {
        message.value?.let { ViewsMessageRow(message = it, onDismiss = viewModel::dismissMessage) }
        ViewsListBody(
            list = list.value,
            refreshing = refreshing.value,
            deletingId = deletingId.value,
            onRefresh = viewModel::refresh,
            onOpen = { row -> viewModel.open(row, perPage) },
            onEdit = viewModel::edit,
            onDelete = viewModel::askDelete,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1F)
        )
        HorizontalDivider()
        TextButton(onClick = viewModel::newView, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            Icon(painter = painterResource(R.drawable.add_24px), contentDescription = null)
            Text(text = stringResource(id = R.string.app_views_new), modifier = Modifier.padding(start = 8.dp), maxLines = 1)
        }
    }

    deleting.value?.let { dialog -> DeleteViewDialog(dialog = dialog, onConfirm = viewModel::confirmDelete, onDismiss = viewModel::dismissDelete) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ViewsListBody(
    list: ViewListState,
    refreshing: Boolean,
    deletingId: String?,
    onRefresh: () -> Unit,
    onOpen: (ViewRow) -> Unit,
    onEdit: (ViewRow.Own) -> Unit,
    onDelete: (ViewRow.Own) -> Unit,
    modifier: Modifier = Modifier
) {
    PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = modifier) {
        when (list) {
            ViewListState.Loading -> CenteredMessage { CircularProgressIndicator() }

            ViewListState.Empty -> CenteredMessage {
                Text(text = stringResource(id = R.string.app_views_empty), textAlign = TextAlign.Center)
            }

            ViewListState.Failed -> CenteredMessage {
                Text(text = stringResource(id = R.string.app_views_list_error), color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                TextButton(onClick = onRefresh, modifier = Modifier.padding(top = 8.dp)) {
                    Text(text = stringResource(id = R.string.app_preview_retry), maxLines = 1)
                }
            }

            is ViewListState.Rows -> {
                val listState = rememberLazyListState()
                LazyColumn(modifier = Modifier.fillMaxSize(), state = listState) {
                    if (list.refreshFailed) {
                        item(key = "refresh-failed", contentType = "ERROR") {
                            Text(
                                text = stringResource(id = R.string.app_views_list_error),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                    items(items = list.rows, key = { it.key() }, contentType = { it.javaClass.simpleName }) { row ->
                        when (row) {
                            is ViewRow.Own -> {
                                OwnViewRow(
                                    row = row,
                                    deleting = deletingId == row.id,
                                    deleteEnabled = deletingId == null,
                                    onOpen = { onOpen(row) },
                                    onEdit = { onEdit(row) },
                                    onDelete = { onDelete(row) }
                                )
                                HorizontalDivider()
                            }

                            ViewRow.SharedHeader -> Text(
                                text = stringResource(id = R.string.app_views_shared),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.titleSmall
                            )

                            is ViewRow.Shared -> {
                                SharedViewRow(row = row, onOpen = { onOpen(row) })
                                HorizontalDivider()
                            }
                        }
                    }
                }
            }
        }
    }
}

// Prefixed: no view id can be another row's key.
private fun ViewRow.key(): String = when (this) {
    is ViewRow.Own -> "own:$id"
    ViewRow.SharedHeader -> "shared-header"
    is ViewRow.Shared -> "shared:$id"
}

/** [deleting]: this view's delete is under way. [deleteEnabled]: no delete is. */
@Composable
private fun OwnViewRow(
    row: ViewRow.Own,
    deleting: Boolean,
    deleteEnabled: Boolean,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = !deleting, role = Role.Button, onClick = onOpen)
            .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ViewRowText(name = row.name, details = pluralStringResource(R.plurals.app_views_streams, row.streams, row.streams), modifier = Modifier.weight(1F))
        if (deleting) {
            Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        } else Box {
            val expanded = remember { mutableStateOf(false) }
            IconButton(onClick = { expanded.value = true }) {
                Icon(painter = painterResource(R.drawable.more_vert_24px), contentDescription = stringResource(id = R.string.app_views_menu, row.name))
            }
            DropdownMenu(expanded = expanded.value, onDismissRequest = { expanded.value = false }) {
                DropdownMenuItem(
                    text = { Text(text = stringResource(id = R.string.app_views_edit)) },
                    onClick = {
                        expanded.value = false
                        onEdit()
                    }
                )
                DropdownMenuItem(
                    text = { Text(text = stringResource(id = R.string.app_views_delete)) },
                    onClick = {
                        expanded.value = false
                        onDelete()
                    },
                    enabled = deleteEnabled
                )
            }
        }
    }
}

@Composable
private fun SharedViewRow(row: ViewRow.Shared, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val details = listOf(row.owner, pluralStringResource(R.plurals.app_views_streams, row.streams, row.streams)).filter { it.isNotBlank() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ViewRowText(name = row.name, details = details.joinToString(separator = " · "), modifier = Modifier.weight(1F))
        Spacer(modifier = Modifier.size(48.dp))
    }
}

@Composable
private fun ViewRowText(name: String, details: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
        Text(
            text = details,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun ViewsMessageRow(message: ViewsMessage, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(
                    id = when (message) {
                        ViewsMessage.VIEW_GONE -> R.string.app_views_gone
                        ViewsMessage.DELETE_FAILED -> R.string.app_views_delete_failed
                    }
                ),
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
private fun DeleteViewDialog(dialog: DeleteDialog, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val warning = dialog.warning
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = warning != null) {
                Text(text = stringResource(id = R.string.app_views_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(id = android.R.string.cancel))
            }
        },
        title = { Text(text = stringResource(id = R.string.app_views_delete_title, dialog.name)) },
        text = when {
            warning == null -> {
                { Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
            }

            warning.teams.isEmpty() && !warning.published && !warning.unknown -> null

            else -> {
                {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (warning.teams.isNotEmpty()) {
                            Text(text = stringResource(id = R.string.app_views_delete_teams, warning.teams.joinToString(separator = ", ")))
                        }
                        if (warning.published) Text(text = stringResource(id = R.string.app_views_delete_public))
                        if (warning.unknown) Text(text = stringResource(id = R.string.app_views_sharing_unknown), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        shape = MaterialTheme.shapes.large
    )
}

/** Scrolls, so a pull refreshes the list in this state too. */
@Composable
private fun CenteredMessage(content: @Composable ColumnScope.() -> Unit) {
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
