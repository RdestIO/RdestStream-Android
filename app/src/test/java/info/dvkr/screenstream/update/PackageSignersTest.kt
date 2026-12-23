package info.dvkr.screenstream.update

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import info.dvkr.screenstream.common.update.ApkSignatureMatcher
import info.dvkr.screenstream.update.PackageSigners.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On API 28 and 29 `PackageManager.getPackageArchiveInfo` collects an archive's certificates only when
 * `GET_SIGNATURES` is among the flags; with `GET_SIGNING_CERTIFICATES` alone `signingInfo` is null
 * (AOSP android-9/10 `PackageManager.getPackageArchiveInfo`, fixed in android-11). The updater asked
 * for `GET_SIGNING_CERTIFICATES` alone, so every downloaded update was refused as "archive carries no
 * signature" on Android 9 and 10.
 *
 * With both flags Android 9 and 10 fill `signingInfo` and `signatures`, so on a device the archive's
 * signers come from `signingInfo`, as on API 30+ (the `throughSigningInfo…` tests). A `SigningInfo`
 * with signers cannot be built under the android.jar stubs, so those tests call
 * [PackageSigners.fromSigningInfo] with what `apkContentsSigners` returns. The `fallback…` tests cover a
 * platform that returns `signatures` without `signingInfo`, which stock Android 9 and 10 do not.
 */
class PackageSignersTest {

    private val belowP = 24..27
    private val fromR = 30..37

    @Suppress("DEPRECATION")
    private val signatures = PackageManager.GET_SIGNATURES
    private val signingCertificates = PackageManager.GET_SIGNING_CERTIFICATES

    /** The test stubs' `Signature.toByteArray()` returns null, so the bytes are returned here instead. */
    private class CertificateSignature(private val bytes: ByteArray) : Signature(bytes) {
        override fun toByteArray(): ByteArray = bytes
    }

    private fun cert(seed: String): ByteArray = seed.encodeToByteArray()

    @Suppress("DEPRECATION")
    private fun packageInfo(signatures: List<String>?, signingInfo: SigningInfo? = null): PackageInfo =
        PackageInfo().apply {
            this.signatures = signatures?.map { seed -> CertificateSignature(cert(seed)) }?.toTypedArray()
            this.signingInfo = signingInfo
        }

    private fun List<ByteArray>.seeds(): List<String> = map { bytes -> bytes.decodeToString() }

    @Test
    fun belowApi28BothSourcesAskForSignatures() {
        for (sdk in belowP) for (source in Source.entries) {
            assertEquals(signatures, PackageSigners.flags(sdk, source), "API $sdk $source")
        }
    }

    @Test
    fun anArchiveOnApi28And29AsksForSigningCertificatesAndSignatures() {
        for (sdk in 28..29) {
            assertEquals(signingCertificates or signatures, PackageSigners.flags(sdk, Source.ARCHIVE), "API $sdk")
        }
    }

    @Test
    fun theInstalledAppFromApi28AsksForSigningCertificatesOnly() {
        for (sdk in 28..37) {
            assertEquals(signingCertificates, PackageSigners.flags(sdk, Source.INSTALLED), "API $sdk")
        }
    }

    @Test
    fun anArchiveFromApi30AsksForSigningCertificatesOnly() {
        for (sdk in fromR) {
            assertEquals(signingCertificates, PackageSigners.flags(sdk, Source.ARCHIVE), "API $sdk")
        }
    }

    @Test
    fun fallbackAnArchiveOnApi28And29WithoutSigningInfoGivesItsSignatures() {
        for (sdk in 28..29) {
            val certificates = PackageSigners.certificates(packageInfo(listOf("release-key")), sdk, Source.ARCHIVE)
            assertEquals(listOf("release-key"), certificates.seeds(), "API $sdk")
        }
    }

    @Test
    fun belowApi28TheSignaturesAreTheCertificates() {
        for (sdk in belowP) for (source in Source.entries) {
            val certificates = PackageSigners.certificates(packageInfo(listOf("a", "b")), sdk, source)
            assertEquals(listOf("a", "b"), certificates.seeds(), "API $sdk $source")
        }
    }

    @Test
    fun withoutSigningInfoTheInstalledAppFromApi28HasNoCertificates() {
        // Its flags never ask for `signatures`, so they are not read even when present.
        for (sdk in 28..37) {
            val certificates = PackageSigners.certificates(packageInfo(listOf("release-key")), sdk, Source.INSTALLED)
            assertTrue(certificates.isEmpty(), "API $sdk")
        }
    }

