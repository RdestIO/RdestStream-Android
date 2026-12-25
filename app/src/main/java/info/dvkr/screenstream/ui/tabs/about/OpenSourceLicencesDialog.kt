package info.dvkr.screenstream.ui.tabs.about

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.getVersionName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The licences of the app and of everything in the APK, from the bundled [OpenSourceLicences.ASSET]. */
@Composable
internal fun OpenSourceLicencesDialog(onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val context = LocalContext.current
        val notices by produceState<Result<Notices>?>(initialValue = null) {
            value = withContext(Dispatchers.IO) {
                runCatching { context.assets.open(OpenSourceLicences.ASSET).use { OpenSourceLicences.parse(it.readBytes().decodeToString()) } }
            }
        }
        var selected by rememberSaveable { mutableStateOf<Int?>(null) }
        // Hoisted: the list leaves composition while a component is open, and back returns to the same place in it.
        val listState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
        BackHandler(enabled = selected != null) { selected = null }

        val loaded = notices?.getOrNull()
        val component = selected?.let { loaded?.components?.getOrNull(it) }
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { if (component != null) selected = null else onDismiss() }) {
                        Icon(painter = painterResource(R.drawable.arrow_back_24px), contentDescription = stringResource(id = R.string.app_pref_back))
                    }
                    Text(
                        text = component?.name ?: stringResource(id = R.string.app_licences_title),
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                Box(modifier = Modifier.fillMaxSize()) {
                    val result = notices
                    when {
                        result == null -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))

                        loaded == null -> Text(
                            text = stringResource(id = R.string.app_licences_failed),
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(16.dp),
                            textAlign = TextAlign.Center
                        )

                        component == null -> ComponentList(notices = loaded, listState = listState, onSelect = { selected = loaded.components.indexOf(it) })

                        else -> ComponentDetail(notices = loaded, component = component, versionName = context.getVersionName())
                    }
                }
            }
        }
    }
}

@Composable
private fun sectionTitle(kind: String): String = stringResource(
    id = when (kind) {
        "app" -> R.string.app_licences_section_app
        "source" -> R.string.app_licences_section_source
        "native" -> R.string.app_licences_section_native
        else -> R.string.app_licences_section_maven
    }
)

@Composable
private fun ComponentList(notices: Notices, listState: LazyListState, onSelect: (NoticeComponent) -> Unit) {
    val openLabel = stringResource(id = R.string.app_licences_open)
    LazyColumn(modifier = Modifier.fillMaxSize(), state = listState) {
        notices.sections().forEach { (kind, components) ->
            item(key = "section-$kind") {
                Text(
                    text = sectionTitle(kind),
                    modifier = Modifier
                        .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
                        .semantics { heading() },
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.titleSmall
                )
            }
            items(items = components, key = { "${it.kind}:${it.name}:${it.artifact}" }) { component ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button, onClickLabel = openLabel) { onSelect(component) }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Text(text = component.name, style = MaterialTheme.typography.bodyLarge)
                    val artifact = component.artifact
                    Text(
                        text = if (component.natives.isEmpty() || artifact == null) component.licence
                        else component.licence + " · " + stringResource(id = R.string.app_licences_native_in, component.natives.joinToString(), artifact),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}

@Composable
private fun ComponentDetail(notices: Notices, component: NoticeComponent, versionName: String) {
    val facts = buildList {
        add(component.licence)
        component.version?.let { add(stringResource(id = R.string.app_licences_version, it)) }
        component.copyright?.let { add(it) }
        component.url?.let { add(it) }
        if (component.artifact != null && component.natives.isNotEmpty()) {
            add(stringResource(id = R.string.app_licences_native_in, component.natives.joinToString(), component.artifact))
        }
        if (component.files.isNotEmpty()) add(stringResource(id = R.string.app_licences_files, component.files.joinToString()))
        component.source?.let {
            add(stringResource(id = R.string.app_licences_source, it.path, it.asset, notices.releaseUrl(versionName), it.repository, it.commit))
        }
    }
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(items = facts) { fact ->
            Text(text = fact, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
        }
        component.texts.forEachIndexed { index, ref ->
            item(key = "title-$index") {
                HorizontalDivider(modifier = Modifier.padding(top = 16.dp))
                Text(
                    text = ref.title,
                    modifier = Modifier
                        .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)
                        .semantics { heading() },
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.titleSmall
                )
            }
            // A licence text can run to tens of kilobytes: one item per paragraph keeps the list lazy.
            items(items = notices.text(ref).split("\n\n")) { paragraph ->
                Text(
                    text = paragraph,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
