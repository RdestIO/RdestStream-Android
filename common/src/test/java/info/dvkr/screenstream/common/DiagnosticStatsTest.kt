package info.dvkr.screenstream.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticStatsTest {

    @Test
    fun theSwitchAsksTheTagAtDebugLevel() {
        val asked = mutableListOf<Pair<String, Int>>()
        assertFalse(DiagnosticStats.enabled { tag, level -> asked += tag to level; false })
        assertEquals(listOf("RdestStats" to 3), asked)
        assertTrue(DiagnosticStats.enabled { tag, level -> tag == "RdestStats" && level == 3 })
    }

    @Test
    fun aFailingLookupMeansOff() = assertFalse(DiagnosticStats.enabled { _, _ -> throw IllegalArgumentException("tag too long") })

    @Test
    fun theTagFitsTheLimitOfAndroid7() = assertTrue(DiagnosticStats.TAG.length <= 23)

    @Test
    fun withoutADeviceTheCountersAreOff() = assertFalse(DiagnosticStats.enabled())
}
