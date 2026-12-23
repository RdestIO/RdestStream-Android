package info.dvkr.screenstream.ui.recordings

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingFile
import info.dvkr.screenstream.recording.RecordingFolder
import info.dvkr.screenstream.upload.ActiveUpload
import info.dvkr.screenstream.upload.UploadController
import info.dvkr.screenstream.upload.UploadRecords
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Recordings screen (spec 6.6). The folder is listed by [reload] only: on the screen's resume, for each file the
 * recorder finishes and when the folder setting changes.
 */
internal class RecordingsViewModel(
    context: Context,
    private val appSettings: AppSettings,
    private val pairingSettings: PairingSettings,
    private val uploadController: UploadController,
    recordingController: RecordingController
) : ViewModel() {

    internal sealed interface Folder {
        data object Loading : Folder

        /** No folder, no grant on it, or the provider failed: the screen offers the folder picker. */
        data object NotChosen : Folder
        data object Ready : Folder
    }

    /** [selected]: names of [rows] that can be selected now, so [FileUploadState.NotSent] ones and only with [canUpload]. */
    @Immutable
    internal data class UiState(
        val folder: Folder,
        val rows: List<RecordingRow>,
        val selected: Set<String>,
        val canUpload: Boolean,
        val serverUnsupported: Boolean
    )

    private data class Listing(val folder: Folder, val files: List<RecordingFile>)

    private data class Uploads(
        val records: UploadRecords,
        val active: ActiveUpload?,
        val streamId: String?,
        val serverUnsupported: Boolean
    )

    private val appContext = context.applicationContext

    private val listing = MutableStateFlow(Listing(Folder.Loading, emptyList()))
    private val durations = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val selectedNames = MutableStateFlow<Set<String>>(emptySet())
    private var reloadJob: Job? = null

    private val uploads = combine(
        uploadController.records, uploadController.active, uploadController.serverUnsupported, pairingSettings.data
    ) { records, active, serverUnsupported, pairing ->
        val streamId = pairing.streamId.takeIf { pairing.deviceToken.isNotBlank() && it.isNotBlank() }
        Uploads(records, active, streamId, serverUnsupported)
    }

    internal val state: StateFlow<UiState> = combine(listing, uploads, durations, selectedNames) { listing, uploads, durations, selected ->
        val rows = RecordingRowsBuilder.build(listing.files, uploads.records, uploads.streamId, uploads.active, durations)
        val canUpload = uploads.streamId != null
        val selectable = if (canUpload) rows.filter { it.state == FileUploadState.NotSent }.mapTo(HashSet()) { it.file.name } else emptySet()
        UiState(listing.folder, rows, selected.filterTo(HashSet()) { it in selectable }, canUpload, uploads.serverUnsupported)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UiState(Folder.Loading, emptyList(), emptySet(), false, false))

    init {
        viewModelScope.launch { recordingController.finishedFiles.collect { reload() } }
        viewModelScope.launch {
            appSettings.data.map { it.recordingFolderUri }.distinctUntilChanged().drop(1).collect { reload() }
        }
        // Paired by a version that did not store the stream id: without it the list has no upload actions.
        viewModelScope.launch {
            pairingSettings.loaded.first { it }
            val pairing = pairingSettings.data.value
            if (pairing.deviceToken.isNotBlank() && pairing.streamId.isBlank()) uploadController.resolveStreamId()
        }
    }

    /** Lists the folder again, then reads the durations not known yet, newest file first. Cancels the previous reload. */
    internal fun reload() {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            appSettings.loaded.first { it }
            val folderUri = appSettings.data.value.recordingFolderUri
            val files = if (folderUri.isBlank()) null else withContext(Dispatchers.IO) { RecordingFolder.list(appContext, folderUri.toUri()) }
            listing.value = if (files == null) Listing(Folder.NotChosen, emptyList()) else Listing(Folder.Ready, files)
            if (files != null) uploadController.onFolderListed(files)
            // The names hold the start time, so this is newest first.
            files?.sortedByDescending { it.name }?.forEach { file ->
                val key = RecordingRowsBuilder.durationKey(file)
                if (key in durations.value) return@forEach
                val durationMs = withContext(Dispatchers.IO) { RecordingFolder.durationMs(appContext, file.uri) } ?: return@forEach
                durations.update { it + (key to durationMs) }
            }
        }
    }

    internal fun toggleSelected(fileName: String) {
        val current = state.value
        val selectable = current.canUpload && current.rows.any { it.file.name == fileName && it.state == FileUploadState.NotSent }
        if (selectable.not()) return
        selectedNames.update { if (fileName in it) it - fileName else it + fileName }
    }

    internal fun send(row: RecordingRow) {
        selectedNames.update { it - row.file.name }
        uploadController.send(listOf(row.file))
    }

    internal fun sendSelected() {
        val current = state.value
        val files = current.rows.filter { it.file.name in current.selected }.map { it.file }
        selectedNames.value = emptySet()
        if (files.isNotEmpty()) uploadController.send(files)
    }

    internal fun cancel(row: RecordingRow) {
        uploadController.cancel(row.file)
    }

    internal fun retry(row: RecordingRow) {
        uploadController.retry(row.file)
    }
}
