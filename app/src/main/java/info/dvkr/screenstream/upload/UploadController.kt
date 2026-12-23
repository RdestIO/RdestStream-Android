package info.dvkr.screenstream.upload

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModuleManager
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.UploadMode
import info.dvkr.screenstream.pairing.PairingApi
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The file being uploaded and how many of its bytes are sent. */
internal data class ActiveUpload(val key: UploadKey, val sentBytes: Long)

/**
 * The stream the queue uploads to; `null` when nothing may be uploaded: no token, no stream id, or a `401` for this token
 * ([halted]). The controller's plan and the runner's early exit both decide through this, so a run that ends here always
 * leaves a plan that wants no work (no restart loop).
 */
internal fun PairingSettings.Data.uploadStreamId(halted: (token: String) -> Boolean): String? =
    streamId.takeIf { deviceToken.isNotBlank() && it.isNotBlank() && halted(deviceToken).not() }

/**
 * The stream id of the pairing with [token] once [pairing] has one; `null` when [timeout] passes first or the pairing
 * changes (unpaired, or paired again).
 */
internal suspend fun awaitStreamId(pairing: Flow<PairingSettings.Data>, token: String, timeout: Duration): String? =
    withTimeoutOrNull(timeout) { pairing.first { it.deviceToken != token || it.streamId.isNotBlank() } }
        ?.takeIf { it.deviceToken == token }?.streamId

/**
 * A new process's removals of the progress notification a dead one left ([UploadNotifier.removeLeftoverProgress]): one
 * now and one [later], for a foreground service the system restarts after the first. [remove] leaves what a run holds.
 */
internal suspend fun removeLeftoverNowAndLater(remove: () -> Unit, later: Duration, sleep: suspend (Duration) -> Unit) {
    remove()
    sleep(later)
    remove()
}

/**
 * "Cancel" in the notification: [pairing]'s stream's queued records leave the queue through [update]; each comes back
 * with the entries [sending] hands over for it.
 */
internal suspend fun cancelQueue(
    pairing: PairingSettings.Data,
    sending: SendingItem,
    update: suspend (transform: (UploadRecords) -> UploadRecords) -> Unit,
): List<Pair<UploadRecord, List<String>>> {
    var removed = emptyList<Pair<UploadRecord, List<String>>>()
    update { records ->
        // Inside the update, before the run can see its record gone and take the next item: an entry its transfer learns
        // from now on is deleted by onEntryKnown.
        removed = records.queued(pairing.streamId).map { it to sending.cancelled(it, pairing) }
        records.cancelAllQueued(pairing.streamId)
    }
    return removed
}

/**
 * The server entries the transfer of the item being sent learns, and the pairing that item was cancelled with. A cancel
 * reads the removed record, which lacks an entry its transfer has not saved yet (the answer to `create` arriving as the
 * item is cancelled), and the transfer cannot save it into a record that is gone: whichever of the two comes second hands
 * the entry over for deletion, each entry once. An item is a record's key and sequence, so a file queued again is another.
 * An entry whose `create` answer the stopped work never reads stays unknown here; the server's cleanup removes it.
 */
internal class SendingItem {
    private var item: Pair<UploadKey, Long>? = null
    private val uploadIds = LinkedHashSet<String>()
    private var cancelledWith: PairingSettings.Data? = null

    /** A run took [record]; it replaces the previous item. */
    @Synchronized
    fun taken(record: UploadRecord) {
        item = record.key to record.sequence
        uploadIds.clear()
        record.uploadId?.let { uploadIds += it }
        cancelledWith = null
    }

    /** The transfer of [record] holds the entry [uploadId]: the pairing to delete it with when [record] is cancelled and the entry is new. */
    @Synchronized
    fun learned(record: UploadRecord, uploadId: String): PairingSettings.Data? {
        if (item != record.key to record.sequence) return null
        val added = uploadIds.add(uploadId)
        return if (added) cancelledWith else null
    }

