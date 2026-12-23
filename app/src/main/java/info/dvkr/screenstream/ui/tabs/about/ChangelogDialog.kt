package info.dvkr.screenstream.ui.tabs.about

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.update.ChangelogEntry
import info.dvkr.screenstream.common.update.ChangelogSelector
import info.dvkr.screenstream.update.AppUpdateError
import info.dvkr.screenstream.update.ChangelogState

/**
 * "What changes if I update", as published by the server and narrowed to what this device has not got
 * yet. Every branch of [ChangelogState] renders something a person can act on: notes, "nothing newer",
 * "this server publishes none", or "the fetch failed, try again".
 *
 * Deliberately a dialog and not a screen: it is read once, next to the button that acts on it.
 */
@Composable
internal fun ChangelogDialog(state: ChangelogState, onDismiss: () -> Unit) {
    if (state is ChangelogState.Hidden) return

    // The notes ship in several languages; show the viewer's, with ChangelogSelector's fallback when
    // that release was not translated.
    val languageTag = LocalConfiguration.current.locales[0].toLanguageTag()

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(text = stringResource(id = android.R.string.ok)) }
        },
        title = { Text(text = stringResource(id = R.string.app_update_changelog_title)) },
        text = {
            when (state) {
                ChangelogState.Hidden -> Unit

                ChangelogState.Loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(
                        text = stringResource(id = R.string.app_update_changelog_loading),
                        modifier = Modifier.padding(start = 12.dp),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }

                is ChangelogState.Loaded -> if (state.entries.isEmpty()) {
                    Text(
                        text = stringResource(id = R.string.app_update_changelog_empty),
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            // Bounded and scrollable: a device several releases behind gets a long list,
                            // and a dialog taller than the screen would hide its own OK button.
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        state.entries.forEach { entry ->
                            ChangelogEntryBlock(entry = entry, languageTag = languageTag)
                        }
                    }
                }

                is ChangelogState.Failed -> Text(
                    text = stringResource(
                        id = when (state.reason) {
                            // Every server older than the endpoint answers 404 too, and that is not a
                            // fault worth alarming anyone about.
                            is AppUpdateError.NotAvailable -> R.string.app_update_changelog_none
                            else -> R.string.app_update_changelog_failed
                        }
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    )
}

@Composable
private fun ChangelogEntryBlock(entry: ChangelogEntry, languageTag: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = if (entry.date.isBlank()) entry.version else "${entry.version} · ${entry.date}",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary
        )
        ChangelogSelector.notesFor(entry, languageTag).forEach { note ->
            Row(modifier = Modifier.fillMaxWidth()) {
                Text(text = "•", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = note,
                    modifier = Modifier.padding(start = 8.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}
