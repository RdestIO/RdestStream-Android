package info.dvkr.screenstream.common.update

import androidx.compose.runtime.Immutable

/**
 * The result of `GET {serverBaseUrl}/api/v1/app`, the server's public "is there a newer APK?" endpoint.
 *
 * Wire contract (agreed with the Go server, do not deviate):
 * - APK configured and present:
 *   `{"available":true,"version":"1.3.0","version_code":21,"size_bytes":38250138,"sha256":"<64 lowercase hex>"}`
 * - otherwise: `{"available":false}` — every other field then keeps the default below.
 *
 * [versionCode] is 0 when the server could not parse it out of the APK; the client then falls back to
 * comparing [version] (see [UpdatePolicy.isNewer]). [sha256] is the digest of the bytes served by
 * `/api/v1/app/download` and MUST be verified before the file is handed to the package installer.
 *
 * One instance does NOT come from the server: `fromCachedArchive` marks an offer reconstructed from an
 * APK still sitting in the update cache after the Android install flow killed the app process (see
 * [UpdateCacheReconciler]). Everything in it is then read from the ARCHIVE, and [sha256] is deliberately
 * left EMPTY rather than invented - the digest only ever tied the bytes to one server advertisement,
 * which no longer exists, while the check that makes the file safe to install (its `packageName` and
 * signing certificate against the installed app's) was re-run on the file before the offer was
 * published. Such an offer is installable but NOT downloadable: a download would have nothing to verify
 * against, so asking the server again is the only way to get a downloadable offer.
 *
 * Lives in :common (not :app) because it is pure data with no Android dependency, so the version
 * policy that consumes it can be covered by JVM unit tests — the :app module has no test source set.
 */
@Immutable
public data class AppUpdateInfo(
    public val available: Boolean = false,
    public val version: String = "",
    public val versionCode: Int = 0,
    public val sizeBytes: Long = 0L,
    public val sha256: String = "",
    public val fromCachedArchive: Boolean = false
) {
    /**
     * True when [sha256] is a syntactically usable SHA-256 hex digest. A build served by an older
     * server (no `sha256` field) is NOT downloadable: without the digest the downloaded APK cannot be
     * verified, and installing an unverified APK is exactly what this field exists to prevent.
     *
     * False also for a `fromCachedArchive` offer, for the unrelated reason that no server ever advertised
     * a digest for it — so callers must tell the two apart before blaming the server: one is an outdated
     * server, the other a restored offer that simply has to be re-read.
     */
    public val hasChecksum: Boolean
        get() = sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}
