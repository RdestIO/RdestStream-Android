package info.dvkr.screenstream.update

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModuleManager
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.update.ApkSignatureMatcher
import info.dvkr.screenstream.common.update.AppUpdateInfo
import info.dvkr.screenstream.common.update.ChangelogSelector
import info.dvkr.screenstream.common.update.UpdateCacheReconciler
import info.dvkr.screenstream.common.update.UpdatePolicy
import info.dvkr.screenstream.localrecording.CaptureLock
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.pairing.pairedServer
import info.dvkr.screenstream.recording.RecordingController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Owns the in-app update flow end to end: check, download, verify, hand to the system installer.
 *
 * App-scoped singleton started once from `ScreenStreamApp.onCreate` (the [RemoteStopController]
 * pattern), because the flow must survive the Activity: a download keeps running while the user leaves
 * the screen, and a `ReadyToInstall` file must still be installable after the trip to the
 * unknown-sources settings screen.
 *
 * Approved product decisions encoded here:
 * - automatic check on app resume, at most once per 24 h ([checkIfDue]), plus a manual [checkNow];
 * - the APK is downloaded in-app and handed to the system installer, never installed silently;
 * - the downloaded file must clear THREE checks before the installer is even offered it: the sha256 the
 *   server advertised, the archive's own `packageName`, and its signing certificate against the
 *   installed app's. The digest alone proves only that the bytes match what that same server described,
 *   so a hostile server (or a cleartext base URL) would otherwise be trusted completely; a file failing
 *   any of the three is deleted and reported for what it is;
 * - checking while streaming is fine (one small GET), DOWNLOADING and INSTALLING while a stream or a local
 *   recording holds the capture are refused — see [canDownload]/[canInstall], which the UI must use to
 *   disable its buttons. A stream that starts mid-download cancels the transfer instead of competing with
 *   it for the uplink; a recording that starts mid-download lets it finish, and the install waits for it.
 *
 * This state is memory-only, and the Android install flow kills the process twice — once when the user
 * grants "install unknown apps" in the system settings screen, and again when the install replaces the
 * app. [start] therefore reconciles `cacheDir/updates` with reality before any network work
 * ([restorePendingInstall]): a verified APK that outlived the process is offered again instead of
 * downloaded a second time, and one the app has since caught up with is deleted instead of living in the
 * cache forever.
 *
 * Never throws into its callers: every entry point either returns Unit after a state transition or
 * launches into [scope] with the failure mapped into [AppUpdateState.Error].
 */
