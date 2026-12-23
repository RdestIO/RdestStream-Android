package info.dvkr.screenstream.common.update

import java.security.MessageDigest

/**
 * The pure half of the only question that makes a downloaded APK safe to install: "was it signed by
 * the same author as the app that is running?".
 *
 * The advertised sha256 proves nothing about authorship - it only says the bytes match what THAT
 * server described, so a hostile (or plain http) server can serve a self-consistent APK of its own.
 * The signing certificate is the part an attacker cannot forge without the release key, so the
 * downloaded archive's signer must be one of the installed app's signers before the file is ever
 * handed to the package installer.
 *
 * Android-side plumbing (`getPackageArchiveInfo`, `SigningInfo`, `Signature`) stays in :app; only the
 * comparison lives here.
 */
public object ApkSignatureMatcher {

    /**
     * Lowercase hex SHA-256 of one signing certificate's DER bytes (`Signature.toByteArray()`), the
     * same digest `apksigner verify --print-certs` prints. Always 64 characters: every byte is padded,
     * so a certificate whose digest contains a 0x0? byte cannot silently compare equal to a different
     * one.
     */
    public fun certificateDigest(certificateBytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(certificateBytes)
            .joinToString(separator = "") { byte -> (byte.toInt() and 0xFF).toString(16).padStart(2, '0') }

    /** Digests of [certificates], empty entries dropped. A set, because signer order is not meaningful. */
    public fun certificateDigests(certificates: Collection<ByteArray>): Set<String> =
        certificates.filter { bytes -> bytes.isNotEmpty() }
            .mapTo(LinkedHashSet()) { bytes -> certificateDigest(bytes) }

    /**
     * True when [downloaded] is signed by exactly the certificates of [installed]: the current signer set of each, compared as sets of
     * digests. A certificate that is only in a proof-of-rotation history is not a match in either direction, so an APK signed with a
     * retired key is refused, and so is one that adds or drops a signer.
     *
     * False whenever either side is unknown or empty: an APK we cannot attribute is exactly the one that must not reach the installer.
     */
    public fun sameSigners(downloaded: Collection<ByteArray>, installed: Collection<ByteArray>): Boolean {
        val installedDigests = certificateDigests(installed)
        if (installedDigests.isEmpty()) return false
        return certificateDigests(downloaded) == installedDigests
    }
}