    /** [record], removed from the queue, is cancelled with [pairing]: the entries its transfer learned. None when it is not the item. */
    @Synchronized
    fun cancelled(record: UploadRecord, pairing: PairingSettings.Data): List<String> {
        if (item != record.key to record.sequence) return emptyList()
        cancelledWith = pairing
        return uploadIds.toList()
    }
}

/**
 * Deletes the server entry of a cancelled upload (spec 6.7). An attempt that fails for a transient reason is repeated after
 * [UploadRetryPolicy.inRunDelayMs] (at least the server's Retry-After), at most six attempts, each with the longer timeout
 * of [UploadService.delete]. Nothing is deleted once [keep] answers that the file is queued again: its re-send resumes the
 * same entry by client id. An entry this gives up on stays until the server's cleanup of uploads idle for 7 days.
 */
internal class UploadEntryDeletion(
    private val delete: suspend (uploadId: String) -> Unit,
    private val keep: suspend () -> Boolean,
    private val sleep: suspend (Long) -> Unit,
) {
    enum class Outcome { DELETED, GONE, KEPT, NOT_DELETED }

    suspend fun run(uploadId: String): Outcome {
        var attempt = 0
        while (true) {
            if (keep()) return Outcome.KEPT.also { XLog.i(getLog("run", "$uploadId: the file is queued again, the entry is kept")) }
            attempt++
            val error = try {
                delete(uploadId)
                return Outcome.DELETED.also { XLog.i(getLog("run", "$uploadId: deleted, attempt $attempt")) }
            } catch (cause: CancellationException) {
                // Only the end of this coroutine ends the deletion; a cancellation from inside the HTTP client is a failure.
                if (currentCoroutineContext().isActive.not()) throw cause
                UploadApiError.Transient("cancelled: ${cause.message}", cause = cause)
            } catch (cause: UploadApiError) {
                cause
            }
            if (error is UploadApiError.NotFound) return Outcome.GONE.also { XLog.i(getLog("run", "$uploadId: already gone")) }
            val waitMs = (error as? UploadApiError.Transient)
                ?.let { transient -> UploadRetryPolicy.inRunDelayMs(attempt)?.let { maxOf(it, transient.retryAfterMs ?: 0) } }
            if (waitMs == null) {
                XLog.w(getLog("run", "$uploadId: not deleted, attempt $attempt: ${error.message}"), error)
                return Outcome.NOT_DELETED
            }
            XLog.w(getLog("run", "$uploadId: attempt $attempt failed: ${error.message}; next in $waitMs ms"), error)
            sleep(waitMs)
        }
    }
}

/**
 * Owns the upload queue (spec 6.7): queues finished recordings in the automatic modes, takes the list's actions, keeps the
 * unique WorkManager work in line with the queue through [UploadScheduler], and answers [UploadRunner].
 *
 * App-scoped, started once in ScreenStreamApp.onCreate, so also in a process WorkManager or the boot receiver starts. The
 * plan waits for the three stores: before they load the token looks blank, and planning then would cancel the work.
 * Nothing here throws into its callers.
 */
