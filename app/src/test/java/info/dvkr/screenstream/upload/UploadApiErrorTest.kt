package info.dvkr.screenstream.upload

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class UploadApiErrorTest {

    private fun from(status: Int, code: String = "", received: Long? = null, creating: Boolean = false, retryAfter: Long? = null) =
        UploadApiError.from(status, code, received, creating, retryAfter)

    private fun rejected(e: UploadApiError) = (e as UploadApiError.Rejected).failure

    @Test fun mapsTheContract() {
        assertIs<UploadApiError.Unauthorized>(from(401, "invalid_token"))
        assertIs<UploadApiError.NotSupported>(from(404, creating = true)); assertIs<UploadApiError.NotSupported>(from(405, creating = true))
        assertIs<UploadApiError.NotFound>(from(404, "upload_not_found"))
        assertEquals(16L, (from(409, "offset_mismatch", received = 16L) as UploadApiError.OffsetMismatch).receivedBytes)
        assertEquals(UploadFailure.TOO_LARGE, rejected(from(413, "file_too_large"))); assertEquals(UploadFailure.TOO_LARGE, rejected(from(413, "chunk_too_large")))
        assertEquals(UploadFailure.CHECKSUM_MISMATCH, rejected(from(422, "checksum_mismatch")))
        assertEquals(UploadFailure.INVALID_MEDIA, rejected(from(422, "invalid_media")))
        assertEquals(UploadFailure.SERVER_FULL, rejected(from(507, "insufficient_storage")))
    }

    @Test fun transientAnswersAreRetried() {
        listOf(408, 500, 502, 503, 504).forEach { assertIs<UploadApiError.Transient>(from(it), "$it") }
        assertEquals(60_000L, (from(429, "rate_limited", retryAfter = 60) as UploadApiError.Transient).retryAfterMs)
        assertIs<UploadApiError.Transient>(from(409, "offset_mismatch", received = null))
    }

    @Test fun onlyInvalidTokenHaltsTheQueue() {
        assertIs<UploadApiError.Unauthorized>(from(401, "invalid_token"))
        assertIs<UploadApiError.Transient>(from(401)); assertIs<UploadApiError.Transient>(from(401, "unauthorized"))
    }

    @Test fun redirectsAreRetried() {
        listOf(301, 302, 303, 307, 308).forEach { assertIs<UploadApiError.Transient>(from(it), "$it"); assertIs<UploadApiError.Transient>(from(it, creating = true), "$it") }
    }

    @Test fun otherClientErrorsEndTheItem() {
        val invalid = from(400, "invalid_start") as UploadApiError.Rejected
        assertEquals(UploadFailure.UNEXPECTED, invalid.failure); assertEquals("HTTP 400 [invalid_start]", invalid.detail)
        assertEquals(UploadFailure.UNEXPECTED, rejected(from(405))); assertEquals(UploadFailure.UNEXPECTED, rejected(from(409, "upload_complete")))
    }
}
