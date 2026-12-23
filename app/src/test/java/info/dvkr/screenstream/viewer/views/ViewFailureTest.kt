package info.dvkr.screenstream.viewer.views

import info.dvkr.screenstream.viewer.ViewerApiError
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals

class ViewFailureTest {

    @Test fun eachOutcomeHasItsFailure() {
        listOf(
            ViewerApiError.Unexpected(404, "view_not_found") to ViewFailure.GONE,
            ViewerApiError.Unexpected(400, "invalid_name") to ViewFailure.INVALID_NAME,
            ViewerApiError.Unexpected(400, "invalid_streams") to ViewFailure.INVALID_STREAMS,
            ViewerApiError.Unexpected(400, "stream_not_visible") to ViewFailure.STREAM_NOT_VISIBLE,
            ViewerApiError.Network(IOException("reset")) to ViewFailure.NETWORK,
            ViewerApiError.Unauthorized() to ViewFailure.SESSION,
            ViewerApiError.AccountBlocked() to ViewFailure.SESSION,
            ViewerApiError.Unexpected(400, "invalid_json") to ViewFailure.OTHER,
            ViewerApiError.Unexpected(429, "rate_limited") to ViewFailure.OTHER,
            ViewerApiError.Unexpected(500, "") to ViewFailure.OTHER,
            ViewerApiError.Unexpected(401, "") to ViewFailure.OTHER,
            ViewerApiError.NoAccess() to ViewFailure.OTHER,
            ViewerApiError.StreamNotFound() to ViewFailure.OTHER,
            IllegalStateException() to ViewFailure.OTHER,
            IllegalArgumentException() to ViewFailure.OTHER
        ).forEach { (error, failure) -> assertEquals(failure, ViewFailure.of(error), error.toString()) }
    }

    @Test fun onlyAViewNotFoundClosesTheView() {
        assertEquals(ViewFailure.OTHER, ViewFailure.of(ViewerApiError.Unexpected(404, "")))
        assertEquals(ViewFailure.OTHER, ViewFailure.of(ViewerApiError.Unexpected(404, "stream_not_found")))
        assertEquals(ViewFailure.OTHER, ViewFailure.of(ViewerApiError.Unexpected(400, "view_not_found")))
    }

    @Test fun aSaveCodeCountsOnlyWithItsStatus() {
        listOf("invalid_name", "invalid_streams", "stream_not_visible").forEach {
            assertEquals(ViewFailure.OTHER, ViewFailure.of(ViewerApiError.Unexpected(422, it)), it)
        }
    }
}