internal class UploadController(
    context: Context,
    private val appSettings: AppSettings,
    private val pairingSettings: PairingSettings,
    private val pairingApi: PairingApi,
    private val recordingController: RecordingController,
    private val streamingModulesManager: StreamingModuleManager,
    private val store: UploadStore,
    private val scheduler: UploadScheduler,
    private val uploadApi: UploadApi,
    private val notifier: UploadNotifier,
) {
    private companion object {
        /** No `me/config` call of [resolveStreamId] within this of the previous one in the process (integration.md). */
        const val CONFIG_MIN_GAP_MS = 5_000L

        /** Before the watch of the upload work is subscribed again after an error. */
        const val LEFT_RUNNING_RETRY_MS = 5_000L

        /** How long a finished file waits for a stream id [resolveStreamId] could not get. */
        val STREAM_ID_WAIT = 2.minutes

        /**
         * Between the removal start() posts and the next one. On the phone the restarted service posted its notification
         * 0.2-0.3 s after start(), 3.5-3.7 s after the process started.
         */
        val LATE_LEFTOVER_PASS = 10.seconds
    }

    private val connectivityManager: ConnectivityManager? = context.applicationContext.getSystemService(ConnectivityManager::class.java)

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
                CoroutineExceptionHandler { _, cause -> XLog.e(getLog("scope", "Unhandled: ${cause.message}"), cause) }
    )
    private val planMutex = Mutex()
    private val resolveMutex = Mutex()

    private val ready = MutableStateFlow(false)
    private val streaming = MutableStateFlow(false)

    /** The token the server answered `401` to; the queue stays put for it until the pairing changes. */
    private val haltedToken = MutableStateFlow<String?>(null)
    private val activeFlow = MutableStateFlow<ActiveUpload?>(null)
    private val serverUnsupportedFlow = MutableStateFlow(false)
    private val sending = SendingItem()

    @Volatile
    private var lastIdleExitAtMs: Long? = null

    /** Token and stream id of the last [resolveStreamId] fetch, for callers that waited for it. */
    @Volatile
    private var resolved: Pair<String, String>? = null

    val records: StateFlow<UploadRecords> = store.records
    val active: StateFlow<ActiveUpload?> = activeFlow.asStateFlow()
    val serverUnsupported: StateFlow<Boolean> = serverUnsupportedFlow.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        XLog.d(getLog("start"))
        notifier.createChannels()
        // No run exists yet in a new process: a progress notification now is one a dead process left behind. When it died in
        // the foreground, the system brings WorkManager's foreground service up again as this process starts, and the
        // service posts that notification once it handles its start requests. Those normally wait on the main thread until
        // Application.onCreate returns, so the removal is queued behind them (Main, not immediate). Android does not
        // guarantee that order: the removal runs again when the stores load and LATE_LEFTOVER_PASS after the first.
        scope.launch(Dispatchers.Main) { removeLeftoverNowAndLater(notifier::removeLeftoverProgress, LATE_LEFTOVER_PASS) { delay(it) } }
        streamingModulesManager.activeModuleStateFlow
            .flatMapLatest { module -> module?.isStreaming ?: flowOf(false) }
            .onEach { streaming.value = it }
            .catch { XLog.e(this@UploadController.getLog("streaming.catch: ${it.message}"), it) }
            .launchIn(scope)

        // Subscribed at once: finishedFiles does not replay.
        scope.launch {
            recordingController.finishedFiles.collect { file ->
                ready.first { it }
                guarded("onFileFinished") { onFileFinished(file) }
            }
        }

        scope.launch {
            pairingSettings.loaded.first { it }
            appSettings.loaded.first { it }
            store.loaded.first { it }
            ready.value = true
            XLog.d(this@UploadController.getLog("start", "Ready"))
            notifier.removeLeftoverProgress()

            // A switch to MANUAL only, not the loaded value: after an I/O error the settings store publishes its defaults
            // (MANUAL) as loaded, and that must not empty the automatic queue.
            launch {
                appSettings.data.map { it.recordingUploadMode }.distinctUntilChanged().drop(1).collect { mode ->
                    if (mode == UploadMode.MANUAL) guarded("dropAutoQueued") { store.update { it.dropAutoQueued() } }
                }
            }
            // Every unpair clears the token. The cleanup runs here, in the app's scope, so it is not lost with the scope of
            // whoever cleared it (a ViewModel cleared mid-way).
            launch {
                pairingSettings.data.map { it.serverBaseUrl to it.deviceToken }.distinctUntilChanged().drop(1)
                    .collect { (_, token) ->
                        serverUnsupportedFlow.value = false
                        haltedToken.value = null
                        if (token.isBlank()) onUnpaired()
                    }
            }
            launch {
                combine(
                    store.records, appSettings.data.map { it.recordingUploadMode }, streaming, pairingSettings.data, haltedToken
                ) { records, mode, isStreaming, pairing, halted -> requiredNetwork(records, mode, isStreaming, pairing, halted) }
                    .distinctUntilChanged()
                    .collect { plan(userRequested = false) }
            }
            // The error notification follows the paired stream's failed files, whatever changed them. The loaded value posts
            // nothing: a notification the operator dismissed is not brought back by every new process.
            launch {
                combine(store.records, pairingSettings.data) { records, pairing ->
                    records.failedOf(pairing.streamId.takeIf { pairing.deviceToken.isNotBlank() })
                }
                    .distinctUntilChanged()
                    .drop(1)
                    .catch { XLog.e(this@UploadController.getLog("failures.catch: ${it.message}"), it) }
                    .collect { failed -> notifier.showFailures(FailureNotice.of(failed)) }
            }
            // Kept alive: without it an idle exit would never re-plan for the rest of the process.
            launch {
                scheduler.leftRunning
                    .retryWhen { cause, _ ->
                        XLog.e(this@UploadController.getLog("leftRunning.retryWhen: ${cause.message}"), cause)
                        delay(LEFT_RUNNING_RETRY_MS)
                        true
                    }
                    .collect { plan(userRequested = false) }
            }
        }
    }

    /**
     * The paired stream's id. Empty after an update from a version that did not store it: then one `me/config` call, which
     * saves the id only, unless the previous `me/config` of the process is less than 5 s old. One call at a time; callers
     * that waited for it get its result. `null` when there is no id.
     */
    suspend fun resolveStreamId(): String? {
        pairingSettings.loaded.first { it }
        pairingSettings.data.value.streamId.takeIf { it.isNotBlank() }?.let { return it }
        return resolveMutex.withLock {
            val data = pairingSettings.data.value
            val earlier = resolved
            when {
                data.streamId.isNotBlank() -> data.streamId
                data.deviceToken.isBlank() -> null
                earlier != null && earlier.first == data.deviceToken -> earlier.second
                else -> fetchStreamId(data)
            }
        }
    }

    private suspend fun fetchStreamId(data: PairingSettings.Data): String? {
        val lastConfigAtMs = pairingApi.lastConfigAtMs
        if (lastConfigAtMs != null && SystemClock.elapsedRealtime() - lastConfigAtMs < CONFIG_MIN_GAP_MS) {
            XLog.i(getLog("fetchStreamId", "Skipped: me/config was read less than 5 s ago"))
            return null
        }
        return try {
            val fetchedId = pairingApi.getConfig(data.serverBaseUrl, data.deviceToken).id
            var sameToken = false
            val written = pairingSettings.updateData {
                // The pairing may have changed during the call: the id belongs to the token that asked.
                if (deviceToken == data.deviceToken) copy(streamId = fetchedId).also { sameToken = true } else this
            }
            if (sameToken && written) fetchedId.also { resolved = data.deviceToken to it } else null
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            XLog.w(getLog("fetchStreamId", "Failed: ${cause.message}"), cause)
            null
        }
    }

    /**
     * Clears the queue: the server drops its unfinished uploads itself after 7 days (spec 6.7), so no `DELETE`. Runs when
     * the stored token turns blank.
     */
    suspend fun onUnpaired() {
        XLog.i(getLog("onUnpaired"))
        guarded("onUnpaired.cancel") { cancelWork() }
        guarded("onUnpaired.keepOnlySent") { store.update { it.keepOnlySent() } }
        activeFlow.value = null
    }

    fun send(files: List<RecordingFile>) {
        launchAction("send") { enqueueManual(files) }
    }

    fun retry(file: RecordingFile) {
        launchAction("retry") { enqueueManual(listOf(file)) }
    }

    fun cancel(file: RecordingFile) {
        launchAction("cancel") {
            val pairing = pairingSettings.data.value
            val key = UploadKey(pairing.streamId, file.name, file.sizeBytes)
            var removed: UploadRecord? = null
            var learned = emptyList<String>()
            store.update { records ->
                removed = records.find(key)?.takeIf { it.status == UploadStatus.QUEUED }
                // Inside the update, before the run can see the record gone and take the next item: an entry its transfer
                // learns from now on is deleted by onEntryKnown.
                removed?.let { learned = sending.cancelled(it, pairing) }
                records.cancel(key)
            }
            val record = removed ?: return@launchAction
            if (activeFlow.value?.key == key) cancelWork()
            deleteOnServer(pairing, record.key, listOfNotNull(record.uploadId) + learned)
            plan(userRequested = false)
        }
    }

    /**
     * "Cancel" in the notification: the stream's whole queue. The notification goes too, with the foreground service that
     * holds it when no run of this process does: a dead process leaves one behind that no run would remove. The job ends
     * once the queue is cleared and the work re-planned; the server's entries are deleted after that.
     */
    fun cancelAll(): Job =
        launchAction("cancelAll") {
            val pairing = pairingSettings.data.value
            val removed = if (pairing.streamId.isNotBlank()) cancelQueue(pairing, sending) { store.update(it) } else emptyList()
            cancelWork()
            notifier.removeLeftoverProgress()
            removed.forEach { (record, learned) -> deleteOnServer(pairing, record.key, listOfNotNull(record.uploadId) + learned) }
            plan(userRequested = false)
        }

    /**
     * A successful listing of the recordings folder: the paired stream's failed and sent records of files not in [files]
     * go, so the error count matches the Recordings screen. Queued records stay.
     */
    fun onFolderListed(files: List<RecordingFile>) {
        launchAction("onFolderListed") {
            val pairing = pairingSettings.data.value
            if (pairing.deviceToken.isBlank() || pairing.streamId.isBlank()) return@launchAction
            store.update { it.dropUnlisted(pairing.streamId, files) }
        }
    }

    fun conditions(): UploadConditions = UploadConditions(
        mode = appSettings.data.value.recordingUploadMode,
        unmetered = connectivityManager?.isActiveNetworkMetered?.not() ?: false,
        streaming = streaming.value
    )

    fun publishActive(active: ActiveUpload?) {
        activeFlow.value = active
    }

    fun isHalted(token: String): Boolean = haltedToken.value == token

    fun onUnauthorized(token: String) {
        XLog.w(getLog("onUnauthorized", "The queue stops until the pairing changes"))
        haltedToken.value = token
    }

    fun onServerUnsupported() {
        serverUnsupportedFlow.value = true
    }

    /** Called once per run, from the runner's `finally`. An idle exit delays the next automatic run (Review Focus 2). */
    fun onRunFinished(idle: Boolean) {
        lastIdleExitAtMs = if (idle) SystemClock.elapsedRealtime() else null
    }

    /**
     * A run took [record], so the last idle exit no longer holds: a plan made before this run ends (after "Cancel" on the
     * item being sent) does not wait out its delay. [record] is the item a cancel matches with [onEntryKnown].
     */
    fun onItemTaken(record: UploadRecord) {
        lastIdleExitAtMs = null
        sending.taken(record)
    }

    /**
     * The transfer of [record] holds the server entry [uploadId]. Called before the count is saved and without suspending,
     * so a stopped work cannot skip it; the entry of an item cancelled meanwhile is deleted here.
     */
    fun onEntryKnown(record: UploadRecord, uploadId: String) {
        val pairing = sending.learned(record, uploadId) ?: return
        deleteOnServer(pairing, record.key, listOf(uploadId))
    }

    private suspend fun onFileFinished(file: RecordingFile) {
        val token = pairingSettings.data.value.deviceToken
        if (token.isBlank() || queuesAutomatically().not()) return
        resolveStreamId()?.let { streamId ->
            store.update { it.enqueue(streamId, listOf(file), UploadOrigin.AUTO) }
            return
        }
        // Paired by a version that did not store the id, and me/config failed or ran less than 5 s ago. Waited for in its
        // own coroutine, so the next finished files are not held up.
        XLog.i(getLog("onFileFinished", "No stream id yet, waiting: ${file.name}"))
        scope.launch {
            guarded("onFileFinished.wait") {
                val streamId = awaitStreamId(pairingSettings.data, token, STREAM_ID_WAIT)
                when {
                    streamId == null -> XLog.w(
                        this@UploadController.getLog("onFileFinished", "No stream id within $STREAM_ID_WAIT or the pairing changed, not queued: ${file.name}")
                    )

                    queuesAutomatically() -> store.update { it.enqueue(streamId, listOf(file), UploadOrigin.AUTO) }
                }
            }
        }
    }

    /** An automatic mode, and the server has not answered that it does not take uploads. */
    private fun queuesAutomatically(): Boolean =
        appSettings.data.value.recordingUploadMode != UploadMode.MANUAL && serverUnsupportedFlow.value.not()

    private suspend fun enqueueManual(files: List<RecordingFile>) {
        val streamId = pairingSettings.data.value.streamId
        if (streamId.isBlank() || files.isEmpty()) return
        store.update { it.enqueue(streamId, files, UploadOrigin.MANUAL) }
        plan(userRequested = true)
    }

    /**
     * Brings the work in line with the queue. The records are read from the store, not from [records]: an action plans
     * right after its write, before [records] shows it.
     */
    private suspend fun plan(userRequested: Boolean) {
        planMutex.withLock {
            guarded("plan") {
                val required = requiredNetwork(
                    store.current(), appSettings.data.value.recordingUploadMode, streaming.value, pairingSettings.data.value, haltedToken.value
                )
                scheduler.apply(required, userRequested, ready.value, SystemClock.elapsedRealtime(), lastIdleExitAtMs)
            }
        }
    }

    /** Under the plan lock, so a plan's enqueue and a cancel never interleave. */
    private suspend fun cancelWork() {
        planMutex.withLock { scheduler.cancel() }
    }

    /** `NONE` whenever [uploadStreamId] says nothing may be uploaded, the rule the runner exits early on. */
    private fun requiredNetwork(
        records: UploadRecords, mode: UploadMode, isStreaming: Boolean, pairing: PairingSettings.Data, halted: String?
    ): RequiredNetwork {
        val streamId = pairing.uploadStreamId { it == halted } ?: return RequiredNetwork.NONE
        return UploadQueue.requiredNetwork(records.forStream(streamId), mode, isStreaming)
    }

    /**
     * Deletes the server entries [uploadIds] of the cancelled [key] in this app-wide scope, which the cancel's stop of the
     * work does not reach; [UploadEntryDeletion] retries and logs. Without waiting for the answers.
     */
    private fun deleteOnServer(pairing: PairingSettings.Data, key: UploadKey, uploadIds: List<String>) {
        if (pairing.deviceToken.isBlank() || uploadIds.isEmpty()) return
        val service = uploadApi.service(pairing.serverBaseUrl, pairing.deviceToken)
        val deletion = UploadEntryDeletion(
            delete = service::delete,
            keep = { store.current().find(key)?.status == UploadStatus.QUEUED },
            sleep = { delay(it) }
        )
        uploadIds.distinct().forEach { uploadId -> scope.launch { guarded("deleteOnServer") { deletion.run(uploadId) } } }
    }

    private fun launchAction(name: String, block: suspend () -> Unit): Job =
        scope.launch {
            ready.first { it }
            guarded(name) { block() }
        }

    /** Logs anything but cancellation, so a collector keeps running and a background process never crashes. */
    private inline fun guarded(name: String, block: () -> Unit) {
        try {
            block()
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            XLog.w(getLog(name, "Failed: ${cause.message}"), cause)
        }
    }
}
