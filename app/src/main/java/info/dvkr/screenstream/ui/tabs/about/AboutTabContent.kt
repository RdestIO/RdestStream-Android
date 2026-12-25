package info.dvkr.screenstream.ui.tabs.about

import android.text.format.Formatter
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.getVersionName
import info.dvkr.screenstream.common.openStringUrl
import info.dvkr.screenstream.common.update.AppUpdateInfo
import info.dvkr.screenstream.localrecording.CaptureLock
import info.dvkr.screenstream.localrecording.updateBlockedRes
import info.dvkr.screenstream.network.unexpectedAnswerText
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.pairing.pairedServer
import info.dvkr.screenstream.update.AppUpdateController
import info.dvkr.screenstream.update.AppUpdateError
import info.dvkr.screenstream.update.AppUpdateState
import org.koin.compose.koinInject
import kotlin.math.roundToInt

@Composable
public fun AboutTabContent(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Brand mark: same artwork as the app icon.
        Image(
            painter = painterResource(R.drawable.rdest_logo),
            contentDescription = null,
            modifier = Modifier
                .padding(top = 32.dp)
                .size(120.dp)
                .clip(RoundedCornerShape(24.dp))
        )

        Text(
            text = stringResource(id = R.string.app_name),
            modifier = Modifier.padding(top = 16.dp),
            maxLines = 1,
            style = MaterialTheme.typography.headlineSmall
        )

        val context = LocalContext.current
        Text(
            text = stringResource(id = R.string.app_tab_about_app_version, context.getVersionName()),
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.titleMedium
        )

        // Updates come from the paired server; unpaired, there is none to ask.
        val pairingSettings: PairingSettings = koinInject()
        val pairing = pairingSettings.data.collectAsStateWithLifecycle()
        if (pairing.value.pairedServer() != null) {
            AppUpdateContent(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .widthIn(max = 480.dp)
                    .fillMaxWidth()
            )
        }

        TextButton(onClick = { context.openStringUrl("https://rdest.io") }) {
            Text(text = stringResource(id = R.string.app_tab_about_website), maxLines = 1)
        }

        var showLicences by rememberSaveable { mutableStateOf(false) }
        TextButton(onClick = { showLicences = true }) {
            Text(text = stringResource(id = R.string.app_licences_title))
        }
        if (showLicences) OpenSourceLicencesDialog(onDismiss = { showLicences = false })
    }
}

/**
 * The in-app update surface, directly under the installed version it is about.
 *
 * Pure rendering of [AppUpdateController.state] plus the user actions (check, download, re-check and
 * download, cancel, install, dismiss) - the controller owns the flow, runs the automatic 24 h check on
 * its own and is the authority on whether a download may start, so nothing here decides anything. The
 * only judgement made here is which of those actions a given failure is offered (see [retryAction]).
 */
