package info.dvkr.screenstream.whep.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DecodeHealthTest {

    @Test
    fun aSmoothStreamIsHealthy() {
        val h = DecodeHealth()
        (0..10).forEach { i -> assertEquals(DecodeVerdict.OK, h.sample(i * 2_000L, i * 60L, i * 60L)) }
    }

    @Test
    fun nothingDecodedWhileFramesArriveMeansNoDecoder() {
        val h = DecodeHealth()
        val v = (0..3).map { i -> h.sample(i * 2_000L, i * 60L, 0L) }
        assertEquals(listOf(DecodeVerdict.OK, DecodeVerdict.OK, DecodeVerdict.OK, DecodeVerdict.NO_DECODER), v)
    }

    @Test
    fun decodingBelowHalfTheArrivalRateForTheWholeWindowIsOverload() {
        val h = DecodeHealth()
        val v = (0..5).map { i -> h.sample(i * 2_000L, i * 60L, i * 20L) }
        assertEquals(DecodeVerdict.OVERLOADED, v.last())
        assertTrue(v.dropLast(1).all { it == DecodeVerdict.OK })
    }

    @Test
    fun aShortDipIsNotOverload() {
        val h = DecodeHealth()
        var dec = 0L
        (1..10).forEach { i ->
            dec += if (i in 3..4) 20 else 60
            assertEquals(DecodeVerdict.OK, h.sample(i * 2_000L, i * 60L, dec))
        }
    }

    @Test
    fun noArrivingFramesIsNotADecoderProblem() {
        val h = DecodeHealth()
        (0..10).forEach { i -> assertEquals(DecodeVerdict.OK, h.sample(i * 2_000L, 0L, 0L)) }
    }

    @Test
    fun aTrickleBelowTheMinimumRateIsNotADecoderProblem() {
        val h = DecodeHealth()
        (0..10).forEach { i -> assertEquals(DecodeVerdict.OK, h.sample(i * 2_000L, i * 8L, 0L)) }
    }
}