    @Test
    fun withoutSigningInfoAnArchiveFromApi30HasNoCertificates() {
        for (sdk in fromR) {
            val certificates = PackageSigners.certificates(packageInfo(listOf("release-key")), sdk, Source.ARCHIVE)
            assertTrue(certificates.isEmpty(), "API $sdk")
        }
    }

    @Test
    fun aSigningInfoWithoutSignersIsNotReplacedBySignatures() {
        // SigningInfo() carries no signers (on a device and in the stubs). When present it is the answer.
        for (sdk in 28..37) for (source in Source.entries) {
            val info = packageInfo(listOf("release-key"), signingInfo = SigningInfo())
            assertTrue(PackageSigners.certificates(info, sdk, source).isEmpty(), "API $sdk $source")
        }
    }

    @Test
    fun aPackageInfoWithNoSignersHasNoCertificates() {
        for (sdk in 24..37) for (source in Source.entries) {
            assertTrue(PackageSigners.certificates(packageInfo(null), sdk, source).isEmpty(), "API $sdk $source")
        }
    }

    @Test
    fun fallbackAnArchiveWithoutSigningInfoMatchesOnlyTheSameSignerSet() {
        // `signatures` of a rotated archive holds only pastSigningCertificates[0], the oldest key: it matches an installed app only
        // when that app's current signer is that key.
        val archive = PackageSigners.certificates(packageInfo(listOf("old-key")), 29, Source.ARCHIVE)
        assertTrue(ApkSignatureMatcher.sameSigners(archive, listOf(cert("old-key"))))
        assertFalse(ApkSignatureMatcher.sameSigners(archive, listOf(cert("new-key"))))
        assertFalse(ApkSignatureMatcher.sameSigners(archive, listOf(cert("new-key"), cert("old-key"))))
    }

    @Test
    fun fallbackAMultiSignerArchiveWithoutSigningInfoNeedsEveryInstalledSigner() {
        val archive = PackageSigners.certificates(packageInfo(listOf("key-a", "key-b")), 28, Source.ARCHIVE)
        assertTrue(ApkSignatureMatcher.sameSigners(archive, listOf(cert("key-b"), cert("key-a"))))
        assertFalse(ApkSignatureMatcher.sameSigners(archive, listOf(cert("key-b"))))
        assertFalse(ApkSignatureMatcher.sameSigners(archive, listOf(cert("key-c"))))
    }

    @Test
    fun throughSigningInfoASingleKeyIsThatKey() {
        val archive = PackageSigners.fromSigningInfo(apkContentsSigners = listOf(cert("release-key")))
        assertEquals(listOf("release-key"), archive.seeds())
        assertTrue(ApkSignatureMatcher.sameSigners(archive, listOf(cert("release-key"))))
        assertFalse(ApkSignatureMatcher.sameSigners(archive, listOf(cert("someone-elses-key"))))
    }

    @Test
    fun throughSigningInfoARotatedArchiveIsItsNewKeyOnly() {
        // apkContentsSigners of a rotated APK is the new key; the history (old key first) is not a signer.
        val archive = PackageSigners.fromSigningInfo(apkContentsSigners = listOf(cert("new-key")))
        assertEquals(listOf("new-key"), archive.seeds())
        assertTrue(ApkSignatureMatcher.sameSigners(archive, listOf(cert("new-key"))))
        assertFalse(ApkSignatureMatcher.sameSigners(archive, listOf(cert("old-key"))))
        assertFalse(ApkSignatureMatcher.sameSigners(archive, listOf(cert("old-key"), cert("new-key"))))
    }

    @Test
    fun throughSigningInfoAMultiSignerArchiveGivesAllItsSigners() {
        val archive = PackageSigners.fromSigningInfo(apkContentsSigners = listOf(cert("key-a"), cert("key-b")))
        assertEquals(listOf("key-a", "key-b"), archive.seeds())
        assertTrue(ApkSignatureMatcher.sameSigners(archive, listOf(cert("key-a"), cert("key-b"))))
        assertFalse(ApkSignatureMatcher.sameSigners(archive, listOf(cert("key-b"))))
    }

    @Test
    fun throughSigningInfoNoSignersIsNoCertificates() {
        assertTrue(PackageSigners.fromSigningInfo(null).isEmpty())
    }
}
