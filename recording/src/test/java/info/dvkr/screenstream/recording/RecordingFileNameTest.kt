package info.dvkr.screenstream.recording

import info.dvkr.screenstream.recording.internal.SegmentNaming
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RecordingFileNameTest {

    private val warsaw = ZoneId.of("Europe/Warsaw")

    private fun start(name: String) =
        RecordingFileName.startTime(name, warsaw)!!.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    @Test
    fun parsesTheLocalStartOfAFinishedFile() {
        assertEquals(LocalDateTime.of(2026, 12, 6, 21, 58, 3), RecordingFileName.parse("RdestStream_20261206_215803.mp4"))
        assertEquals(LocalDateTime.of(2026, 12, 6, 21, 58, 3), RecordingFileName.parse("RdestStream_20261206_215803_2.mp4"))
    }

    @Test
    fun otherNamesAreNotRecordings() {
        listOf(
            "RdestStream_20261206_215803.mp4.part", "RdestStream_probe_1796590683250.tmp", "rdeststream_20261206_215803.mp4",
            "RdestStream_20261206_215803.MP4", "RdestStream_20261206_2158.mp4", "Other_20261206_215803.mp4",
            "RdestStream_20261332_250000.mp4", "RdestStream_20260230_120000.mp4"
        ).forEach { assertNull(RecordingFileName.parse(it), it) }
    }

    @Test
    fun startTimeCarriesTheZoneOffset() {
        assertEquals("2026-12-06T21:58:03+01:00", start("RdestStream_20261206_215803.mp4"))
        assertEquals("2026-07-01T12:00:00+02:00", start("RdestStream_20260701_120000.mp4"))
    }

    @Test
    fun aTimeInTheSpringGapMovesForward() = assertEquals("2026-03-29T03:30:00+02:00", start("RdestStream_20260329_023000.mp4"))

    @Test
    fun aTimeInTheAutumnOverlapTakesTheEarlierOffset() = assertEquals("2026-10-25T02:30:00+02:00", start("RdestStream_20261025_023000.mp4"))

    @Test
    fun namesTheRecorderWritesParseBack() {
        val name = SegmentNaming.finalName(SegmentNaming.baseName(1_796_590_683_250L, TimeZone.getTimeZone("Europe/Warsaw")), 2)
        assertEquals(LocalDateTime.of(2026, 12, 6, 21, 58, 3), RecordingFileName.parse(name))
    }
}
