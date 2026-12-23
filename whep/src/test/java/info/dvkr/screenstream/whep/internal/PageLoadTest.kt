package info.dvkr.screenstream.whep.internal

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class PageLoadTest {

    // Sample i of a tile at i * 2 s with constant per-interval counts; ticks fall 500 ms after the samples.
    private fun tile(p: PageLoad, i: Int, t: Long, a: Long, rx: Long, dec: Long, drop: Long = 0, lost: Long = 0) =
        p.sample(t, a, i * 2_000L, i * rx, i * dec, i * drop, i * lost)

    private fun tickAt(i: Int) = i * 2_000L + 500

    /** Cumulative counters of one tile attempt, fed interval by interval. */
    private class Feed(val p: PageLoad, val t: Long, val a: Long) {
        var rx = 0L
        var dec = 0L
        var drop = 0L
        var lost = 0L
        fun at(atMs: Long, rx: Long = 0, dec: Long = 0, drop: Long = 0, lost: Long = 0) {
            this.rx += rx
            this.dec += dec
            this.drop += drop
            this.lost += lost
            p.sample(t, a, atMs, this.rx, this.dec, this.drop, this.lost)
        }
    }

    @Test
    fun aPageThatKeepsUpIsNeverOverloaded() {
        val p = PageLoad()
        (1..10).forEach { i -> tile(p, i, 1, 11, 60, 60); tile(p, i, 2, 21, 60, 60); assertNull(p.tick(i * 2_000L + 500).overloaded) }
    }

    @Test
    fun aStalledPageIsOverloadedAfterSixSecondsOncePerWindow() {
        val p = PageLoad()
        val verdicts = (1..8).map { i -> tile(p, i, 1, 11, 0, 0, drop = 60); tile(p, i, 2, 21, 0, 0, drop = 60); p.tick(i * 2_000L + 500).overloaded }
        assertEquals(listOf(0L), verdicts.filterNotNull()); assertEquals(1L, p.reset(16_500)); assertEquals(1L, p.window)
        assertEquals(0L, verdicts[3], "three bad intervals from the second tick: 2 500 → 8 500 ms")
    }

    // The 15 s after a reset are not judged at all: a bad interval that starts inside them does not count toward the next 6 s.
    @Test
    fun fifteenSecondsAfterADecisionNothingIsJudged() {
        val p = PageLoad()
        val verdicts = (1..24).associate { i ->
            tile(p, i, 1, 11, 0, 0, drop = 60); tile(p, i, 2, 21, 0, 0, drop = 60)
            val verdict = p.tick(tickAt(i)).overloaded
            if (i == 8) assertEquals(1L, p.reset(16_500))
            tickAt(i) to verdict
        }
        assertEquals(mapOf(8_500L to 0L, 38_500L to 1L), verdicts.filterValues { it != null })
        assertTrue(verdicts.filterKeys { it in 16_501..31_500 }.values.all { it == null }, "nothing judged up to 31 500 ms: $verdicts")
    }

    @Test
    fun aResetBeforeAnyVerdictStartsTheHoldOffToo() {
        val p = PageLoad()
        assertEquals(1L, p.reset(0))
        val verdicts = (1..14).associate { i -> tile(p, i, 1, 11, 0, 0, drop = 60); tickAt(i) to p.tick(tickAt(i)).overloaded }
        // First interval judged: 16 500 → 18 500 (it starts at or after 15 000); three of them reach 22 500.
        assertEquals(mapOf(22_500L to 1L), verdicts.filterValues { it != null })
    }

    @Test
    fun lostPacketsBreakTheRun() {
        val p = PageLoad()
        // G11: 15 % loss, decoded share 0.70.
        (1..10).forEach { i -> tile(p, i, 1, 11, 42, 42, drop = 18, lost = 30); tile(p, i, 2, 21, 42, 42, drop = 18); assertNull(p.tick(tickAt(i)).overloaded) }

        val q = PageLoad()
        val one = Feed(q, 1, 11)
        val two = Feed(q, 2, 21)
        val verdicts = (1..8).associate { i ->
            one.at(i * 2_000L, drop = 60)
            two.at(i * 2_000L, drop = 60, lost = if (i == 3) 5 else 0)
            tickAt(i) to q.tick(tickAt(i)).overloaded
        }
        // Without the loss: 8 500. The interval ending 6 500 lost packets, so the run starts again there.
        assertEquals(mapOf(12_500L to 0L), verdicts.filterValues { it != null })
    }

    @Test
    fun lossOnATileThatIsNotCountedBreaksTheRunToo() {
        val p = PageLoad()
        val stalled = Feed(p, 1, 11)
        val trickle = Feed(p, 2, 21)
        val verdicts = (1..8).associate { i ->
            stalled.at(i * 2_000L, drop = 60)
            trickle.at(i * 2_000L, rx = 4, dec = 4, lost = if (i == 3) 1 else 0)
            tickAt(i) to p.tick(tickAt(i)).overloaded
        }
        assertEquals(mapOf(12_500L to 0L), verdicts.filterValues { it != null })
    }

    @Test
    fun threeTilesAtThreeQuartersAreNotOverloaded() {
        val p = PageLoad()
        (1..10).forEach { i ->
            (1L..3L).forEach { t -> tile(p, i, t, t * 10 + 1, 45, 45, drop = 15) }
            assertNull(p.tick(tickAt(i)).overloaded)
        }
    }

    @Test
    fun justBelowHalfDecodedIsBad() {
        val p = PageLoad()
        val verdicts = (1..4).map { i -> tile(p, i, 1, 11, 29, 29, drop = 31); p.tick(tickAt(i)).overloaded }
        assertEquals(listOf(null, null, null, 0L), verdicts)
        val q = PageLoad()
        (1..10).forEach { i -> tile(q, i, 1, 11, 30, 30, drop = 30); assertNull(q.tick(tickAt(i)).overloaded, "exactly half is not below half") }
    }

    @Test
    fun aTileUnderFiveFramesPerSecondIsNotJudged() {
        val p = PageLoad()
        (1..10).forEach { i ->
            tile(p, i, 1, 11, 0, 0, drop = 4)
            tile(p, i, 2, 21, 4, 0)
            val report = p.tick(tickAt(i))
            assertNull(report.overloaded)
            assertEquals(emptyList(), report.noDecoder)
        }
        // Beside a tile that decodes, the trickling one is still not judged.
        val q = PageLoad()
        (1..10).forEach { i ->
            tile(q, i, 1, 11, 60, 60)
            tile(q, i, 2, 21, 9, 0)
            assertEquals(emptyList(), q.tick(tickAt(i)).noDecoder)
        }
    }

    @Test
    fun aTrickleBesideAStalledTileIsLeftOutOfTheSum() {
        val p = PageLoad()
        val verdicts = (1..4).map { i ->
            // 6 frames/s arriving, 5 of 12 decoded: bad. With the trickle's 9 of 9 in the sum it would be 14 of 21.
            tile(p, i, 1, 11, 5, 5, drop = 7)
            tile(p, i, 2, 21, 9, 9)
            p.tick(tickAt(i)).overloaded
        }
        assertEquals(listOf(null, null, null, 0L), verdicts)
    }

    @Test
    fun aTileCountsFromItsSecondSample() {
        val p = PageLoad()
        // Tile 1 decodes everything from 2 s; tile 2 stalls and sends its first sample only at 6 s.
        val verdicts = (1..6).map { i ->
            tile(p, i, 1, 11, 60, 60)
            if (i >= 3) tile(p, i, 2, 21, 0, 0, drop = 600)
            p.tick(tickAt(i)).overloaded
        }
        // Tile 2's first sample (6 000) is no interval; from its second (8 000) the page sums 60 of 660: bad 6 500 → 12 500.
        assertEquals(listOf<Long?>(null, null, null, null, null, 0L), verdicts)
    }

    @Test
    fun aNewAttemptStartsItsCountersOver() {
        val p = PageLoad()
        val first = Feed(p, 1, 11)
        (1..3).forEach { i -> first.at(i * 2_000L, rx = 60, dec = 60); p.tick(tickAt(i)) }
        // The new attempt's counters start from 0 again; paired with the old attempt's last sample they would go negative.
        val second = Feed(p, 1, 12)
        val reports = (4..7).map { i -> second.at(i * 2_000L, drop = 120); p.tick(tickAt(i)) }
        assertEquals(listOf(emptyList(), emptyList(), listOf(TileRate(1, 12, 60)), emptyList()), reports.map { it.rates })
        // Its first interval is 8 500 → 10 500; the third bad one ends at 14 500.
        assertEquals(listOf<Long?>(null, null, null, 0L), reports.map { it.overloaded })
    }

    @Test
    fun aForgottenTileLeavesTheSum() {
        fun run(forget: Boolean): Map<Long, Long?> {
            val p = PageLoad()
            val stalled = Feed(p, 1, 11)
            val decoding = Feed(p, 2, 21)
            return (1..7).associate { i ->
                stalled.at(i * 2_000L, drop = 60)
                if (i <= 3) decoding.at(i * 2_000L, rx = 60, dec = 60)
                // Stopped after its sample at 6 000 and before the tick: that last interval must not count.
                if (i == 3 && forget) p.forget(2)
                tickAt(i) to p.tick(tickAt(i)).overloaded
            }.filterValues { it != null }
        }
        assertEquals(mapOf(10_500L to 0L), run(forget = true), "tile 1 alone is bad from 4 500")
        assertEquals(mapOf(12_500L to 0L), run(forget = false), "60 of 120 decoded up to 6 500 is not bad")
    }

    @Test
    fun aTileWithoutADecoderBesideDecodingTilesIsReportedOnce() {
        val p = PageLoad()
        val reports = (1..10).map { i -> tile(p, i, 1, 11, 60, 60); tile(p, i, 2, 21, 60, 0); p.tick(tickAt(i)) }
        assertEquals(listOf(listOf(TileAttempt(2, 21))), reports.map { it.noDecoder }.filter { it.isNotEmpty() })
        assertEquals(listOf(TileAttempt(2, 21)), reports[3].noDecoder, "three intervals without a decoded frame: 2 500 → 8 500")
        assertTrue(reports.all { it.overloaded == null }, "a tile that receives frames but neither decodes nor drops them adds nothing to the page sum")
        // A new attempt of the same tile is judged on its own.
        val second = Feed(p, 2, 22)
        val after = (11..15).map { i -> tile(p, i, 1, 11, 60, 60); second.at(i * 2_000L, rx = 60); p.tick(tickAt(i)).noDecoder }
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf(TileAttempt(2, 22)), emptyList()), after)
    }

    // Final review A.M1: a missing decoder says how its frames went. Received whole and never decoded, alone or beside decoding tiles:
    // a stream no decoder of the phone takes. Dropped while another tile decodes: a decoder the page has no room for.
    @Test
    fun aMissingDecoderSaysWhetherItsFramesWereDroppedBesideADecodingTile() {
        val alone = PageLoad()
        val lone = (1..6).map { i -> tile(alone, i, 1, 11, 60, 0); alone.tick(tickAt(i)) }.single { it.noDecoder.isNotEmpty() }
        assertEquals(listOf(TileAttempt(1, 11)), lone.noDecoder)
        assertEquals(emptySet(), lone.droppedBesideDecoding)

        val whole = PageLoad()
        val received = (1..6).map { i -> tile(whole, i, 1, 11, 60, 60); tile(whole, i, 2, 21, 60, 0); whole.tick(tickAt(i)) }
            .single { it.noDecoder.isNotEmpty() }
        assertEquals(listOf(TileAttempt(2, 21)), received.noDecoder)
        assertEquals(emptySet(), received.droppedBesideDecoding)

        val beside = PageLoad()
        val dropped = (1..6).map { i -> tile(beside, i, 1, 11, 60, 60); tile(beside, i, 2, 21, 0, 0, drop = 60); beside.tick(tickAt(i)) }
            .single { it.noDecoder.isNotEmpty() }
        assertEquals(listOf(TileAttempt(2, 21)), dropped.noDecoder)
        assertEquals(setOf(TileAttempt(2, 21)), dropped.droppedBesideDecoding)

        // A run with a dropped interval in it counts as dropped.
        val mixed = PageLoad()
        val both = (1..6).map { i ->
            tile(mixed, i, 1, 11, 60, 60)
            if (i == 2) tile(mixed, i, 2, 21, 0, 0, drop = 60) else tile(mixed, i, 2, 21, 60, 0)
            mixed.tick(tickAt(i))
        }.single { it.noDecoder.isNotEmpty() }
        assertEquals(setOf(TileAttempt(2, 21)), both.droppedBesideDecoding)
    }

    // A stall: nothing received, every arriving frame dropped. It is an overload, never a missing decoder.
    @Test
    fun aWholePageThatStallsReportsNoDecoderForNoTile() {
        val p = PageLoad()
        val reports = (1..10).map { i -> tile(p, i, 1, 11, 0, 0, drop = 60); tile(p, i, 2, 21, 0, 0, drop = 60); p.tick(tickAt(i)) }
        assertTrue(reports.all { it.noDecoder.isEmpty() })
        assertEquals(listOf(0L), reports.mapNotNull { it.overloaded })
    }

    // Review I1, ruled (a): frames received whole and none decoded is a missing decoder whatever the other tiles do.
    @Test
    fun aLoneTileThatReceivesButNeverDecodesIsReported() {
        val p = PageLoad()
        val reports = (1..10).map { i -> tile(p, i, 1, 11, 60, 0); p.tick(tickAt(i)) }
        assertEquals(listOf(listOf(TileAttempt(1, 11))), reports.map { it.noDecoder }.filter { it.isNotEmpty() })
        assertEquals(listOf(TileAttempt(1, 11)), reports[3].noDecoder, "three intervals: 2 500 → 8 500")
        assertTrue(reports.all { it.overloaded == null })
    }

    @Test
    fun aLoneStalledTileIsNotReportedAsWithoutADecoder() {
        val p = PageLoad()
        val reports = (1..10).map { i -> tile(p, i, 1, 11, 0, 0, drop = 60); p.tick(tickAt(i)) }
        assertTrue(reports.all { it.noDecoder.isEmpty() })
        assertEquals(listOf(0L), reports.mapNotNull { it.overloaded })
    }

    @Test
    fun everyTileOfAPageWithoutADecoderIsReported() {
        val p = PageLoad()
        val reports = (1..6).map { i -> tile(p, i, 1, 11, 60, 0); tile(p, i, 2, 21, 60, 0); p.tick(tickAt(i)).noDecoder }
        assertEquals(listOf(listOf(TileAttempt(1, 11), TileAttempt(2, 21))), reports.filter { it.isNotEmpty() })
        assertEquals(3, reports.indexOfFirst { it.isNotEmpty() })
    }

    @Test
    fun aTileThatReceivesButNeverDecodesBesideAStalledTileIsReported() {
        val p = PageLoad()
        // Re-review R1: no tile decodes, so the page signal answers first (spec 8.5); the missing decoder is not reported in the
        // same tick, which would lower the page's limit twice for one cause. It is judged again after the fuse's hold-off.
        val reports = (1..16).associate { i ->
            tile(p, i, 1, 11, 0, 0, drop = 60)
            tile(p, i, 2, 21, 60, 0)
            val report = p.tick(tickAt(i))
            if (report.overloaded == 0L) p.reset(tickAt(i) + 100)
            tickAt(i) to report
        }
        assertEquals(mapOf(8_500L to 0L, 30_500L to 1L), reports.filterValues { it.overloaded != null }.mapValues { it.value.overloaded })
        assertEquals(mapOf(32_500L to listOf(TileAttempt(2, 21))), reports.filterValues { it.noDecoder.isNotEmpty() }.mapValues { it.value.noDecoder })
        assertTrue(reports.values.none { it.overloaded != null && it.noDecoder.isNotEmpty() })
    }

    // Re-review R4: the received shape counts only without packet loss on that tile, as the page signal does (spec 8.5).
    @Test
    fun aLoneTileWithPacketLossIsNotReportedOnThoseIntervals() {
        val p = PageLoad()
        val one = Feed(p, 1, 11)
        val reports = (1..8).map { i -> one.at(i * 2_000L, rx = 60, lost = if (i == 3) 1 else 0); p.tick(tickAt(i)).noDecoder }
        // The interval ending 6 500 lost a packet: the run starts again there and ends at 12 500, not 8 500.
        assertEquals(listOf(listOf(TileAttempt(1, 11))), reports.filter { it.isNotEmpty() })
        assertEquals(listOf(TileAttempt(1, 11)), reports[5])
        val q = PageLoad()
        (1..10).forEach { i -> tile(q, i, 1, 11, 60, 0, lost = 3); assertEquals(emptyList(), q.tick(tickAt(i)).noDecoder) }
    }

    // The other rule: frames dropped, not received, count as a missing decoder only while another tile decodes in every interval.
    @Test
    fun aTileWithoutADecoderIsReportedOnlyWhileAnotherDecodesInEveryInterval() {
        val p = PageLoad()
        val one = Feed(p, 1, 11)
        val two = Feed(p, 2, 21)
        val reports = (1..8).map { i ->
            one.at(i * 2_000L, rx = 60, dec = if (i == 3) 6 else 60)
            two.at(i * 2_000L, drop = 60)
            p.tick(tickAt(i)).noDecoder
        }
        // Tile 1 decoded 3 frames/s in the interval ending 6 500: tile 2's run starts again from 6 500.
        assertEquals(listOf(listOf(TileAttempt(2, 21))), reports.filter { it.isNotEmpty() })
        assertEquals(listOf(TileAttempt(2, 21)), reports[5])
    }

    // Review M2: phase drift. The decoding tile misses its sample at a tick at which only an uncounted trickle has one.
    @Test
    fun aTickAtWhichOnlyATrickleHasASampleChangesNothing() {
        val p = PageLoad()
        val stalled = Feed(p, 1, 11)
        val trickle = Feed(p, 2, 21)
        val verdicts = (1..6).associate { i ->
            if (i != 3) stalled.at(i * 2_000L, drop = if (i == 4) 120 else 60)
            trickle.at(i * 2_000L, rx = 4, dec = 4)
            tickAt(i) to p.tick(tickAt(i)).overloaded
        }
        // Bad 2 500 → 4 500, nothing to judge at 6 500, bad 6 500 → 8 500: 6 s at 8 500 (with the trickle breaking it: 12 500).
        assertEquals(mapOf(8_500L to 0L), verdicts.filterValues { it != null })

        val q = PageLoad()
        val none = Feed(q, 1, 11)
        val decoding = Feed(q, 2, 21)
        val trickling = Feed(q, 3, 31)
        val reports = (1..6).map { i ->
            none.at(i * 2_000L, drop = 60)
            if (i != 3) decoding.at(i * 2_000L, rx = if (i == 4) 120 else 60, dec = if (i == 4) 120 else 60)
            trickling.at(i * 2_000L, rx = 4, dec = 4)
            q.tick(tickAt(i)).noDecoder
        }
        assertEquals(listOf(TileAttempt(1, 11)), reports[3], "tile 1's run goes on across the tick only the trickle sampled")
    }

    // Re-review R2: a drift tick (only an uncounted tile has a sample) decides nothing, and two in a row end the run.
    @Test
    fun aDriftTickDecidesNothingAndTwoInARowEndTheRun() {
        fun run(missing: Set<Int>): Map<Long, Long> {
            val p = PageLoad()
            val stalled = Feed(p, 1, 11)
            val trickle = Feed(p, 2, 21)
            var owed = 0L
            return (1..9).associate { i ->
                owed += 60
                if (i !in missing) stalled.at(i * 2_000L, drop = owed).also { owed = 0 }
                trickle.at(i * 2_000L, rx = 4, dec = 4)
                tickAt(i) to p.tick(tickAt(i)).overloaded
            }.filterValues { it != null }.mapValues { it.value!! }
        }
        // Bad 2 500 → 6 500, drift at 8 500 (6 s since the run began, but no evidence), bad again at 10 500.
        assertEquals(mapOf(10_500L to 0L), run(missing = setOf(4)))
        // Two drift ticks: the run ends; bad again from 10 500 (covering 6 s of samples), three intervals reach 16 500.
        assertEquals(mapOf(16_500L to 0L), run(missing = setOf(4, 5)))
    }

    // Review M1: the 15 s are measured against the samples, not the tick before them.
    @Test
    fun theHoldOffIsMeasuredFromTheSamplesItJudges() {
        val p = PageLoad()
        p.reset(1_200)
        val verdicts = (1..14).associate { i -> tile(p, i, 1, 11, 0, 0, drop = 60); tickAt(i) to p.tick(tickAt(i)).overloaded }
        // Judged from the interval whose samples start at 18 000 (≥ 16 200), not the one ending 18 500 (samples from 16 000).
        assertEquals(mapOf(24_500L to 1L), verdicts.filterValues { it != null })
        val q = PageLoad()
        q.reset(1_200)
        val reports = (1..14).associate { i -> tile(q, i, 1, 11, 60, 0); tickAt(i) to q.tick(tickAt(i)).noDecoder }
        assertEquals(listOf(24_500L), reports.filterValues { it.isNotEmpty() }.keys.toList(), "a missing decoder waits the same way")
    }

    // The 15 s after a reset hold back the missing-decoder report as well; the measured rate is a measurement and still goes out.
    @Test
    fun theHoldOffAfterAResetCoversAMissingDecoderButNotTheRate() {
        val p = PageLoad()
        p.reset(0)
        val reports = (1..12).associate { i -> tile(p, i, 1, 11, 60, 60); tile(p, i, 2, 21, 60, 0); tickAt(i) to p.tick(tickAt(i)) }
        // First judged interval: 16 500 → 18 500; three of them reach 22 500.
        assertEquals(listOf(22_500L), reports.filterValues { it.noDecoder.isNotEmpty() }.keys.toList())
        assertEquals(listOf(TileRate(1, 11, 30), TileRate(2, 21, 30)), reports.getValue(6_500).rates)
    }

    @Test
    fun theArrivalRateIsReportedAfterTwoIntervalsAndThenOnlyWhenItRises() {
        val p = PageLoad()
        val feed = Feed(p, 1, 11)
        fun interval(i: Int, fps: Long) = feed.at(i * 2_000L, rx = fps * 2, dec = fps * 2).let { p.tick(tickAt(i)).rates }
        assertEquals(emptyList(), interval(1, 60), "a first sample is no interval")
        assertEquals(emptyList(), interval(2, 60), "one interval is not enough")
        assertEquals(listOf(TileRate(1, 11, 60)), interval(3, 60))
        assertEquals(emptyList(), interval(4, 60))
        assertEquals(emptyList(), interval(5, 61))
        assertEquals(emptyList(), interval(6, 61))
        assertEquals(emptyList(), interval(7, 63), "the lower of 61 and 63")
        assertEquals(listOf(TileRate(1, 11, 63)), interval(8, 63))
        assertEquals(emptyList(), interval(9, 30))
        assertEquals(emptyList(), interval(10, 30), "a lower rate is never reported again")
        val next = Feed(p, 1, 12)
        val rates = (11..13).map { i -> next.at(i * 2_000L, rx = 60); p.tick(tickAt(i)).rates }
        assertEquals(listOf(emptyList(), emptyList(), listOf(TileRate(1, 12, 30))), rates, "a new attempt is reported anew")
    }

    @Test
    fun theRateCountsDroppedFramesAndRoundsToTheNearest() {
        val p = PageLoad()
        val feed = Feed(p, 1, 11)
        feed.at(2_000)
        p.tick(2_500)
        feed.at(4_000, rx = 20, drop = 39)
        p.tick(4_500)
        feed.at(6_000, rx = 20, drop = 40)
        assertEquals(listOf(TileRate(1, 11, 30)), p.tick(6_500).rates, "29.5 and 30 → 29.5 → 30")
    }

    @Test
    fun aSingleBurstIntervalReportsNothing() {
        val p = PageLoad()
        val feed = Feed(p, 1, 11)
        val rates = listOf(30L, 30, 30, 45, 30, 30).mapIndexed { index, fps ->
            val i = index + 1
            feed.at(i * 2_000L, rx = fps * 2, dec = fps * 2)
            p.tick(tickAt(i)).rates
        }
        assertEquals(listOf(emptyList(), emptyList(), listOf(TileRate(1, 11, 30)), emptyList(), emptyList(), emptyList()), rates)
    }

    // The engine's 2 s tick and each connection's 2 s stats loop are separate timers: a tick may see no new sample of a tile,
    // and the next one two. The tile is then out of that interval, not "nothing decoded", and Δt comes from the samples.
    @Test
    fun aTickWithoutANewSampleLeavesTheTileOutOfThatInterval() {
        val p = PageLoad()
        val one = Feed(p, 1, 11)
        val two = Feed(p, 2, 21)
        val noDecoder = mutableListOf<TileAttempt>()
        val verdicts = mutableListOf<Long?>()
        val rates = mutableListOf<TileRate>()
        for (i in 1..12) {
            one.at(i * 2_000L, rx = 60, dec = 60)
            // Tile 2 misses every third tick; its next sample covers 4 s.
            if (i % 3 != 0) two.at(i * 2_000L, rx = if (i % 3 == 1 && i > 1) 120 else 60)
            val report = p.tick(tickAt(i))
            noDecoder += report.noDecoder
            verdicts += report.overloaded
            rates += report.rates
        }
        assertEquals(listOf(TileAttempt(2, 21)), noDecoder, "tile 2's run goes on across the ticks it missed")
        assertTrue(verdicts.all { it == null })
        assertEquals(listOf(TileRate(1, 11, 30), TileRate(2, 21, 30)), rates, "4 s of 120 frames is 30 frames per second")
    }

    @Test
    fun aTickWithNoNewSampleAtAllNeitherJudgesNorBreaksTheRun() {
        val p = PageLoad()
        val one = Feed(p, 1, 11)
        val verdicts = mutableListOf<Pair<Long, Long?>>()
        for (i in 1..6) {
            if (i != 3) one.at(i * 2_000L, drop = if (i == 4) 120 else 60)
            verdicts += tickAt(i) to p.tick(tickAt(i)).overloaded
        }
        // Bad 2 500 → 4 500, nothing new at 6 500, bad 6 500 → 8 500 (covering 4 s of samples): 6 s at 8 500.
        assertEquals(listOf(8_500L to 0L), verdicts.filter { it.second != null })
    }

    // Every connection lost after two bad intervals; the tiles stay until the host stops them, and new attempts come later.
    @Test
    fun twoTicksWithoutAnyIntervalEndTheRun() {
        val p = PageLoad()
        val first = Feed(p, 1, 11)
        (1..3).forEach { i -> first.at(i * 2_000L, drop = 60); assertNull(p.tick(tickAt(i)).overloaded) }
        (4..30).forEach { i -> assertNull(p.tick(tickAt(i)).overloaded) }
        val next = Feed(p, 1, 12)
        val verdicts = (31..35).map { i -> next.at(i * 2_000L, drop = 60); p.tick(tickAt(i)).overloaded }
        // Not on the new attempt's first interval (62 500 → 64 500), but after three of its own.
        assertEquals(listOf(null, null, null, 0L, null), verdicts)
    }

    @Test
    fun twoSamplesBetweenTicksMakeOneIntervalFromTheLastTicksSample() {
        val p = PageLoad()
        val one = Feed(p, 1, 11)
        one.at(2_000, rx = 60, dec = 60)
        p.tick(2_500)
        one.at(4_000, rx = 120, dec = 120)
        one.at(4_400, rx = 4, dec = 4)
        p.tick(4_500)
        one.at(6_400, rx = 120, dec = 120)
        // Intervals 2 000 → 4 400 (124 frames in 2.4 s ≈ 51.7) and 4 400 → 6 400 (60): the lower, 52.
        assertEquals(listOf(TileRate(1, 11, 52)), p.tick(6_500).rates)
    }

    @Test
    fun aSampleOlderThanTheLastOneIsIgnored() {
        val p = PageLoad()
        val one = Feed(p, 1, 11)
        one.at(2_000, rx = 60, dec = 60)
        p.tick(2_500)
        one.at(4_000, rx = 60, dec = 60)
        p.sample(1, 11, 3_000, 30, 30, 0, 0)
        p.tick(4_500)
        one.at(6_000, rx = 60, dec = 60)
        assertEquals(listOf(TileRate(1, 11, 30)), p.tick(6_500).rates)
    }

    @Test
    fun aPageWithoutTilesForgetsItsRun() {
        val p = PageLoad()
        val one = Feed(p, 1, 11)
        (1..2).forEach { i -> one.at(i * 2_000L, drop = 60); p.tick(tickAt(i)) }
        p.forget(1)
        p.tick(tickAt(3))
        val again = Feed(p, 1, 12)
        val verdicts = (40..44).map { i -> again.at(i * 2_000L, drop = 60); p.tick(tickAt(i)).overloaded }
        // Not at the new attempt's second tick (as a run carried over 74 s would be), but after three bad intervals of its own.
        assertEquals(listOf(null, null, null, 0L, null), verdicts)
    }

    @Test
    fun theWindowCountsResets() {
        val p = PageLoad()
        assertEquals(0L, p.window)
        assertEquals(1L, p.reset(1_000))
        assertEquals(2L, p.reset(2_000))
        assertEquals(2L, p.window)
    }

    @Test
    fun thePageMeasureHasNoClockNoThreadAndNoAndroid() {
        val candidates = listOf("src/main/java/info/dvkr/screenstream/whep/internal/PageLoad.kt").flatMap { listOf(File(it), File("whep/$it"), File("../whep/$it")) }
        val source = (candidates.firstOrNull { it.exists() } ?: fail("PageLoad.kt not found from ${File("").absolutePath}")).readText()
        listOf("SystemClock", "currentTimeMillis", "nanoTime", "Clock", "Thread", "android.", "kotlinx.coroutines", "synchronized").forEach {
            assertTrue(it !in source, "PageLoad must take time only as input and run on its caller's thread; found $it")
        }
    }
}
