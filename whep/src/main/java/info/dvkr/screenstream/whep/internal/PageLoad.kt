package info.dvkr.screenstream.whep.internal

import kotlin.math.roundToInt

internal data class TileAttempt(val tile: Long, val attempt: Long)

internal data class TileRate(val tile: Long, val attempt: Long, val fps: Int)

/**
 * One [PageLoad.tick]: [overloaded] is the window decided, null without a decision. [droppedBesideDecoding]: the attempts of
 * [noDecoder] whose run had an interval of frames dropped beside a decoding tile; the others received their frames whole.
 */
internal data class LoadReport(
    val overloaded: Long?,
    val noDecoder: List<TileAttempt>,
    val rates: List<TileRate>,
    val droppedBesideDecoding: Set<TileAttempt> = emptySet()
)

/**
 * The grid's load measure for the whole page (task 0, E2, E3, E5; spec 8.2, 8.5), from cumulative `inbound-rtp` video
 * counters of each tile attempt. Times are the caller's, in ms; one caller at a time.
 *
 * An interval runs from the previous [tick] to this one. A tile is in it when its latest sample is newer than the one it
 * had at the previous tick, both of the same attempt; its Δ and Δt come from those two samples. Arrival = Δ(received +
 * dropped) / Δt; a tile is counted when its arrival is at least [minTileFps]. A tick at which no tile has a newer sample
 * is no interval and changes nothing: the engine's tick and each connection's stats loop are separate 2 s timers, and the
 * next sample covers the time. Two such ticks in a row, or a tick without tiles, end the overload run: a gap that long
 * is not phase drift, and a run carried over it would decide on the first interval after it.
 *
 * - **Overloaded:** an interval is bad when the counted tiles decoded fewer than [overloadRatio] of their decoded +
 *   dropped frames and no tile in it lost a packet; one without a counted tile, or with a loss, ends the run, except a
 *   tick at which only uncounted tiles have a new sample while a tile counted in the previous interval has none (phase
 *   drift again): it decides nothing and counts like a tick without a sample. Every interval bad for [windowMs] →
 *   [window], once per window.
 * - **No decoder:** a counted tile that decoded nothing in each interval for [noDecodeMs], when in each of them either it
 *   received at least [minTileFps] and lost no packet, or another counted tile decoded at least [minTileFps]; once per
 *   attempt. Frames received whole and never decoded are a missing decoder whatever the other tiles do: a stall drops
 *   the arriving frames, so its received count is 0 (task 0, E1, E3). Frames dropped by a tile beside a decoding one are
 *   one too, and a run with such an interval is reported as dropped ([LoadReport.droppedBesideDecoding]). An interval in
 *   which the tile received less (or lost a packet) and the other counted tiles decoded less ends its run (the whole page
 *   stalls); one without another counted tile in which the tile received less leaves it as
 *   it is. A tick that decides an overload reports no missing decoder: one cause, one decision (spec 8.5); the tile is
 *   judged again after the hold-off that follows.
 * - **Rates:** the lower of a tile's arrivals in its last two intervals, rounded; reported after the attempt's second
 *   interval, then only when at least 2 above the attempt's last report.
 *
 * After [reset] nothing is judged for [holdOffMs]: an interval holding a sample taken earlier counts toward neither an
 * overload nor a missing decoder, by either rule. Rates are reported meanwhile.
 */
