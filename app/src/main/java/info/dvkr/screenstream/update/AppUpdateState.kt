package info.dvkr.screenstream.update

import androidx.compose.runtime.Immutable
import info.dvkr.screenstream.common.update.AppUpdateInfo
import java.io.File

/**
 * The whole in-app update flow as one state the UI renders and nothing else drives.
 *
 * Linear happy path: [Idle] -> [Checking] -> [Available] -> [Downloading] -> [ReadyToInstall], with
 * [UpToDate] as the other end of a check and [Error] reachable from any step. [Error] keeps the
 * [AppUpdateInfo] it failed on (when there was one) so the UI can offer "try again" without
 * re-checking the server.
 *
 * One shortcut into the middle of that path: a process the install flow killed leaves a verified APK in
 * the cache, so the controller can publish [ReadyToInstall] straight from [Idle] at startup.
 */
@Immutable
internal sealed interface AppUpdateState {

    /** Nothing in flight: no check has run this process, or the user dismissed a result. */
    data object Idle : AppUpdateState

    /** A `GET /api/v1/app` is in flight. */
    data object Checking : AppUpdateState

    /** The server answered and the installed build is the newest one. */
    data object UpToDate : AppUpdateState

    /**
     * The server answered `{"available": false}` — it has no APK configured at all. Deliberately NOT
     * [UpToDate]: "you have the latest version" would be a claim about this build that nobody made.
     */
    data object NotOffered : AppUpdateState

    /** A strictly newer build exists. Nothing has been downloaded yet. */
    data class Available(val info: AppUpdateInfo) : AppUpdateState

    /** [progress] is 0f..1f, or stays 0f until completion when the server sent no size. */
    data class Downloading(val progress: Float, val info: AppUpdateInfo) : AppUpdateState

    /**
     * [file] cleared every authenticity check this app can make, and handing it to the system installer
     * is all that is left.
     *
     * Two ways to get here, and the [info] says which: a download this process performed and verified
     * against the server's sha256 plus the archive's package and signer, or — after the install flow
     * killed the process — a file found in the cache and re-verified from the archive alone
     * (`info.fromCachedArchive`, see [AppUpdateInfo] and
     * [info.dvkr.screenstream.common.update.UpdateCacheReconciler]). Both are installable; only the first
     * one is re-downloadable.
     */
    data class ReadyToInstall(val file: File, val info: AppUpdateInfo) : AppUpdateState

    /**
     * [info] is null only when the check itself failed, i.e. before anything was known.
     *
     * [file] is non-null when a downloaded AND fully verified APK survived the failure — an install the
     * user refused or the system rejected, or an install refused because a stream is live. The UI then
     * offers "install" again instead of a pointless second download of the same tens of megabytes.
     */
    data class Error(
        val reason: AppUpdateError,
        val info: AppUpdateInfo? = null,
        val file: File? = null
    ) : AppUpdateState
}
