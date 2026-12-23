package info.dvkr.screenstream.update

import android.annotation.SuppressLint
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * The PackageManager flags that make a [PackageInfo] carry signing certificates, and the certificates
 * read back from it. The API level is a parameter so every level can be unit-tested; production passes
 * `Build.VERSION.SDK_INT`.
 */
internal object PackageSigners {

    /** Whose PackageInfo is asked for: the running app's, or a package archive file's. */
    internal enum class Source { INSTALLED, ARCHIVE }

    /**
     * `GET_SIGNING_CERTIFICATES` from API 28, where `SigningInfo` (and key rotation) exist; the
     * deprecated `GET_SIGNATURES` on 24..27, the only thing those levels have. Both paths are real: the
     * app's minSdk is 24.
     *
     * An archive on API 28 and 29 asks for both: there `getPackageArchiveInfo` collects the archive's
     * certificates only when `GET_SIGNATURES` is set, and with `GET_SIGNING_CERTIFICATES` alone returns
     * no `signingInfo` (AOSP android-9/10 `PackageManager.getPackageArchiveInfo`; android-11 tests both
     * flags). With both it fills `signingInfo` and `signatures` (android-9/10
     * `PackageParser.generatePackageInfo`), so the signers are read from `signingInfo`, as on API 30+.
     */
    @Suppress("DEPRECATION")
    @SuppressLint("InlinedApi") // GET_SIGNING_CERTIFICATES is returned only when sdkInt >= 28.
    internal fun flags(sdkInt: Int, source: Source): Int = when {
        sdkInt < Build.VERSION_CODES.P -> PackageManager.GET_SIGNATURES
        source == Source.ARCHIVE && sdkInt < Build.VERSION_CODES.R ->
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        else -> PackageManager.GET_SIGNING_CERTIFICATES
    }

    /**
     * The current signing certificates of [info], as DER bytes.
     *
     * On API >= 28, when `signingInfo` is present, that is [fromSigningInfo]. Without `signingInfo` it is
     * the flat `signatures` array, read only when [flags] asked for it: below 28, where it is the only
     * source, and for an archive on 28 and 29, where it is a fallback for a platform that returns
     * `signatures` without `signingInfo` (stock Android 9 and 10 fill both for these flags). Empty when
     * nothing could be read, which callers treat as a refusal.
     */
    @Suppress("DEPRECATION")
    @SuppressLint("NewApi") // `signingInfo` is read only when sdkInt (Build.VERSION.SDK_INT in production) >= 28.
    internal fun certificates(info: PackageInfo, sdkInt: Int, source: Source): List<ByteArray> {
        if (sdkInt >= Build.VERSION_CODES.P) {
            info.signingInfo?.let { signing -> return signingInfoCertificates(signing) }
        }
        if ((flags(sdkInt, source) and PackageManager.GET_SIGNATURES) == 0) return emptyList()
        return info.signatures?.mapNotNull { signature -> signature?.toByteArray() } ?: emptyList()
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun signingInfoCertificates(info: SigningInfo): List<ByteArray> =
        fromSigningInfo(apkContentsSigners = info.apkContentsSigners?.mapNotNull { signature -> signature?.toByteArray() })

    /**
     * The current signers a `SigningInfo` reports, as DER bytes: `apkContentsSigners`, which for a rotated key is the newest
     * certificate only. The proof-of-rotation history is left out, so a retired key is never taken for the app's signer. Separate from
     * `SigningInfo` so it can be unit-tested.
     */
    internal fun fromSigningInfo(apkContentsSigners: List<ByteArray>?): List<ByteArray> = apkContentsSigners.orEmpty()
}
