package info.dvkr.screenstream.viewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ViewerApiErrorTest {

    @Test fun mapsTheContract() {
        assertIs<ViewerApiError.Unauthorized>(ViewerApiError.from(401, "invalid_token")); assertIs<ViewerApiError.AccountBlocked>(ViewerApiError.from(401, "account_blocked"))
        assertIs<ViewerApiError.NoAccess>(ViewerApiError.from(403, "not_team_member")); assertIs<ViewerApiError.StreamNotFound>(ViewerApiError.from(404, "stream_not_found"))
        assertIs<ViewerApiError.Unauthorized>(ViewerApiError.from(401, "")); assertIs<ViewerApiError.NoAccess>(ViewerApiError.from(403, ""))
        assertIs<ViewerApiError.StreamNotFound>(ViewerApiError.from(404, "")); assertEquals(500, (ViewerApiError.from(500, "internal") as ViewerApiError.Unexpected).status)
    }

    @Test fun theCodeWinsOverTheStatus() {
        assertIs<ViewerApiError.AccountBlocked>(ViewerApiError.from(403, "account_blocked")); assertIs<ViewerApiError.NoAccess>(ViewerApiError.from(404, "not_team_member"))
        val other = assertIs<ViewerApiError.Unexpected>(ViewerApiError.from(409, "conflict")); assertEquals(409, other.status); assertEquals("conflict", other.code)
    }
}
