package info.dvkr.screenstream.upload

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UploadRetryPolicyTest {

    @Test fun inRunDelaysDoubleFromFiveSeconds() = assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L), (1..5).map { UploadRetryPolicy.inRunDelayMs(it) })
    @Test fun theSixthFailureInARowGoesToWorkManager() { assertNull(UploadRetryPolicy.inRunDelayMs(6)); assertNull(UploadRetryPolicy.inRunDelayMs(1_000)) }
    @Test fun nonPositiveCountsAreTheFirstFailure() = assertEquals(5_000L, UploadRetryPolicy.inRunDelayMs(0))
}
