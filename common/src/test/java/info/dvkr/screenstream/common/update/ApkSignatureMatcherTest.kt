package info.dvkr.screenstream.common.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The failure these pin: a downloaded APK was only ever checked against the sha256 the SAME server
 * advertised, which proves the bytes arrived intact and nothing about who built them. The signer
 * comparison is what makes "not signed by the same author" refusable, so it must be exact - no
 * accidental prefix match, no case sensitivity, no unpadded digest byte.
 */
class ApkSignatureMatcherTest {

    private fun cert(seed: String): ByteArray = seed.encodeToByteArray()

    @Test
    fun theDigestIsTheKnownSha256InLowercaseHex() {
        // Reference values (FIPS 180-4 / RFC 6234 test vectors) so the digest cannot drift.
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ApkSignatureMatcher.certificateDigest(ByteArray(0))
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ApkSignatureMatcher.certificateDigest("abc".encodeToByteArray())
        )
    }

    @Test
    fun everyDigestIsSixtyFourLowercaseHexChars() {
        // Pins the zero padding: an unpadded byte would shorten the string and could let two different
        // certificates produce comparable text.
        for (value in 0..255) {
            val digest = ApkSignatureMatcher.certificateDigest(byteArrayOf(value.toByte()))
            assertEquals(64, digest.length, "digest of byte $value")
            assertTrue(digest.all { it in '0'..'9' || it in 'a'..'f' }, "digest of byte $value: $digest")
        }
    }

    @Test
    fun digestsDropEmptyCertificatesAndDeduplicate() {
        val digests = ApkSignatureMatcher.certificateDigests(listOf(cert("a"), ByteArray(0), cert("a"), cert("b")))
        assertEquals(2, digests.size)
        assertTrue(ApkSignatureMatcher.certificateDigest(cert("a")) in digests)
        assertTrue(ApkSignatureMatcher.certificateDigest(cert("b")) in digests)
        assertTrue(ApkSignatureMatcher.certificateDigests(emptyList()).isEmpty())
        assertTrue(ApkSignatureMatcher.certificateDigests(listOf(ByteArray(0))).isEmpty())
    }

    @Test
    fun theSameCertificateMatches() {
        // Separate array instances with equal content: the comparison is by digest, never by identity.
        assertTrue(ApkSignatureMatcher.sameSigners(listOf(cert("release-key")), listOf(cert("release-key"))))
    }

    @Test
    fun aDifferentCertificateDoesNotMatch() {
        assertFalse(ApkSignatureMatcher.sameSigners(listOf(cert("attacker-key")), listOf(cert("release-key"))))
        // Not a prefix/substring comparison either.
        assertFalse(ApkSignatureMatcher.sameSigners(listOf(cert("release-key-2")), listOf(cert("release-key"))))
        assertFalse(ApkSignatureMatcher.sameSigners(listOf(cert("release-ke")), listOf(cert("release-key"))))
    }

    @Test
    fun aKeyFromTheRotationHistoryIsNotAMatch() {
        // An APK signed with a retired key, and one checked against a lineage instead of the current signer, are both refused.
        assertFalse(ApkSignatureMatcher.sameSigners(listOf(cert("old-release-key")), listOf(cert("new-release-key"))))
        assertFalse(ApkSignatureMatcher.sameSigners(listOf(cert("new-release-key")), listOf(cert("old-release-key"), cert("new-release-key"))))
        assertFalse(ApkSignatureMatcher.sameSigners(listOf(cert("old-release-key"), cert("new-release-key")), listOf(cert("new-release-key"))))
    }

    @Test
    fun theSignerSetsMustBeEqual() {
        val installed = listOf(cert("key-a"), cert("key-b"))
        assertTrue(ApkSignatureMatcher.sameSigners(listOf(cert("key-b"), cert("key-a")), installed))
        assertTrue(ApkSignatureMatcher.sameSigners(listOf(cert("key-a"), cert("key-b"), cert("key-a")), installed))
        assertFalse(ApkSignatureMatcher.sameSigners(listOf(cert("key-a")), installed))
        assertFalse(ApkSignatureMatcher.sameSigners(listOf(cert("other"), cert("key-a"), cert("key-b")), installed))
    }

    @Test
    fun anUnknownSideNeverMatches() {
        // "Could not read the signers" must read as refusal, not as approval.
        assertFalse(ApkSignatureMatcher.sameSigners(emptyList(), listOf(cert("release-key"))))
        assertFalse(ApkSignatureMatcher.sameSigners(listOf(cert("release-key")), emptyList()))
        assertFalse(ApkSignatureMatcher.sameSigners(emptyList(), emptyList()))
        assertFalse(ApkSignatureMatcher.sameSigners(listOf(ByteArray(0)), listOf(ByteArray(0))))
    }
}
