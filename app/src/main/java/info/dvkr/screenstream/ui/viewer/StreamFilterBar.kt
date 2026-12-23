package info.dvkr.screenstream.ui.viewer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.window.core.layout.WindowSizeClass
import info.dvkr.screenstream.R
import info.dvkr.screenstream.viewer.FilteredStreams
import info.dvkr.screenstream.viewer.StreamFilter
import info.dvkr.screenstream.viewer.TeamChoice
import info.dvkr.screenstream.viewer.TeamOptions

/**
 * The filter above both stream lists (spec 10.2): "Search", the team picker while [FilteredStreams.teams] is shown, "Online only".
 * [filtered] is [filter] applied to the list. In a window 600 dp wide or more, where the navigation rail starts, the three sit in one row.
 */
@Composable
internal fun StreamFilterBar(
    filter: StreamFilter,
    filtered: FilteredStreams,
    onQuery: (String) -> Unit,
    onTeam: (TeamChoice) -> Unit,
    onOnlineOnly: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    // Kept here, not read back from the filter: a field fed from a flow loses keys typed between two frames.
    var query by remember { mutableStateOf(filter.query) }
    val keyboard = LocalSoftwareKeyboardController.current

    val search: @Composable (Modifier) -> Unit = { fieldModifier ->
        OutlinedTextField(
            value = query,
            onValueChange = {
                query = it
                onQuery(it)
            },
            modifier = fieldModifier,
            label = { Text(text = stringResource(id = R.string.app_preview_filter_search)) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            singleLine = true
        )
    }
    val team: @Composable (Modifier) -> Unit = { pickerModifier ->
        TeamPicker(options = filtered.teams, chosen = filtered.team, onTeam = onTeam, modifier = pickerModifier)
    }
    val online: @Composable (Modifier) -> Unit = { toggleModifier ->
        OnlineOnlyToggle(checked = filter.onlineOnly, onChange = onOnlineOnly, modifier = toggleModifier)
    }

    val wide = currentWindowAdaptiveInfo().windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)
    Box(modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        if (wide) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                search(Modifier.weight(1F))
                if (filtered.teams.shown) team(Modifier.weight(1F))
                online(Modifier)
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                search(Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (filtered.teams.shown) {
                        team(Modifier.weight(1F))
                        online(Modifier)
                    } else {
                        online(Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

@Composable
private fun TeamChoice.label(): String = when (this) {
    TeamChoice.All -> stringResource(id = R.string.app_preview_filter_all_teams)
    TeamChoice.NoTeam -> stringResource(id = R.string.app_preview_filter_no_team)
    is TeamChoice.Team -> name
}

@Composable
private fun TeamPicker(options: TeamOptions, chosen: TeamChoice, onTeam: (TeamChoice) -> Unit, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { role = Role.DropdownList },
            shape = MaterialTheme.shapes.extraSmall,
            // Less than a button's padding: the row is narrow on a phone and the team's name needs the room.
            contentPadding = PaddingValues(start = 12.dp, end = 4.dp)
        ) {
            Text(text = chosen.label(), modifier = Modifier.weight(1F), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(
                painter = painterResource(R.drawable.chevron_right_24px),
                contentDescription = null,
                modifier = Modifier
                    .size(24.dp)
                    .rotate(if (expanded) 270F else 90F)
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.choices.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(text = choice.label(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = {
                        expanded = false
                        onTeam(choice)
                    },
                    modifier = Modifier.semantics { selected = choice == chosen },
                    trailingIcon = if (choice == chosen) {
                        { Icon(painter = painterResource(R.drawable.check_small_24px), contentDescription = null) }
                    } else null
                )
            }
        }
    }
}

@Composable
private fun OnlineOnlyToggle(checked: Boolean, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(id = R.string.app_preview_filter_online_only),
            modifier = Modifier.padding(start = 4.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyLarge
        )
        Switch(checked = checked, onCheckedChange = null)
    }
}
