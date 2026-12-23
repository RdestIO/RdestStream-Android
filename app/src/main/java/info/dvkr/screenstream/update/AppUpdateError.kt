package info.dvkr.screenstream.update

import info.dvkr.screenstream.localrecording.CaptureLock

/**
 * Every way the in-app update can fail, as one closed set the UI can exhaustively render.
 *
 * Modelled on [info.dvkr.screenstream.pairing.PairingApiError]: the API maps transport/HTTP failures
 * to these instead of letting raw Ktor/IO exceptions escape, and [AppUpdateController] never lets any
 * of them reach its callers - they land in [AppUpdateState.Error].
 */
internal sealed class AppUpdateError(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /** Server unreachable, TLS failure, timeout, malformed JSON — retry later, nothing is wrong locally. */
    internal class Network(cause: Throwable) : AppUpdateError("network_error: ${cause.message}", cause)

    /** The server has no APK configured (`available: false`, or 404 `apk_unavailable` on download). */
    internal class NotAvailable : AppUpdateError("update_unavailable")

    /** Any other HTTP status. [errorCode] is the server's `error` field when it sent one. */
    internal class Unexpected(internal val statusCode: Int, internal val errorCode: String) :
        AppUpdateError("unexpected: HTTP $statusCode [$errorCode]")

    /**
     * The downloaded bytes do not hash to the digest the server advertised. The file is deleted before
     * this is reported: a mismatch means a corrupted transfer or a tampered payload, and neither may
     * ever reach the package installer.
     */
    internal class ChecksumMismatch(internal val expected: String, internal val actual: String) :
        AppUpdateError("checksum_mismatch: expected $expected, got $actual")

    /** The server advertised no usable sha256, so the APK could not be verified — download refused. */
    internal class ChecksumMissing : AppUpdateError("checksum_missing")

    /**
     * The transfer did not deliver exactly the `size_bytes` the server advertised: it either ran past
     * that length (aborted on the spot rather than writing an unbounded stream to disk and waiting for
     * the checksum) or ended short of it. Truncated or overlong, the file is wrong and is deleted.
     */
    internal class SizeMismatch(internal val expected: Long, internal val actual: Long) :
        AppUpdateError("size_mismatch: expected $expected, got $actual")

    /**
     * The downloaded file could not be attributed at all: PackageManager refused to parse it as an APK,
     * or it carries no readable signing certificate — and neither could the installed app's own signers
     * be read to compare against. Unverifiable is refused, never installed.
     */
    internal class ApkUnverifiable(internal val detail: String) : AppUpdateError("apk_unverifiable: $detail")

    /** The archive declares a different `packageName` than the running app: it is not an update of THIS app. */
    internal class ApkPackageMismatch(internal val expected: String, internal val actual: String) :
        AppUpdateError("apk_package_mismatch: expected $expected, got $actual")

    /**
     * The archive is signed by a key that is none of the installed app's signers. The sha256 only ever
     * proved the bytes match what that server advertised; this is the check that a hostile server (or a
     * cleartext base URL someone rewrote) cannot pass, so the file is deleted and the installer never
     * sees it.
     */
    internal class ApkSignatureMismatch : AppUpdateError("apk_signature_mismatch")

    /** Cache directory / file write failure, including "not enough free space for size_bytes". */
    internal class Storage(cause: Throwable) : AppUpdateError("storage_error: ${cause.message}", cause)

    /** A download or install was requested while a stream is live. Checking is allowed; neither of those is. */
    internal class StreamingActive : AppUpdateError("streaming_active")

    /**
     * A download or install was requested while a local recording runs ([lock] says whether a stream does too).
     * The install kills the process, which would leave the recording's open file unfinished.
     */
    internal class RecordingActive(internal val lock: CaptureLock) : AppUpdateError("recording_active: $lock")

    /**
     * A stream started WHILE the download was running, so the transfer was cancelled and the partial
     * file deleted — the uplink belongs to the stream. Distinct from [StreamingActive] (which refuses a
     * download that never started) because the user needs to know their download stopped, and that
     * retrying after the stream ends is all it takes.
     */
    internal class StreamingStarted : AppUpdateError("streaming_started")

    /**
     * The user came back from the system installer and the installed version did not change: they
     * dismissed it, or the system refused the package (the realistic case the day the signing key
     * changes). The verified file is KEPT so "install" can simply be pressed again.
     */
    internal class InstallNotCompleted : AppUpdateError("install_not_completed")

    /** No activity on the device can handle the install intent (or the unknown-sources settings screen). */
    internal class NoInstaller(cause: Throwable) : AppUpdateError("no_installer: ${cause.message}", cause)
}
