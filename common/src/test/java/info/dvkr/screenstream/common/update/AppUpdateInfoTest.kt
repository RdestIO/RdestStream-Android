package info.dvkr.screenstream.common.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppUpdateInfoTest {

    @Test
    fun theUnavailableResponseIsTheDefault() {
        // {"available": false} decodes with every other field defaulted.
        val info = AppUpdateInfo()
        assertFalse(info.available)
        assertEquals("", info.version)
        assertEquals(0, info.versionCode)
        assertEquals(0L, info.sizeBytes)
        assertEquals("", info.sha256)
        assertFalse(info.fromCachedArchive, "a wire answer always comes from the server")
    }

    @Test
    fun anOfferRestoredFromTheCacheSaysSoInsteadOfInventingADigest() {
        // Rebuilt from an APK the install flow's process death orphaned: version/size come from the
        // archive, and the digest stays EMPTY - it belonged to a server advertisement nobody can replay.
        val restored = AppUpdateInfo(
            available = true,
            version = "1.3.3",
            versionCode = 24,
            sizeBytes = 38_250_138L,
            fromCachedArchive = true
        )
        assertTrue(restored.fromCachedArchive)
        assertEquals("", restored.sha256)
        // False for a reason that is NOT "the server is too old", which is why callers must look at
        // fromCachedArchive before reporting one: this offer is installable, just not downloadable.
        assertFalse(restored.hasChecksum)
    }

    @Test
    fun aSixtyFourCharHexDigestIsUsable() {
        assertTrue(AppUpdateInfo(available = true, sha256 = "a".repeat(64)).hasChecksum)
        assertTrue(AppUpdateInfo(available = true, sha256 = "A1B2".repeat(16)).hasChecksum, "case must not matter")
    }

    @Test
    fun anythingElseIsNotAUsableDigest() {
        // No digest -> nothing to verify against -> the download must be refused, never installed blind.
        assertFalse(AppUpdateInfo(available = true, sha256 = "").hasChecksum)
        assertFalse(AppUpdateInfo(available = true, sha256 = "a".repeat(63)).hasChecksum)
        assertFalse(AppUpdateInfo(available = true, sha256 = "a".repeat(65)).hasChecksum)
        assertFalse(AppUpdateInfo(available = true, sha256 = "z".repeat(64)).hasChecksum)
        assertFalse(AppUpdateInfo(available = true, sha256 = "a".repeat(63) + " ").hasChecksum)
    }
}