internal class PageLoad(
    private val windowMs: Long = 6_000,
    private val holdOffMs: Long = 15_000,
    private val minTileFps: Double = 5.0,
    private val overloadRatio: Double = 0.5,
    private val noDecodeMs: Long = 6_000
) {
    /** The load window: 0 at first, one more with each [reset]. */
    var window: Long = 0
        private set

    private class Counters(val atMs: Long, val received: Long, val decoded: Long, val dropped: Long, val lost: Long)

    private class TileLoad(val attempt: Long) {
        var latest: Counters? = null
        var base: Counters? = null
        var lastArrivalFps: Double? = null
        var reportedFps: Int? = null
        var noDecodeSinceMs: Long? = null
        var noDecodeDropped = false
        var noDecoderReported = false
    }

    private class Interval(
        val tile: Long, val load: TileLoad, val fromMs: Long, val decoded: Long, val dropped: Long, val lost: Long,
        val arrivalFps: Double, val receivedFps: Double, val decodedFps: Double
    )

    private val tiles = LinkedHashMap<Long, TileLoad>()
    private var lastTickMs: Long? = null
    private var idleTicks = 0
    private var countedLast: Set<Long> = emptySet()
    private var runSinceMs: Long? = null
    private var reportedInWindow = false
    private var judgedFromMs = Long.MIN_VALUE

    /** A sample of another attempt replaces the tile's counters; one not newer than the tile's latest is ignored. */
    fun sample(tile: Long, attempt: Long, atMs: Long, received: Long, decoded: Long, dropped: Long, lost: Long) {
        val load = tiles[tile]?.takeIf { it.attempt == attempt } ?: TileLoad(attempt).also { tiles[tile] = it }
        if (load.latest?.let { atMs <= it.atMs } == true) return
        load.latest = Counters(atMs, received, decoded, dropped, lost)
    }

    fun forget(tile: Long) {
        tiles.remove(tile)
    }

    fun tick(atMs: Long): LoadReport {
        val startMs = lastTickMs
        lastTickMs = atMs
        val intervals = tiles.mapNotNull { (tile, load) -> next(tile, load) }
        if (startMs == null || intervals.isEmpty()) {
            if (tiles.isEmpty() || ++idleTicks >= 2) runSinceMs = null
            return LoadReport(null, emptyList(), emptyList())
        }
        val judged = intervals.all { it.fromMs >= judgedFromMs }
        val overloaded = overloaded(intervals, startMs, atMs, judged)
        val noDecoder = noDecoder(intervals, startMs, atMs, judged, reports = overloaded == null)
        val dropped = noDecoder.filterTo(HashSet()) { attempt -> tiles[attempt.tile]?.noDecodeDropped == true }
        return LoadReport(overloaded, noDecoder, rates(intervals), dropped)
    }

    /** Starts window `window + 1` and returns it; nothing is judged for [holdOffMs] from [atMs]. */
    fun reset(atMs: Long): Long {
        window += 1
        runSinceMs = null
        reportedInWindow = false
        judgedFromMs = atMs + holdOffMs
        return window
    }

    private fun next(tile: Long, load: TileLoad): Interval? {
        val latest = load.latest ?: return null
        val base = load.base
        load.base = latest
        if (base == null || latest.atMs <= base.atMs) return null
        val seconds = (latest.atMs - base.atMs) / 1_000.0
        val received = latest.received - base.received
        val decoded = latest.decoded - base.decoded
        val dropped = latest.dropped - base.dropped
        return Interval(
            tile, load, fromMs = base.atMs, decoded, dropped, lost = (latest.lost - base.lost).coerceAtLeast(0),
            arrivalFps = (received + dropped) / seconds, receivedFps = received / seconds, decodedFps = decoded / seconds
        )
    }

    private fun overloaded(intervals: List<Interval>, startMs: Long, atMs: Long, judged: Boolean): Long? {
        val counted = intervals.filter { it.arrivalFps >= minTileFps }
        val lost = intervals.sumOf { it.lost } > 0
        val drift = !lost && counted.isEmpty() && countedLast.any { tile -> tiles.containsKey(tile) && intervals.none { it.tile == tile } }
        if (drift) {
            if (++idleTicks >= 2) runSinceMs = null
            return null
        }
        idleTicks = 0
        val bad = judged && counted.isNotEmpty() && !lost &&
            counted.sumOf { it.decoded } < overloadRatio * counted.sumOf { it.decoded + it.dropped }
        runSinceMs = if (bad) runSinceMs ?: startMs else null
        countedLast = counted.mapTo(HashSet()) { it.tile }
        val since = runSinceMs ?: return null
        if (reportedInWindow || atMs - since < windowMs) return null
        reportedInWindow = true
        return window
    }

    private fun noDecoder(intervals: List<Interval>, startMs: Long, atMs: Long, judged: Boolean, reports: Boolean): List<TileAttempt> {
        val reported = mutableListOf<TileAttempt>()
        for (interval in intervals) {
            val load = interval.load
            val others = intervals.filter { it !== interval && it.arrivalFps >= minTileFps }
            val receivedWhole = interval.receivedFps >= minTileFps
            val evidence = when {
                !judged || interval.arrivalFps < minTileFps || interval.decoded > 0 -> false
                receivedWhole && interval.lost == 0L -> true
                others.any { it.decodedFps >= minTileFps } -> true
                receivedWhole -> false
                others.isEmpty() -> null
                else -> false
            }
            when (evidence) {
                false -> load.noDecodeSinceMs = null
                null -> Unit
                true -> {
                    val whole = receivedWhole && interval.lost == 0L
                    load.noDecodeDropped = (load.noDecodeSinceMs != null && load.noDecodeDropped) || !whole
                    val since = load.noDecodeSinceMs ?: startMs.also { load.noDecodeSinceMs = it }
                    if (reports && !load.noDecoderReported && atMs - since >= noDecodeMs) {
                        load.noDecoderReported = true
                        reported += TileAttempt(interval.tile, load.attempt)
                    }
                }
            }
        }
        return reported
    }

    private fun rates(intervals: List<Interval>): List<TileRate> = intervals.mapNotNull { interval ->
        val load = interval.load
        val previous = load.lastArrivalFps
        load.lastArrivalFps = interval.arrivalFps
        if (previous == null) return@mapNotNull null
        val sustained = minOf(previous, interval.arrivalFps).roundToInt()
        if (load.reportedFps?.let { sustained < it + 2 } == true) return@mapNotNull null
        load.reportedFps = sustained
        TileRate(interval.tile, load.attempt, sustained)
    }
}