internal class AppUpdateController(
    private val context: Context,
    private val appSettings: AppSettings,
    private val pairingSettings: PairingSettings,
    private val streamingModulesManager: StreamingModuleManager,
    private val recordingController: RecordingController,
    private val appUpdateApi: AppUpdateApi,
) {
    internal companion object {
        /** Cache subdirectory exposed to the FileProvider (see res/xml/file_provider_paths.xml). */
        internal const val UPDATES_DIR_NAME: String = "updates"

        internal const val APK_MIME_TYPE: String = "application/vnd.android.package-archive"

        /**
         * Derived from the RUNTIME package name, never hardcoded: the debug build carries the `.dev`
         * applicationIdSuffix, so a literal authority would be wrong in exactly the build used for
         * testing (and `FileProvider.getUriForFile` would throw).
         */
        internal fun fileProviderAuthority(context: Context): String = "${context.packageName}.fileprovider"

        /**
         * The system package installers, preferred when pinning the install intent to one of them. A
         * device that reports neither still gets the implicit intent, which the system resolves itself.
         */
        private val KNOWN_INSTALLER_PACKAGES = listOf(
            "com.google.android.packageinstaller",
            "com.android.packageinstaller"
        )
    }

    // Main.immediate: state transitions land on the thread Compose collects on, and the network/IO work
    // suspends onto Dispatchers.IO (inside AppUpdateApi, or an explicit withContext here) instead of
    // blocking it — PackageManager queries and file stats included.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    internal val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    private val _changelog = MutableStateFlow<ChangelogState>(ChangelogState.Hidden)

    /** The release-notes dialog. Independent of [state]: opening it never disturbs a check or a download. */
    internal val changelog: StateFlow<ChangelogState> = _changelog.asStateFlow()

    private var changelogJob: Job? = null

    // The network side only: what the mid-download guard watches (runGuardedDownload).
    private val _isStreaming = MutableStateFlow(false)

    private val _captureLock = MutableStateFlow<CaptureLock?>(null)

    /** What blocks a download or an install right now, for the UI to name; null when nothing does. */
    internal val captureLock: StateFlow<CaptureLock?> = _captureLock.asStateFlow()

    /**
     * False while a stream or a local recording holds the capture. The download is a multi-megabyte
     * transfer plus a system install prompt, both of which would disrupt a live stream, and the install
     * that follows kills the process, which leaves a recording's open file unfinished. The UI must gate
     * its download button on this; [download] refuses as well, and is the authority.
     */
    internal val canDownload: StateFlow<Boolean> =
        _captureLock.map { lock -> lock == null }
            .stateIn(scope, SharingStarted.Eagerly, true)

    /**
     * False for the same reasons and from the same source as [canDownload]: installing REPLACES this
     * app, which kills its foreground service, drops a live stream and cuts a recording off mid-file.
     * [install] refuses as well, and is the authority.
     */
    internal val canInstall: StateFlow<Boolean> get() = canDownload

    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    /**
     * The one-shot cache reconcile started by [start]. Every check joins it first: ON_RESUME fires
     * milliseconds after the process starts, and a check that overtook the reconcile would paint
     * `Checking`/`UpToDate` over the very install it was supposed to find.
     */
    private var restoreJob: Job? = null

    /**
     * In-memory mirror of the persisted timestamp. AppSettings' DataStore flow starts at its DEFAULTS
     * and loads asynchronously, so a cold start would report "never checked" for the first moments and
     * an ON_RESUME landing in that window would check again; the larger of the two values is used.
     */
    private var lastCheckAtMs: Long = 0L

    /** Set while the user is in the unknown-sources settings screen, so the resume can finish the install. */
    private var awaitingInstallPermission: Boolean = false
    private var pendingInstallFile: File? = null

    /**
     * The update whose installer we launched, kept until a resume has checked whether the install
     * actually happened. Null means "no install is awaiting its verdict".
     */
    private var launchedInstallFor: AppUpdateInfo? = null

    /**
     * Reconciles the update cache and starts observing the stream and recording state that gates
     * downloads and installs. Idempotent enough to be called once.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun start() {
        XLog.d(getLog("start"))
        // First, and before any network work: a verified APK may have outlived the process that
        // downloaded it, and every check waits for this verdict (see restoreJob).
        if (restoreJob == null) restoreJob = scope.launch { restorePendingInstall() }
        scope.launch {
            combine(
                streamingModulesManager.activeModuleStateFlow.flatMapLatest { module ->
                    if (module == null) flowOf(false to false)
                    else combine(module.isStreaming, module.isCapturing) { streaming, capturing -> streaming to capturing }
                },
                recordingController.state
            ) { (streaming, capturing), recording -> streaming to CaptureLock.of(streaming, capturing, recording) }
                .distinctUntilChanged()
                .collect { (streaming, lock) ->
                    _isStreaming.value = streaming
                    _captureLock.value = lock
                }
        }
    }

    /**
     * The automatic check: runs only when [UpdatePolicy.CHECK_INTERVAL_MS] has elapsed since the last
     * completed attempt. Wired to the app being resumed, so it must stay cheap and silent — an
     * automatic failure shows the user nothing (it keeps an offer a previous check already found,
     * otherwise it returns to [AppUpdateState.Idle]).
     */
    internal fun checkIfDue() {
        val now = System.currentTimeMillis()
        val last = maxOf(lastCheckAtMs, appSettings.data.value.lastUpdateCheckAt)
        if (UpdatePolicy.isCheckDue(lastCheckAtMs = last, nowMs = now).not()) return
        check(manual = false)
    }

    /** The manual "check now": ignores the 24 h interval and surfaces failures as [AppUpdateState.Error]. */
    internal fun checkNow() {
        check(manual = true)
    }

    /**
     * Opens the release-notes dialog and fetches what changed since the INSTALLED version - not since
     * the offered one, and not just the newest entry: a device that skipped three releases is told
     * about all three.
     *
     * Failures land in [ChangelogState.Failed] and never touch [state]: not seeing the notes must not
     * cost the user the update offer they were looking at.
     */
    internal fun showChangelog() {
        if (changelogJob?.isActive == true) return
        _changelog.value = ChangelogState.Loading
        changelogJob = scope.launch {
            // The paired server only, like the check itself: no server is built in.
            val baseUrl = pairingSettings.data.value.pairedServer() ?: run {
                _changelog.value = ChangelogState.Failed(AppUpdateError.NotAvailable())
                return@launch
            }
            try {
                val entries = appUpdateApi.getChangelog(baseUrl)
                val installedCode = installedVersionCode().coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                val since = ChangelogSelector.since(installedVersionCode = installedCode, entries = entries)
                XLog.d(getLog("showChangelog", "${entries.size} published, ${since.size} newer than $installedCode"))
                _changelog.value = ChangelogState.Loaded(since)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: AppUpdateError) {
                XLog.i(getLog("showChangelog", "Failed: ${cause.message}"))
                _changelog.value = ChangelogState.Failed(cause)
            }
        }
    }

    /** Closes the dialog and abandons a fetch still in flight. */
    internal fun hideChangelog() {
        changelogJob?.cancel()
        changelogJob = null
        _changelog.value = ChangelogState.Hidden
    }

    /**
     * Downloads the offered APK into the app cache and verifies it. Refused while a stream or a recording
     * holds the capture, and when the server advertised no usable sha256 (nothing to verify against).
     * No-op unless the state carries an [AppUpdateInfo] (so it doubles as "retry" from
     * [AppUpdateState.Error]), and a no-op in the two states that already hold the result of a download.
     */
    internal fun download() {
        if (downloadJob?.isActive == true) return
        // Downloading: already running. ReadyToInstall: a verified file is waiting, and starting over
        // would clear the cache directory out from under it for no gain.
        when (_state.value) {
            is AppUpdateState.Downloading, is AppUpdateState.ReadyToInstall -> return
            else -> Unit
        }
        val info = _state.value.updateInfo() ?: return

        _captureLock.value?.let { lock ->
            XLog.i(getLog("download", "Refused: $lock"))
            _state.value = AppUpdateState.Error(lock.refusal(), info)
            return
        }
        // A restored offer was rebuilt from the cached archive after the install flow killed the process,
        // so no server ever advertised a digest for it and a download of "this offer" would have nothing
        // to verify against. Re-reading the offer is what makes one downloadable, so that is what this
        // becomes - the server answer is what carries the size and sha256 the transfer needs.
        if (info.fromCachedArchive) {
            XLog.i(getLog("download", "Restored offer carries no server digest; re-checking first"))
            checkThenDownload()
            return
        }
        if (info.hasChecksum.not()) {
            XLog.w(getLog("download", "Refused: server advertised no usable sha256"))
            _state.value = AppUpdateState.Error(AppUpdateError.ChecksumMissing(), info)
            return
        }

        // A job that was just cancelled is no longer active but may still be inside its NonCancellable
        // cleanup, and that cleanup DELETES the destination file - which this download is about to
        // create under the same name. Joining it first is what keeps cancel-then-retry from having the
        // old job delete the new file.
        val previous = downloadJob
        downloadJob = scope.launch {
            previous?.join()
            runGuardedDownload(info)
        }
    }

    /**
     * "Try again" for the failures that a STALE offer produces: a size or checksum mismatch means the
     * bytes behind the download URL no longer match the `size_bytes`/`sha256` of the offer we are
     * holding (the operator replaced the APK), so downloading that same offer again aborts in exactly
     * the same way, every time. The offer is therefore re-read first and only the fresh one is
     * downloaded.
     *
     * A check that comes back with anything other than a newer build downloads nothing: its own state -
     * up to date, nothing offered, or the reason the check failed - is the answer the user needs.
     */
    internal fun checkThenDownload() {
        scope.launch {
            // Manual: the user pressed a button, so a failing check must say so rather than stay silent.
            check(manual = true)?.join()
            if (_state.value is AppUpdateState.Available) download()
            else XLog.i(getLog("checkThenDownload", "No fresh offer to download: ${_state.value}"))
        }
    }

    /**
     * Aborts a running download, deletes the partial file and returns to the offer. No-op otherwise.
     *
     * Both halves happen SYNCHRONOUSLY, in this order: the state leaves [AppUpdateState.Downloading]
     * and only then is the job cancelled. [download] refuses while the state still says `Downloading`,
     * so restoring it later - after awaiting the cancelled job's cleanup - left a window in which a tap
     * on the retry button did nothing at all. The cleanup needs no wait here: it deletes the file the
     * cancelled transfer was writing, and [download] joins the previous job before it creates the file
     * under that same name.
     */
    internal fun cancelDownload() {
        val job = downloadJob ?: return
        if (job.isActive.not()) return
        XLog.i(getLog("cancelDownload"))
        // `update` so a transfer that just won the race keeps its ReadyToInstall instead of being
        // dropped back to the offer. runDownload's CancellationException path deletes the partial file
        // and rethrows without painting a state of its own, so nothing overwrites this afterwards.
        _state.update { current ->
            if (current is AppUpdateState.Downloading) AppUpdateState.Available(current.info) else current
        }
        job.cancel()
    }

    /**
     * Hands the verified APK to the system package installer.
     *
     * Refused while a stream or a recording holds the capture: installing replaces this app, which kills
     * its foreground service, drops the stream and leaves the recording's open file unfinished. On API >= 26
     * an app may only install packages when the user granted it "install unknown apps"; when that is
     * missing we send them to the per-package settings screen instead and remember the file, so
     * [onAppResumed] can finish the job when they come back. [launchingContext]
     * should be the Activity so the prompts stack on top of the app; the app context works too
     * (FLAG_ACTIVITY_NEW_TASK is added for it).
     */
    internal fun install(launchingContext: Context = context) {
        scope.launch { runInstall(launchingContext) }
    }

    /**
     * Wired to the Activity's ON_RESUME. Does the three things a resume owes the update flow: finish an
     * install that was waiting on the unknown-sources consent, decide the fate of an install we already
     * launched, and run the automatic 24 h check.
     */
    internal fun onAppResumed(launchingContext: Context) {
        scope.launch {
            if (awaitingInstallPermission) {
                awaitingInstallPermission = false
                val file = pendingInstallFile
                if (file != null && canInstallPackages()) {
                    XLog.i(getLog("onAppResumed", "Consent granted; resuming install"))
                    // Through runInstall and its capture check: a stream or a recording may have started
                    // while the user was in the settings screen.
                    runInstall(launchingContext)
                    return@launch
                }
                // Not granted: the state is still ReadyToInstall, so the user can press Install again.
                XLog.i(getLog("onAppResumed", "Consent not granted; install stays pending"))
            }

            val offered = launchedInstallFor
            if (offered != null) {
                launchedInstallFor = null
                confirmInstallOutcome(offered)
            }

            checkIfDue()
        }
    }

    private suspend fun runInstall(launchingContext: Context) {
        val file = _state.value.verifiedFile() ?: pendingInstallFile ?: return
        val info = _state.value.updateInfo()

        // The UI disables its Install button while the capture is held (canInstall); this is the
        // authority, and the reason is the same one the download uses.
        _captureLock.value?.let { lock ->
            XLog.i(getLog("install", "Refused: $lock"))
            _state.value = AppUpdateState.Error(lock.refusal(), info, file)
            return
        }

        if (withContext(Dispatchers.IO) { file.exists() }.not()) {
            XLog.w(getLog("install", "File is gone: ${file.absolutePath}"))
            _state.value = AppUpdateState.Error(AppUpdateError.Storage(FileNotFoundException(file.absolutePath)), info)
            pendingInstallFile = null
            return
        }

        if (canInstallPackages().not()) {
            XLog.i(getLog("install", "Requesting REQUEST_INSTALL_PACKAGES consent"))
            pendingInstallFile = file
            awaitingInstallPermission = true
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())
            if (launchingContext !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                launchingContext.startActivity(intent)
            } catch (cause: ActivityNotFoundException) {
                awaitingInstallPermission = false
                XLog.w(getLog("install", "No unknown-sources settings screen: ${cause.message}"), cause)
                _state.value = AppUpdateState.Error(AppUpdateError.NoInstaller(cause), info, file)
            }
            return
        }

        launchInstaller(launchingContext, file, info)
    }

    /**
     * The verdict on an install we launched, read once the user is back in the app.
     *
     * An install the system refuses (a different signing key, a corrupt archive, "app not installed")
     * is otherwise completely invisible: the installer closes, our state is still ReadyToInstall and the
     * flow sits there forever. So the installed version is re-read and compared with what we offered:
     * matching means it worked (the process usually dies on a successful self-update, so this branch is
     * the lucky case, not the normal one) and the file is no longer needed; unchanged means it did not
     * happen, and the verified file is KEPT so one press retries the install.
     */
    private suspend fun confirmInstallOutcome(offered: AppUpdateInfo) {
        val installedCode = installedVersionCode()
        val installedName = installedVersionName()
        val installed = when {
            offered.versionCode > 0 && installedCode > 0L -> installedCode >= offered.versionCode.toLong()
            offered.version.isNotBlank() -> installedName == offered.version
            else -> false
        }
        val file = pendingInstallFile
        XLog.i(
            getLog(
                "confirmInstallOutcome",
                "installed=$installedName($installedCode) offered=${offered.version}(${offered.versionCode}) applied=$installed"
            )
        )
        if (installed) {
            pendingInstallFile = null
            if (file != null) deleteQuietly(file)
            _state.value = AppUpdateState.UpToDate
        } else {
            _state.value = AppUpdateState.Error(AppUpdateError.InstallNotCompleted(), offered, file)
        }
    }

    /** The running or newly started check, or null when this call decided not to check at all. */
    private fun check(manual: Boolean): Job? {
        checkJob?.let { running -> if (running.isActive) return running }
        if (checkAllowed(manual).not()) return null
        return scope.launch { runCheck(manual) }.also { started -> checkJob = started }
    }

    /**
     * False when the current state is worth more than a fresh check's answer.
     *
     * Evaluated twice — once before launching, and again inside [runCheck] once the cache reconcile has
     * finished — because the state it judges can be published in between: the reconcile restores a
     * pending install, and it may well lose the race against the ON_RESUME that starts the first check.
     */
    private fun checkAllowed(manual: Boolean): Boolean {
        // A download in flight (or a verified file waiting to be installed) is the more advanced state;
        // a check would only throw it away.
        when (val current = _state.value) {
            is AppUpdateState.Downloading, is AppUpdateState.ReadyToInstall -> return false
            // An Error that carries a verified file is a pending install the user still has to act on -
            // "installation was not completed", or an install refused because a stream is live. An
            // AUTOMATIC check must not erase it: onAppResumed publishes exactly that state and then runs
            // checkIfDue(), which would otherwise wipe the only thing telling the user to press Install
            // again (and the file would sit in the cache unmentioned). A manual check is the user asking
            // for something else, and is allowed to replace it.
            is AppUpdateState.Error -> {
                val pendingInstall = current.file
                if (manual.not() && pendingInstall != null) {
                    XLog.i(getLog("checkAllowed", "Skipped: an install is still pending for ${pendingInstall.name}"))
                    return false
                }
            }

            else -> Unit
        }
        return true
    }

    private suspend fun runCheck(manual: Boolean) {
        // The cache reconcile owns the state until it has spoken: it runs before any network work, and a
        // ReadyToInstall it restores must win over the check that started in the same instant.
        restoreJob?.join()
        if (checkAllowed(manual).not()) return
        // No server is built in: unpaired, there is no server to ask, and the 24 h interval does not
        // start, so the first resume after pairing checks.
        val baseUrl = pairingSettings.data.value.pairedServer() ?: return

        // Remembered so a failed check does not throw away an update the previous one already found:
        // a 24 h automatic check that happens to land on a dead network must not silently remove the
        // user's "update available" notice.
        val previous = _state.value
        _state.value = AppUpdateState.Checking
        try {
            val info = appUpdateApi.getAppUpdate(baseUrl)
            val installedCode = installedVersionCode()
            val installedName = installedVersionName()
            val newer = info.available && UpdatePolicy.isNewer(
                installedCode = installedCode,
                installedName = installedName,
                availableCode = info.versionCode,
                availableName = info.version
            )
            XLog.i(
                getLog(
                    "runCheck",
                    "installed=$installedName($installedCode) offered=${info.version}(${info.versionCode}) available=${info.available} newer=$newer"
                )
            )
            // `available: false` is NOT "you have the latest version": the server has no APK at all and
            // said nothing about this build, so it is reported as the server limitation it is.
            _state.value = when {
                newer -> AppUpdateState.Available(info)
                info.available.not() -> AppUpdateState.NotOffered
                else -> AppUpdateState.UpToDate
            }
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            val error = cause as? AppUpdateError ?: AppUpdateError.Network(cause)
            XLog.i(getLog("runCheck", "Failed (manual=$manual): ${error.message}"))
            // An automatic check is invisible by design: the user did not ask, so it must not paint an
            // error over the screen. A manual one always reports, keeping any info it already had so the
            // UI can still offer the download.
            _state.value = when {
                manual -> AppUpdateState.Error(error, previous.updateInfo(), previous.verifiedFile())
                previous is AppUpdateState.Available -> previous
                else -> AppUpdateState.Idle
            }
        } finally {
            // Recorded for success AND failure: the interval means "at most one automatic check per
            // 24 h", so a server that is down cannot turn every resume into a request.
            markChecked()
        }
    }

    /**
     * [runDownload] plus the guard that makes the streaming rule hold for the WHOLE transfer, not only
     * its first instant: a stream started mid-download would otherwise keep competing with it for the
     * uplink for tens of megabytes. The transfer is cancelled (which deletes the partial file) and the
     * state says why, so one press retries once the stream is over.
     */
    private suspend fun runGuardedDownload(info: AppUpdateInfo): Unit = coroutineScope {
        val transfer = launch { runDownload(info) }
        val guard = launch {
            _isStreaming.first { streaming -> streaming }
            if (transfer.isCompleted) return@launch
            XLog.i(getLog("runGuardedDownload", "A stream started mid-download: cancelling the transfer"))
            // Published BEFORE the cancellation is awaited, because the parent stops guarding the moment
            // the transfer ends - a state written after that could be lost. `update` so a transfer that
            // just won the race keeps its ReadyToInstall instead of being reported as stopped.
            _state.update { current ->
                if (current is AppUpdateState.Downloading) {
                    AppUpdateState.Error(AppUpdateError.StreamingStarted(), info)
                } else {
                    current
                }
            }
            // Awaited, so "cancelled" also means the partial file has been deleted.
            transfer.cancelAndJoin()
        }
        transfer.join()
        guard.cancel()
    }

    private suspend fun runDownload(info: AppUpdateInfo) {
        // Unpaired since the offer was found: the APK is fetched from the paired server only.
        val baseUrl = pairingSettings.data.value.pairedServer() ?: run {
            _state.value = AppUpdateState.Error(AppUpdateError.NotAvailable(), info)
            return
        }
        _state.value = AppUpdateState.Downloading(progress = 0f, info = info)

        val file = try {
            withContext(Dispatchers.IO) { prepareDownloadFile(info) }
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            XLog.w(getLog("runDownload", "Cache dir unusable: ${cause.message}"), cause)
            _state.value = AppUpdateState.Error(AppUpdateError.Storage(cause), info)
            return
        }

        try {
            val digest = appUpdateApi.downloadApk(
                baseUrl = baseUrl,
                destination = file,
                expectedSizeBytes = info.sizeBytes
            ) { progress ->
                // Only overwrite our own Downloading state: a dismiss(), a new check or the streaming
                // guard must not be undone by a late progress callback arriving from the IO thread.
                _state.update { current ->
                    if (current is AppUpdateState.Downloading) {
                        AppUpdateState.Downloading(progress = progress, info = info)
                    } else {
                        current
                    }
                }
            }

            if (digest.equals(info.sha256, ignoreCase = true).not()) {
                deleteQuietly(file)
                XLog.w(getLog("runDownload", "Checksum mismatch: expected=${info.sha256} actual=$digest"))
                _state.value = AppUpdateState.Error(AppUpdateError.ChecksumMismatch(info.sha256, digest), info)
                return
            }

            // The digest only says "these are the bytes that server advertised". Who built them is a
            // separate question, and the one that decides whether this file may reach the installer.
            val rejection = withContext(Dispatchers.IO) { verifyApkAuthenticity(file) }
            if (rejection != null) {
                deleteQuietly(file)
                XLog.w(getLog("runDownload", "Rejected: ${rejection.message}"))
                _state.value = AppUpdateState.Error(rejection, info)
                return
            }

            XLog.i(getLog("runDownload", "Downloaded and verified ${file.length()} bytes"))
            pendingInstallFile = file
            _state.value = AppUpdateState.ReadyToInstall(file = file, info = info)
        } catch (cause: CancellationException) {
            deleteQuietly(file)
            throw cause
        } catch (cause: Throwable) {
            deleteQuietly(file)
            val error = cause as? AppUpdateError ?: AppUpdateError.Network(cause)
            XLog.w(getLog("runDownload", "Failed: ${error.message}"), error)
            _state.value = AppUpdateState.Error(error, info)
        }
    }

    /**
     * Brings `cacheDir/updates` and the in-memory state back in sync at startup, and is why a killed
     * process no longer costs the user a second 38 MB download or leaves an installed APK behind.
     *
     * Every file in the directory is re-attributed from the archive itself — the same PackageManager and
     * signature path [verifyApkAuthenticity] uses, because nothing about a file that outlived the process
     * may be taken on trust — and [UpdateCacheReconciler] decides which single one (if any) is still a
     * pending install and which are garbage. A restored offer is published as a normal
     * [AppUpdateState.ReadyToInstall], so Install, "Later" and the streaming guard all behave exactly as
     * they do for a file this process downloaded itself.
     *
     * Publishes only over [AppUpdateState.Idle]: anything else means something newer already happened
     * (the user pressed "check now" before this finished), and that is the more relevant answer.
     *
     * Never throws, never blocks the main thread: all of the disk and PackageManager work happens inside
     * one [Dispatchers.IO] block wrapped in `runCatching`.
     */
    private suspend fun restorePendingInstall() {
        val installedCode = installedVersionCode()
        val installedName = installedVersionName()
        val restored = withContext(Dispatchers.IO) {
            runCatching { reconcileUpdatesCache(installedCode, installedName) }
                .onFailure { cause -> XLog.w(getLog("restorePendingInstall", "Failed: ${cause.message}"), cause) }
                .getOrNull()
        } ?: return

        if (_state.value !is AppUpdateState.Idle) {
            XLog.i(getLog("restorePendingInstall", "Dropped: the state already moved to ${_state.value}"))
            return
        }
        XLog.i(getLog("restorePendingInstall", "Restored a pending install: ${restored.file.name} (${restored.info.version})"))
        pendingInstallFile = restored.file
        _state.value = restored
    }

    /**
     * The IO half of [restorePendingInstall]: describes every cached file, applies the reconcile plan by
     * deleting what it rejects, and returns the state to publish for the survivor.
     *
     * The returned offer is built from the ARCHIVE, with [AppUpdateInfo.fromCachedArchive] set and no
     * sha256 — the digest belonged to a server advertisement this process never saw, and inventing one
     * would be a lie. What makes the file safe to install is the package name and signer, both re-checked
     * here.
     */
    private fun reconcileUpdatesCache(installedCode: Long, installedName: String): AppUpdateState.ReadyToInstall? {
        val dir = File(context.cacheDir, UPDATES_DIR_NAME)
        val files = dir.listFiles()?.takeIf { it.isNotEmpty() } ?: return null

        val installedSigners = runCatching {
            signedPackageInfo().signerCertificates(PackageSigners.Source.INSTALLED)
        }.getOrDefault(emptyList())
        val plan = UpdateCacheReconciler.reconcile(
            installedPackageName = context.packageName,
            installedVersionCode = installedCode,
            installedVersionName = installedName,
            archives = files.map { file -> describeArchive(file, installedSigners) }
        )

        plan.discard.forEach { discarded ->
            val file = File(discarded.archive.path)
            XLog.i(getLog("reconcileUpdatesCache", "Deleting ${file.name}: ${discarded.reason}"))
            runCatching { file.delete() }
        }

        val archive = plan.restore ?: return null
        return AppUpdateState.ReadyToInstall(
            file = File(archive.path),
            info = AppUpdateInfo(
                available = true,
                version = archive.versionName,
                versionCode = archive.versionCode,
                sizeBytes = archive.sizeBytes,
                sha256 = "",
                fromCachedArchive = true
            )
        )
    }

    /**
     * One cached file as the package manager sees it. Everything unreadable becomes a null package name
     * (which the reconcile deletes): a directory, a partial download, a file that is not an APK at all.
     */
    private fun describeArchive(file: File, installedSigners: List<ByteArray>): UpdateCacheReconciler.CachedArchive {
        val archive = if (file.isFile) runCatching { packageArchiveInfo(file) }.getOrNull() else null
        val signers = archive?.signerCertificates(PackageSigners.Source.ARCHIVE) ?: emptyList()
        return UpdateCacheReconciler.CachedArchive(
            path = file.absolutePath,
            packageName = archive?.packageName,
            // The feature speaks Int version codes end to end (the server's `version_code` does), and the
            // long half of a versionCodeMajor has never been used by this app.
            versionCode = archive?.let { info ->
                PackageInfoCompat.getLongVersionCode(info).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            } ?: 0,
            versionName = archive?.versionName.orEmpty(),
            sizeBytes = runCatching { file.length() }.getOrDefault(0L),
            signedByInstalledSigner = ApkSignatureMatcher.sameSigners(signers, installedSigners)
        )
    }

    /**
     * Is this file an update of THIS app, built by the same author? Null when it is; the error to report
     * when it is not.
     *
     * Two questions, both answered from the archive itself rather than from anything the server said:
     * - `packageName` must be the running package, or the "update" is a different app entirely;
     * - the current signing certificates must be those of the installed app. That is the check a hostile
     *   server cannot pass: it can serve any bytes it likes together with a matching sha256, but not a
     *   signature made with a key it does not have. (It is also the check Android itself would apply at
     *   install time — doing it here is what turns a silent "App not installed" into an honest reason.)
     *
     * Anything unreadable — a file PackageManager will not parse, an archive with no signer, or an
     * installed app whose own signers cannot be read — is refused too: "cannot tell" must never mean
     * "install it".
     */
    private fun verifyApkAuthenticity(file: File): AppUpdateError? {
        val archive = runCatching { packageArchiveInfo(file) }.getOrNull()
            ?: return AppUpdateError.ApkUnverifiable("not a readable package archive")

        val archivePackage = archive.packageName
        if (archivePackage != context.packageName) {
            return AppUpdateError.ApkPackageMismatch(context.packageName, archivePackage.orEmpty())
        }

        val downloadedSigners = archive.signerCertificates(PackageSigners.Source.ARCHIVE)
        if (downloadedSigners.isEmpty()) return AppUpdateError.ApkUnverifiable("archive carries no signature")

        val installedSigners = runCatching {
            signedPackageInfo().signerCertificates(PackageSigners.Source.INSTALLED)
        }.getOrDefault(emptyList())
        if (installedSigners.isEmpty()) return AppUpdateError.ApkUnverifiable("installed signers unreadable")

        if (ApkSignatureMatcher.sameSigners(downloadedSigners, installedSigners).not()) {
            XLog.w(
                getLog(
                    "verifyApkAuthenticity",
                    "Signer mismatch: downloaded=${ApkSignatureMatcher.certificateDigests(downloadedSigners)} " +
                            "installed=${ApkSignatureMatcher.certificateDigests(installedSigners)}"
                )
            )
            return AppUpdateError.ApkSignatureMismatch()
        }
        return null
    }

    /** Parses the downloaded file, asking for the signing certificates the API level can give us. */
    private fun packageArchiveInfo(file: File): PackageInfo? {
        val packageManager = context.packageManager
        val flags = PackageSigners.flags(Build.VERSION.SDK_INT, PackageSigners.Source.ARCHIVE)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(file.absolutePath, flags)
        }
    }

    /** The installed app's own PackageInfo, with its signing certificates. */
    private fun signedPackageInfo(): PackageInfo =
        packageInfo(PackageSigners.flags(Build.VERSION.SDK_INT, PackageSigners.Source.INSTALLED))

    /** See [PackageSigners.certificates]. */
    private fun PackageInfo.signerCertificates(source: PackageSigners.Source): List<ByteArray> =
        PackageSigners.certificates(this, Build.VERSION.SDK_INT, source)

    /**
     * Creates the cache/updates directory and drops everything already in it: a previous partial or
     * superseded APK is tens of megabytes of the user's storage, and the cache is the one place we are
     * free to clear. Only ever called at the START of a download, never while a file is pending install.
     *
     * Also the cheapest possible failure: when the advertised size does not fit in what is left of the
     * cache partition, the user is told so now instead of after a long transfer dies mid-write. The
     * check is advisory — another app can consume the space while we download — so the write path still
     * maps its own failures to [AppUpdateError.Storage].
     */
    private fun prepareDownloadFile(info: AppUpdateInfo): File {
        val dir = File(context.cacheDir, UPDATES_DIR_NAME)
        if (dir.isDirectory.not() && dir.mkdirs().not() && dir.isDirectory.not()) {
            throw FileNotFoundException("Cannot create ${dir.absolutePath}")
        }
        dir.listFiles()?.forEach { stale -> stale.delete() }

        val usable = dir.usableSpace
        if (info.sizeBytes > 0L && usable > 0L && usable < info.sizeBytes) {
            throw IOException("Not enough free space: need ${info.sizeBytes} bytes, $usable available")
        }
        return File(dir, apkFileName(info.version))
    }

    /**
     * The version string is server-controlled, so it is reduced to a safe ASCII subset before it
     * becomes part of a path: a value like "../../databases/x" must not be able to escape the cache
     * directory (and would also fall outside the FileProvider's declared path).
     */
    private fun apkFileName(version: String): String {
        val safe = version
            .filter { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' || it == '.' || it == '-' || it == '_' }
            .take(32)
            .ifBlank { "latest" }
        return "rdeststream-$safe.apk"
    }

    /**
     * True when this app may hand a package to the installer: always below API 26, and from 26 on only
     * with the user's per-app "install unknown apps" grant. runCatching because this must never throw
     * into the UI — a device that refuses to answer is treated as "not granted", which sends the user
     * to the settings screen rather than silently doing nothing.
     */
    private suspend fun canInstallPackages(): Boolean = withContext(Dispatchers.IO) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    }

    private suspend fun launchInstaller(launchingContext: Context, file: File, info: AppUpdateInfo?) {
        try {
            // The whole intent is prepared on IO, and only startActivity runs on the main thread:
            // FileProvider.getUriForFile resolves the provider and PARSES its paths XML on the first
            // call, and resolveSystemInstaller queries PackageManager - both hit the disk.
            val intent = withContext(Dispatchers.IO) {
                val uri = FileProvider.getUriForFile(context, fileProviderAuthority(context), file)
                val prepared = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, APK_MIME_TYPE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                // A non-Activity context has no task to stack the installer on.
                if (launchingContext !is Activity) prepared.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // Pin the APK to the SYSTEM package installer when the device names one, rather than
                // leaving a bare implicit ACTION_VIEW that any installed app could claim (and be handed
                // a read grant on our file). The manifest's <queries> is what makes those handlers
                // visible at all on API 30+; when nothing resolves the implicit intent is still correct,
                // and the system resolves it itself.
                val installerPackage = resolveSystemInstaller(prepared)
                if (installerPackage != null) prepared.setPackage(installerPackage)
                else XLog.i(getLog("launchInstaller", "No system installer resolved; using the implicit intent"))
                prepared
            }

            pendingInstallFile = file
            launchedInstallFor = info
            launchingContext.startActivity(intent)
            XLog.i(getLog("launchInstaller", "Installer launched for ${file.name} (package=${intent.`package`})"))
        } catch (cause: ActivityNotFoundException) {
            launchedInstallFor = null
            XLog.w(getLog("launchInstaller", "No package installer: ${cause.message}"), cause)
            _state.value = AppUpdateState.Error(AppUpdateError.NoInstaller(cause), info, file)
        } catch (cause: Throwable) {
            // IllegalArgumentException from FileProvider (path not declared), SecurityException, ...
            launchedInstallFor = null
            XLog.e(getLog("launchInstaller", "Failed: ${cause.message}"), cause)
            _state.value = AppUpdateState.Error(AppUpdateError.Storage(cause), info, file)
        }
    }

    /**
     * The package name of a SYSTEM activity that handles the install intent, or null when the device
     * names none unambiguously (then the implicit intent is used). A known installer wins; otherwise a
     * single system handler is taken, and several are left to the system's own chooser rather than
     * guessing.
     */
    private fun resolveSystemInstaller(intent: Intent): String? = runCatching {
        val packageManager = context.packageManager
        val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        val systemHandlers = matches.filter { resolveInfo ->
            val applicationInfo = resolveInfo.activityInfo?.applicationInfo ?: return@filter false
            val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
            (applicationInfo.flags and systemFlags) != 0
        }
        systemHandlers.firstOrNull { it.activityInfo.packageName in KNOWN_INSTALLER_PACKAGES }?.activityInfo?.packageName
            ?: systemHandlers.singleOrNull()?.activityInfo?.packageName
    }.getOrNull()

    private suspend fun markChecked() {
        val now = System.currentTimeMillis()
        lastCheckAtMs = now
        withContext(NonCancellable) {
            runCatching { appSettings.updateData { copy(lastUpdateCheckAt = now) } }
                .onFailure { XLog.w(getLog("markChecked", "Failed: ${it.message}"), it) }
        }
    }

    private suspend fun deleteQuietly(file: File) {
        withContext(NonCancellable + Dispatchers.IO) { runCatching { file.delete() } }
    }

    /** Installed version code: `longVersionCode` on API 28+, `versionCode` below. 0 when unknown. */
    private suspend fun installedVersionCode(): Long = withContext(Dispatchers.IO) {
        runCatching { PackageInfoCompat.getLongVersionCode(packageInfo()) }.getOrDefault(0L)
    }

    private suspend fun installedVersionName(): String = withContext(Dispatchers.IO) {
        runCatching { packageInfo().versionName.orEmpty() }.getOrDefault("")
    }

    private fun packageInfo(flags: Int = 0): PackageInfo {
        val packageManager = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(context.packageName, flags)
        }
    }

    private fun CaptureLock.refusal(): AppUpdateError =
        if (this == CaptureLock.STREAM) AppUpdateError.StreamingActive() else AppUpdateError.RecordingActive(this)

    private fun AppUpdateState.updateInfo(): AppUpdateInfo? = when (this) {
        is AppUpdateState.Available -> info
        is AppUpdateState.Downloading -> info
        is AppUpdateState.ReadyToInstall -> info
        is AppUpdateState.Error -> info
        AppUpdateState.Checking, AppUpdateState.Idle, AppUpdateState.NotOffered, AppUpdateState.UpToDate -> null
    }

    /** The downloaded and fully verified APK this state is carrying, if any. */
    private fun AppUpdateState.verifiedFile(): File? = when (this) {
        is AppUpdateState.ReadyToInstall -> file
        is AppUpdateState.Error -> file
        else -> null
    }
}