@Composable
private fun AppUpdateContent(
    modifier: Modifier = Modifier,
    appUpdateController: AppUpdateController = koinInject()
) {
    val updateState = appUpdateController.state.collectAsStateWithLifecycle()
    val canDownload = appUpdateController.canDownload.collectAsStateWithLifecycle()
    // Same condition, different reason: installing replaces the app, which kills the foreground
    // service, drops a live stream and cuts a recording off mid-file. The controller refuses either way.
    val canInstall = appUpdateController.canInstall.collectAsStateWithLifecycle()
    val captureLock = appUpdateController.captureLock.collectAsStateWithLifecycle()

    // The install prompt (and the unknown-sources detour) must stack on top of this Activity,
    // so the Activity is what the controller gets - never the application context.
    val activity = LocalActivity.current
    val context = LocalContext.current
    val launchingContext = activity ?: context

    val changelogState = appUpdateController.changelog.collectAsStateWithLifecycle()
    ChangelogDialog(state = changelogState.value, onDismiss = appUpdateController::hideChangelog)

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        when (val state = updateState.value) {
            AppUpdateState.Idle -> CheckNowButton(onClick = appUpdateController::checkNow)

            AppUpdateState.Checking -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(
                    text = stringResource(id = R.string.app_update_checking),
                    modifier = Modifier.padding(start = 12.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            AppUpdateState.UpToDate -> {
                Text(
                    text = stringResource(id = R.string.app_update_up_to_date),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
                CheckNowButton(onClick = appUpdateController::checkNow)
            }

            // The server has no APK configured at all, so it said nothing about this build: claiming
            // "you have the latest version" would be putting words in its mouth.
            AppUpdateState.NotOffered -> {
                Text(
                    text = stringResource(id = R.string.app_update_error_not_available),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
                CheckNowButton(onClick = appUpdateController::checkNow)
            }

            is AppUpdateState.Available -> {
                UpdateOffer(info = state.info)
                DownloadButton(
                    textRes = R.string.app_update_download,
                    enabled = canDownload.value,
                    onClick = appUpdateController::download,
                    modifier = Modifier.padding(top = 12.dp)
                )
                if (canDownload.value.not()) CaptureLockHint(captureLock.value)
                ChangelogButton(onClick = appUpdateController::showChangelog)
            }

            is AppUpdateState.Downloading -> {
                val progress = state.progress.coerceIn(0F, 1F)
                // No size_bytes from the server means no progress to report: an indeterminate bar is
                // honest, a determinate one frozen at 0% for the whole transfer looks broken.
                val determinate = state.info.sizeBytes > 0L
                Text(
                    text = if (determinate) stringResource(id = R.string.app_update_downloading, (progress * 100).roundToInt())
                    else stringResource(id = R.string.app_update_downloading_indeterminate),
                    style = MaterialTheme.typography.bodyMedium
                )
                if (determinate) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .fillMaxWidth()
                    )
                }
                TextButton(onClick = appUpdateController::cancelDownload) {
                    Text(text = stringResource(id = android.R.string.cancel), maxLines = 1)
                }
            }

            is AppUpdateState.ReadyToInstall -> {
                Text(
                    text = stringResource(id = R.string.app_update_ready, state.info.version),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center
                )
                // The system installer can be dismissed (or the unknown-sources consent refused), and
                // the verified file survives that - so this button simply launches it again. Disabled
                // while streaming: the install replaces the app mid-stream and would drop it.
                DownloadButton(
                    textRes = R.string.app_update_install,
                    enabled = canInstall.value,
                    onClick = { appUpdateController.install(launchingContext) },
                    modifier = Modifier.padding(top = 12.dp)
                )
                if (canInstall.value.not()) CaptureLockHint(captureLock.value)
                ChangelogButton(onClick = appUpdateController::showChangelog)
            }

            is AppUpdateState.Error -> {
                Text(
                    text = state.reason.toMessage(),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
                when {
                    // A downloaded AND verified file survived the failure (an install the user or the
                    // system did not complete, or one refused because a stream is live): retrying means
                    // installing it again, not paying for the same tens of megabytes twice.
                    state.file != null -> {
                        DownloadButton(
                            textRes = R.string.app_update_install,
                            enabled = canInstall.value,
                            onClick = { appUpdateController.install(launchingContext) },
                            modifier = Modifier.padding(top = 12.dp)
                        )
                        if (canInstall.value.not() && state.reason.namesCaptureLock().not()) CaptureLockHint(captureLock.value)
                    }

                    else -> when (state.retryAction()) {
                        // A transfer that failed for a reason outside the offer itself - no network, no
                        // space, a stream in the way: the same offer is still the right thing to fetch.
                        UpdateRetryAction.Download -> RetryDownloadButton(
                            enabled = canDownload.value,
                            reason = state.reason,
                            captureLock = captureLock.value,
                            onClick = appUpdateController::download
                        )

                        // The offer we hold went stale (the APK behind the URL was replaced), so its
                        // size/sha256 can never be met again: "try again" re-reads the offer FIRST and
                        // downloads that one, instead of aborting the same way on every press.
                        UpdateRetryAction.RecheckThenDownload -> RetryDownloadButton(
                            enabled = canDownload.value,
                            reason = state.reason,
                            captureLock = captureLock.value,
                            onClick = appUpdateController::checkThenDownload
                        )

                        // Nothing a re-download could change: a failed check has no offer yet, a server
                        // with no sha256 would refuse again, and an APK that is for another app or signed
                        // by someone else stays exactly that - the same URL serves the same bytes. Once a
                        // correctly signed build is published, a fresh CHECK is what finds it.
                        UpdateRetryAction.CheckOnly -> CheckNowButton(onClick = appUpdateController::checkNow)
                    }
                }
            }
        }
    }
}

/** What pressing the button on an [AppUpdateState.Error] can actually accomplish. */
private enum class UpdateRetryAction { Download, RecheckThenDownload, CheckOnly }

/**
 * Which retry an error deserves. The rule is "what could a second press possibly change?": for some
 * failures the same offer is still worth fetching, for others the offer itself has to be re-read, and
 * for the rest re-downloading tens of megabytes is guaranteed to fail in exactly the same way.
 */
private fun AppUpdateState.Error.retryAction(): UpdateRetryAction = when {
    // The check itself failed, so nothing is known to download yet.
    info == null -> UpdateRetryAction.CheckOnly

    // Deterministic for this offer: the same URL serves the same bytes, so the archive keeps declaring
    // the same packageName and keeps carrying the same signature. The day an operator publishes a
    // correctly signed build, a CHECK is what sees it - a download of the stale offer never would.
    reason is AppUpdateError.ApkPackageMismatch ||
            reason is AppUpdateError.ApkSignatureMismatch ||
            // Same story for an archive the package manager cannot parse or that carries no signature
            // at all. Its third cause (the INSTALLED signers were unreadable) is local and transient,
            // but a re-check costs one small request and then downloads anyway, so one bucket is enough.
            reason is AppUpdateError.ApkUnverifiable -> UpdateRetryAction.CheckOnly

    // A server too old to advertise a sha256 would refuse the download again for the same reason.
    reason is AppUpdateError.ChecksumMissing -> UpdateRetryAction.CheckOnly

    // The offer was restored from an APK left in the cache by a process the install flow killed, and the
    // file is now gone (this branch only runs when no file survived). Nobody ever advertised a size or
    // digest for it, so there is nothing to download against: the server has to be asked first.
    info.fromCachedArchive -> UpdateRetryAction.RecheckThenDownload

    // The offer is stale: the APK behind the URL was replaced, so the size/sha256 we hold can no longer
    // be met and every blind retry aborts identically. Re-read the offer, then download THAT one.
    reason is AppUpdateError.SizeMismatch ||
            reason is AppUpdateError.ChecksumMismatch -> UpdateRetryAction.RecheckThenDownload

    // Everything else failed for a reason outside the offer - no network, no space, a live stream, an
    // installer that would not start: the offer in hand is still the right thing to fetch.
    else -> UpdateRetryAction.Download
}

/**
 * The "try again" button for the two retries that end in a download, plus the hint that explains a
 * greyed-out one. The hint is suppressed for the reasons whose own message already says a stream or a
 * recording is in the way.
 */
@Composable
private fun RetryDownloadButton(
    enabled: Boolean,
    reason: AppUpdateError,
    captureLock: CaptureLock?,
    onClick: () -> Unit
) {
    DownloadButton(
        textRes = R.string.app_update_retry,
        enabled = enabled,
        onClick = onClick,
        modifier = Modifier.padding(top = 12.dp)
    )
    if (enabled.not() && reason.namesCaptureLock().not()) CaptureLockHint(captureLock)
}

private fun AppUpdateError.namesCaptureLock(): Boolean =
    this is AppUpdateError.StreamingActive || this is AppUpdateError.StreamingStarted || this is AppUpdateError.RecordingActive

@Composable
private fun UpdateOffer(info: AppUpdateInfo, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = stringResource(id = R.string.app_update_available, info.version),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center
        )
        if (info.sizeBytes > 0L) {
            val context = LocalContext.current
            Text(
                text = stringResource(
                    id = R.string.app_update_size,
                    Formatter.formatShortFileSize(context, info.sizeBytes)
                ),
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun DownloadButton(
    @StringRes textRes: Int,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = MaterialTheme.shapes.medium
    ) {
        Icon(
            painter = painterResource(R.drawable.download_24px),
            contentDescription = null,
            modifier = Modifier.size(ButtonDefaults.IconSize)
        )
        Spacer(modifier = Modifier.size(ButtonDefaults.IconSpacing))
        Text(text = stringResource(id = textRes), maxLines = 1, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun CheckNowButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    TextButton(onClick = onClick, modifier = modifier) {
        Text(text = stringResource(id = R.string.app_update_check_now), maxLines = 1)
    }
}

@Composable
private fun ChangelogButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    TextButton(onClick = onClick, modifier = modifier) {
        Text(text = stringResource(id = R.string.app_update_changelog), maxLines = 1)
    }
}

/**
 * Why the download button is greyed out: a multi-megabyte transfer plus an install prompt would kill the stream, and
 * the install would cut a recording off mid-file.
 */
@Composable
private fun CaptureLockHint(captureLock: CaptureLock?, modifier: Modifier = Modifier) {
    if (captureLock == null) return
    Text(
        text = stringResource(id = captureLock.updateBlockedRes()),
        modifier = modifier.padding(top = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        textAlign = TextAlign.Center
    )
}

/** Mirrors `PairingApiError.toMessage()`: every error the controller can report gets one short, honest line. */
@Composable
private fun AppUpdateError.toMessage(): String = when (this) {
    is AppUpdateError.Network -> stringResource(id = R.string.app_update_error_network)
    is AppUpdateError.NotAvailable -> stringResource(id = R.string.app_update_error_not_available)
    is AppUpdateError.Unexpected -> stringResource(
        id = R.string.app_update_error_unexpected,
        unexpectedAnswerText(statusCode, errorCode)
    )

    is AppUpdateError.ChecksumMismatch -> stringResource(id = R.string.app_update_error_checksum_mismatch)
    // Not a device problem: the server predates the sha256 field, so nothing can verify the APK.
    is AppUpdateError.ChecksumMissing -> stringResource(id = R.string.app_update_error_checksum_missing)
    is AppUpdateError.SizeMismatch -> stringResource(id = R.string.app_update_error_size_mismatch)
    // The three authenticity refusals, each said plainly: an update we cannot attribute, one built for a
    // different app, and one signed by somebody else - the last being what a hostile server produces.
    is AppUpdateError.ApkUnverifiable -> stringResource(id = R.string.app_update_error_apk_unverifiable)
    is AppUpdateError.ApkPackageMismatch -> stringResource(id = R.string.app_update_error_apk_package_mismatch)
    is AppUpdateError.ApkSignatureMismatch -> stringResource(id = R.string.app_update_error_apk_signature_mismatch)
    is AppUpdateError.Storage -> stringResource(id = R.string.app_update_error_storage)
    is AppUpdateError.StreamingActive -> stringResource(id = R.string.app_update_streaming)
    is AppUpdateError.StreamingStarted -> stringResource(id = R.string.app_update_error_streaming_started)
    is AppUpdateError.RecordingActive -> stringResource(id = lock.updateBlockedRes())
    is AppUpdateError.InstallNotCompleted -> stringResource(id = R.string.app_update_error_install_not_completed)
    is AppUpdateError.NoInstaller -> stringResource(id = R.string.app_update_error_no_installer)
}
