package info.dvkr.screenstream.recording.internal

import java.util.Locale
import java.util.TimeZone
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SegmentNamingTest {

    private val warsaw = TimeZone.getTimeZone("Europe/Warsaw")
    private val utc = TimeZone.getTimeZone("UTC")

    // 2026-12-06T20:58:03.250Z
    private val winterInstant = 1_796_590_683_250L

    // 2026-07-01T10:00:00Z
    private val summerInstant = 1_782_900_000_000L

    private val defaultLocale = Locale.getDefault()

    @AfterTest
    fun restoreLocale() {
        Locale.setDefault(defaultLocale)
    }

    @Test
    fun baseNameIsLocalTimeOfTheSegmentStart() {
        assertEquals("RdestStream_20261206_215803", SegmentNaming.baseName(winterInstant, warsaw))
        assertEquals("RdestStream_20261206_205803", SegmentNaming.baseName(winterInstant, utc))
    }

    @Test
    fun baseNameFollowsDaylightSavingTime() {
        assertEquals("RdestStream_20260701_120000", SegmentNaming.baseName(summerInstant, warsaw))
        assertEquals("RdestStream_20260701_100000", SegmentNaming.baseName(summerInstant, utc))
    }

    @Test
    fun baseNameUsesWesternDigitsAndGregorianCalendarWhateverTheDefaultLocale() {
        Locale.setDefault(Locale.forLanguageTag("ar-EG"))
        assertEquals("RdestStream_20261206_215803", SegmentNaming.baseName(winterInstant, warsaw))
        Locale.setDefault(Locale.forLanguageTag("th-TH-u-ca-buddhist"))
        assertEquals("RdestStream_20261206_215803", SegmentNaming.baseName(winterInstant, warsaw))
    }

    @Test
    fun partNameAppendsPartToTheFinalName() {
        assertEquals("RdestStream_20261206_215803.mp4.part", SegmentNaming.partName("RdestStream_20261206_215803.mp4"))
    }

    @Test
    fun namerGivesMp4NamesFromTheStartTime() {
        val namer = SegmentNamer { warsaw }
        assertEquals("RdestStream_20261206_215803.mp4", namer.next(winterInstant))
        assertEquals("RdestStream_20261206_220803.mp4", namer.next(winterInstant + 10 * 60_000L))
    }

    @Test
    fun namerResolvesSameSecondStartsWithinOneSession() {
        val namer = SegmentNamer { warsaw }
        assertEquals("RdestStream_20261206_215803.mp4", namer.next(winterInstant))
        assertEquals("RdestStream_20261206_215803_2.mp4", namer.next(winterInstant + 300))
        assertEquals("RdestStream_20261206_215803_3.mp4", namer.next(winterInstant + 700))
        assertEquals("RdestStream_20261206_215804.mp4", namer.next(winterInstant + 1_000))
    }
}
