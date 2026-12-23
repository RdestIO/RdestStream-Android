package info.dvkr.screenstream.common.reconnect

import kotlin.math.pow
import kotlin.random.Random

/**
 * Pure backoff policy. [random] is injected so tests are deterministic.
 * Schedule A (TRANSIENT): 1 s base, x1.6, 15 s cap, equal jitter -> [ceiling/2, ceiling].
 * Schedule B (SLOW_RETRY, i.e. auth/TLS/401/403/400/415): 5 s base, x1.6, 30 s cap, never below 5 s,
 * which keeps the authorization hook under two requests per minute per device.
 *
 * [random] is a test-only seam: it stays `private val` and production code must let it default to
 * [Random.Default]. [DEFAULT] is a single instance shared by the :rtsp and :webrtc module HandlerThreads,
 * and a seeded `Random(seed)` is an XorWowRandom, which is not thread-safe.
 */
public class ReconnectPolicy(
    public val config: Config = Config(),
    private val random: Random = Random.Default
) {
    /**
     * Every tunable of the reconnect feature, in one immutable place.
     * [baseMs], [multiplier], [capMs], [slowBaseMs], [slowCapMs] and [slowMinMs] are the only fields [delayMs]
     * reads; the remaining eight belong to consumers, which must take them from `policy.config` instead of
     * re-typing the literal, so every number lives exactly once:
     * [stableResetMs], [blindRetryMs], [kickSettleMs], [kickMinIntervalMs], [abortWatchdogMs] -> the reducer;
     * [abortJoinCapMs], [attemptDeferMs], [udpSuspectWindowMs], [udpStrikeRetractionMs] -> the :rtsp /
     * :webrtc transports.
     */
    public data class Config(
        val baseMs: Long = 1_000,
        val multiplier: Double = 1.6,
        val capMs: Long = 15_000,
        val slowBaseMs: Long = 5_000,
        val slowCapMs: Long = 30_000,
        val slowMinMs: Long = 5_000,
        val stableResetMs: Long = 10_000,
        val blindRetryMs: Long = 15_000,
        val kickSettleMs: Long = 300,
        val kickMinIntervalMs: Long = 2_000,
        val abortJoinCapMs: Long = 3_000,
        val abortWatchdogMs: Long = 4_000,
        val attemptDeferMs: Long = 500,
        // Lower bound 0, not 8_000 (defect D-2): the measured UDP blackhole killed the session
        // 15-72 ms after RECORD, because the first datagram failed locally (PortUnreachableException),
        // and an 8 s lower bound excluded exactly that - the fastest and least ambiguous blackhole -
        // so the sticky UDP->TCP switch never fired and the app looped on UDP forever. The upper
        // bound still separates "a session that never really ran" from a normal stream, and the rule
        // keeps its two-strike and stable-network guards, so a link blip cannot switch the transport.
        val udpSuspectWindowMs: LongRange = 0L..15_000L,
        // How long after a UDP strike a NetworkMonitor transition still retracts it. The
        // ConnectivityManager callback can land AFTER the socket error it caused: the next datagram
        // fails on the removed route within one frame (~10-30 ms) while onLost still has to cross
        // Binder, the events SharedFlow and the module handler queue. 2 s is two orders of magnitude
        // above that hop and still far below the 15 s blind cadence, so it cannot swallow a strike
        // from a later, unrelated failure. See RtspFailureClassifier.retractUdpSuspicion.
        val udpStrikeRetractionMs: Long = 2_000
    )

    /**
     * Never throws: [attempt] is clamped, so a bogus caller cannot kill the module HandlerThread.
     * [cls] is expected to be TRANSIENT or SLOW_RETRY. PERMANENT has no branch of its own and would get a
     * Schedule A delay, but it never reaches here: reducer rule 1 maps a PERMANENT failure to GiveUp plus
     * Idle, with no Schedule at all, from every state - that rule is the only thing enforcing it.
     */
    public fun delayMs(attempt: Int, cls: FailureClass): Long {
        val slow = cls == FailureClass.SLOW_RETRY
        val base = if (slow) config.slowBaseMs else config.baseMs
        val cap = if (slow) config.slowCapMs else config.capMs
        val exponent = (attempt.coerceAtLeast(1) - 1).toDouble()
        val ceiling = minOf(cap.toDouble(), base * config.multiplier.pow(exponent)).toLong().coerceAtLeast(2L)
        val half = ceiling / 2
        val delay = half + random.nextLong(0, half + 1)
        return if (slow) maxOf(delay, config.slowMinMs) else delay
    }

    public companion object {
        public val DEFAULT: ReconnectPolicy = ReconnectPolicy()
    }
}
