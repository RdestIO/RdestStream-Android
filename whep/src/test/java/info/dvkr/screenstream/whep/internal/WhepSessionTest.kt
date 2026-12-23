package info.dvkr.screenstream.whep.internal

import info.dvkr.screenstream.whep.WhepSignaling
import info.dvkr.screenstream.whep.WhepSignalingException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WhepSessionTest {

    private class FakeSignaling(
        private val onExchange: suspend (String) -> String = { "answer" },
        private val onClose: suspend () -> Unit = {}
    ) : WhepSignaling {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val exchangeStarted = CompletableDeferred<Unit>()

        override suspend fun exchange(offerSdp: String): String {
            calls += "exchange"
            exchangeStarted.complete(Unit)
            try {
                return onExchange(offerSdp)
            } catch (cause: CancellationException) {
                calls += "exchange cancelled"
                throw cause
            }
        }

        override suspend fun close() {
            calls += "close"
            onClose()
        }
    }

    @Test
    fun theAnswerIsReturned() {
        runBlocking {
            assertEquals(WhepSession.Outcome.Answer("answer"), WhepSession(FakeSignaling()).exchange("offer"))
        }
    }

    @Test
    fun aServerThatDoesNotAnswerIsRefusedAtTheDeadline() {
        runBlocking {
            val signaling = FakeSignaling(onExchange = { delay(30_000); "late" })
            val started = System.nanoTime()
            val outcome = WhepSession(signaling, exchangeTimeoutMs = 200).exchange("offer")
            assertIs<WhepSession.Outcome.Refused>(outcome)
            assertEquals(null, outcome.status)
            assertEquals(false, outcome.codecMismatch)
            assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000, "the deadline ends the request")
            assertEquals(listOf("exchange", "exchange cancelled"), signaling.calls.toList())
            assertEquals(20_000L, WhepSession.EXCHANGE_TIMEOUT_MS)
        }
    }

    @Test
    fun aRefusalKeepsItsStatusAndCodecMismatch() {
        runBlocking {
            val outcome = WhepSession(FakeSignaling(onExchange = { throw WhepSignalingException(400, true, "codecs") })).exchange("offer")
            assertEquals(400, (outcome as WhepSession.Outcome.Refused).status)
            assertEquals(true, outcome.codecMismatch)
        }
    }

    @Test
    fun anyOtherFailureIsARefusalWithoutStatus() {
        runBlocking {
            listOf<suspend (String) -> String>({ throw IOException("reset") }, { throw CancellationException("inside the request") }).forEach { failure ->
                val outcome = WhepSession(FakeSignaling(onExchange = failure)).exchange("offer")
                assertIs<WhepSession.Outcome.Refused>(outcome)
                assertEquals(null, outcome.status)
                assertEquals(false, outcome.codecMismatch)
            }
        }
    }

    @Test
    fun aCancelledCallerGetsNoOutcome() {
        runBlocking {
            val signaling = FakeSignaling(onExchange = { awaitCancellation() })
            val pending = async { WhepSession(signaling).exchange("offer") }
            signaling.exchangeStarted.await()
            pending.cancel()
            assertFailsWith<CancellationException> { pending.await() }
        }
    }

    @Test
    fun closeDuringTheExchangeCancelsItBeforeEndingTheSession() {
        runBlocking {
            val signaling = FakeSignaling(onExchange = { awaitCancellation() })
            val session = WhepSession(signaling)
            val pending = async { session.exchange("offer") }
            signaling.exchangeStarted.await()
            withTimeout(2_000) { session.close()!!.join() }
            assertEquals(listOf("exchange", "exchange cancelled", "close"), signaling.calls.toList())
            assertIs<WhepSession.Outcome.Refused>(pending.await())
        }
    }

    @Test
    fun theSessionIsClosedOnceAndAnExchangeAfterCloseIsNotSent() {
        runBlocking {
            val signaling = FakeSignaling()
            val session = WhepSession(signaling)
            withTimeout(2_000) { session.close()!!.join() }
            assertNull(session.close())
            assertIs<WhepSession.Outcome.Refused>(session.exchange("offer"))
            assertEquals(listOf("close"), signaling.calls.toList())
        }
    }

    @Test
    fun aCloseThatHangsOrThrowsIsContained() {
        runBlocking {
            val hanging = WhepSession(FakeSignaling(onClose = { awaitCancellation() }), closeTimeoutMs = 200)
            withTimeout(2_000) { hanging.close()!!.join() }
            val throwing = WhepSession(FakeSignaling(onClose = { throw IOException("reset") }))
            withTimeout(2_000) { throwing.close()!!.join() }
            assertEquals(2_000L, WhepSession.CLOSE_TIMEOUT_MS)
        }
    }
}
