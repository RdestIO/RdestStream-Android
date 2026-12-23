package info.dvkr.screenstream.upload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.security.MessageDigest
import java.time.ZoneId
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UploadTransferTest {

    private companion object {
        val BYTES = ByteArray(20) { it.toByte() }
        const val NAME = "RdestStream_20261206_215803.mp4"
        val ZONE: ZoneId = ZoneId.of("Europe/Warsaw")
    }

    private var server = FakeServer()
    private var source = FakeSource(BYTES)
    private var sleeps = mutableListOf<Long>()
    private var confirmed = mutableListOf<Triple<String, Long, Long>>()
    private var go: suspend () -> Boolean = { true }

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    private fun reset() {
        server = FakeServer(); source = FakeSource(BYTES); sleeps = mutableListOf(); confirmed = mutableListOf(); go = { true }
    }

    private fun record() = UploadRecord("s1", NAME, 20, "content://t/d/1", UploadOrigin.MANUAL, UploadStatus.QUEUED, 1)

    private fun transfer() = UploadTransfer(server, source, ZONE, sleep = { sleeps.add(it) }, listener = object : UploadTransfer.Listener {
        override suspend fun onConfirmed(uploadId: String, chunkMaxBytes: Long, receivedBytes: Long) {
            confirmed.add(Triple(uploadId, chunkMaxBytes, receivedBytes))
        }

        override fun onSending(receivedBytes: Long, chunkSentBytes: Long) = Unit
        override suspend fun shouldContinue(): Boolean = go()
    })

    @Test fun uploadsInServerSizedChunksAndCompletes() = runBlocking {
        assertEquals(TransferOutcome.Sent, transfer().run(record()))
        assertEquals(listOf("create", "put u1 0+8", "put u1 8+8", "put u1 16+4", "complete u1"), server.log)
        assertEquals(FakeServer.Created(record().key.clientId(), NAME, 20, "2026-12-06T21:58:03+01:00", 600_000), server.created.single())
        assertEquals(Triple("u1", 8L, 20L), confirmed.last()); assertTrue(server.entry("u1")!!.complete)
    }

    @Test fun resumesFromTheServersCountNotTheLocalOne() = runBlocking {
        server.seed("u1", record().key.clientId(), BYTES.copyOf(16))
        assertEquals(TransferOutcome.Sent, transfer().run(record().copy(uploadId = "u1", chunkMaxBytes = 8, receivedBytes = 0)))
        assertEquals(listOf("status u1", "put u1 16+4", "complete u1"), server.log)
    }

    @Test fun aVanishedServerEntryStartsOverWithTheSameClientId() = runBlocking {
        assertEquals(TransferOutcome.Sent, transfer().run(record().copy(uploadId = "u9", chunkMaxBytes = 8, receivedBytes = 16)))
        assertEquals(listOf("status u9", "create", "put u1 0+8"), server.log.take(3)); assertEquals(record().key.clientId(), server.created.single().clientId)
    }

    @Test fun aCompleteOnAVanishedEntryStartsOverWithTheSameClientId() = runBlocking {
        server.fail("complete", UploadApiError.NotFound())   // evicted between the last chunk and complete
        assertEquals(TransferOutcome.Sent, transfer().run(record()))
        assertEquals(listOf("complete u1", "create", "complete u1"), server.log.takeLast(3))
        assertEquals(listOf(record().key.clientId()), server.created.map { it.clientId }.distinct())
    }

    @Test fun anUploadTheServerAlreadyHasIsSentWithoutBytes() = runBlocking {
        server.seed("u1", record().key.clientId(), BYTES, complete = true)
        assertEquals(TransferOutcome.Sent, transfer().run(record())); assertEquals(listOf("create"), server.log)
    }

    @Test fun everythingReceivedGoesStraightToComplete() = runBlocking {
        server.seed("u1", record().key.clientId(), BYTES)
        assertEquals(TransferOutcome.Sent, transfer().run(record().copy(uploadId = "u1", chunkMaxBytes = 8)))
        assertEquals(listOf("status u1", "complete u1"), server.log)
    }

    @Test fun aChunkRefusedWithTheFullSizeGoesToComplete() = runBlocking {
        server.seed("u1", record().key.clientId(), BYTES.copyOf(16)); server.failAfter("put", UploadApiError.OffsetMismatch(20))
        assertEquals(TransferOutcome.Sent, transfer().run(record().copy(uploadId = "u1", chunkMaxBytes = 8)))
        assertEquals(listOf("status u1", "put u1 16+4", "complete u1"), server.log)
    }

    @Test fun anOffsetMismatchContinuesFromTheServersCount() = runBlocking {
        server.failAfter("put", UploadApiError.OffsetMismatch(8))   // the chunk was stored, the answer that arrived is a 409 with the count
        assertEquals(TransferOutcome.Sent, transfer().run(record()))
        assertEquals(listOf("put u1 0+8", "put u1 8+8", "put u1 16+4"), server.log.filter { it.startsWith("put") })
    }

    @Test fun completeWithMissingBytesContinuesTheUpload() = runBlocking {
        server.truncateOnNextComplete(12)
        assertEquals(TransferOutcome.Sent, transfer().run(record()))
        assertEquals(listOf("complete u1", "put u1 12+8", "complete u1"), server.log.takeLast(3))
    }

    @Test fun aTransientFailureWaitsResyncsAndTheCounterResetsOnProgress() = runBlocking {
        server.fail("put", UploadApiError.Transient("timeout")); server.failOn("put", 3, UploadApiError.Transient("timeout"))
        assertEquals(TransferOutcome.Sent, transfer().run(record())); assertEquals(listOf(5_000L, 5_000L), sleeps)
        assertEquals(2, server.log.count { it == "status u1" })
    }

    @Test fun rateLimitWaitsAtLeastRetryAfter() = runBlocking {
        server.fail("create", UploadApiError.Transient("rate_limited", retryAfterMs = 60_000)); transfer().run(record()); assertEquals(listOf(60_000L), sleeps)
    }

    @Test fun fiveFailuresInARowHandOverToWorkManager() = runBlocking {
        repeat(6) { server.fail("create", UploadApiError.Transient("503")) }
        assertEquals(TransferOutcome.Retry, transfer().run(record())); assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L), sleeps)
    }

    @Test fun aFileThatChangesDuringTheUploadFailsAndDeletesTheServerEntry() = runBlocking {
        source.sizeAfterFirstRead = 21
        assertEquals(TransferOutcome.Failed(UploadFailure.FILE_CHANGED, ""), transfer().run(record()))
        assertEquals(listOf("create", "put u1 0+8", "delete u1"), server.log)
    }

    @Test fun aFileGoneBeforeTheStartFailsWithoutAServerCall() = runBlocking {
        source.gone = true
        assertEquals(TransferOutcome.Failed(UploadFailure.FILE_CHANGED, ""), transfer().run(record())); assertTrue(server.log.isEmpty())
    }

    @Test fun serverRejectionsAreFinal() = runBlocking {
        server.fail("put", UploadApiError.Rejected(UploadFailure.SERVER_FULL, "insufficient_storage"))
        assertEquals(TransferOutcome.Failed(UploadFailure.SERVER_FULL, "insufficient_storage"), transfer().run(record()))
        assertTrue(sleeps.isEmpty()); assertFalse(server.log.any { it.startsWith("delete") })
    }

    @Test fun aChecksumMismatchIsFinalAndTheServerAlreadyDroppedTheEntry() = runBlocking {
        server.corruptOnStore = true
        assertEquals(UploadFailure.CHECKSUM_MISMATCH, (transfer().run(record()) as TransferOutcome.Failed).failure)
        assertNull(server.entry("u1")); assertFalse(server.log.any { it.startsWith("delete") })
    }

    @Test fun aLostCompleteAnswerIsCheckedWithStatus() = runBlocking {
        server.failAfter("complete", UploadApiError.Transient("reset")); assertEquals(TransferOutcome.Sent, transfer().run(record()))
        assertEquals(listOf("complete u1", "status u1"), server.log.takeLast(2))
    }

    @Test fun unauthorizedAndUnsupportedEndTheRun() = runBlocking {
        server.fail("put", UploadApiError.Unauthorized()); assertEquals(TransferOutcome.Unauthorized, transfer().run(record()))
        reset(); server.fail("create", UploadApiError.NotSupported(405)); assertEquals(TransferOutcome.NotSupported, transfer().run(record()))
    }

    @Test fun aCancelledOrIneligibleItemStopsBeforeTheNextRequest() = runBlocking {
        go = { server.log.none { it.startsWith("put") } }
        assertEquals(TransferOutcome.Stopped, transfer().run(record())); assertEquals(listOf("create", "put u1 0+8"), server.log)
    }

    @Test fun aWorkManagerStopIsCancellationNotAFailure() = runBlocking {
        server.fail("put", CancellationException("stopped")); assertFailsWith<CancellationException> { transfer().run(record()) }; assertTrue(sleeps.isEmpty())
    }

    @Test fun nonsenseFromAForeignServerCannotLoop() = runBlocking {
        server.chunkMax = 0; source.bytes = ByteArray(70 * 1024)
        assertEquals(TransferOutcome.Sent, transfer().run(record().copy(sizeBytes = 70L * 1024)))
        assertEquals(listOf("put u1 0+65536", "put u1 65536+6144"), server.log.filter { it.startsWith("put") })
        reset(); server.fail("put", UploadApiError.OffsetMismatch(21))
        assertEquals(TransferOutcome.Failed(UploadFailure.UNEXPECTED, "received_bytes > size_bytes"), transfer().run(record()))
    }

    @Test fun aReadErrorKeepsTheServerEntryForARetry() = runBlocking {
        source.onRead = { if (it == 8L) throw UploadSourceException("read: I/O error") }
        val outcome = transfer().run(record())
        assertEquals(TransferOutcome.Failed(UploadFailure.UNEXPECTED, "read: I/O error"), outcome); assertEquals(listOf("create", "put u1 0+8"), server.log)
        val (id, chunkMax, received) = confirmed.last()
        val kept = UploadRecords(listOf(record())).progress(record().key, id, chunkMax, received)
            .failed(record().key, (outcome as TransferOutcome.Failed).failure, outcome.detail).find(record().key)!!
        assertEquals("u1", kept.uploadId); assertEquals(8L, kept.receivedBytes)
    }

    @Test fun aFileTheProviderCannotAnswerForKeepsTheServerEntry() = runBlocking {
        server.seed("u1", record().key.clientId(), BYTES.copyOf(8)); source.unreadable = true
        val outcome = transfer().run(record().copy(uploadId = "u1", chunkMaxBytes = 8, receivedBytes = 8))
        assertEquals(UploadFailure.UNEXPECTED, (outcome as TransferOutcome.Failed).failure); assertNotNull(server.entry("u1")); assertTrue(server.log.isEmpty())
    }

    @Test fun aFileDeletedDuringTheUploadFailsAndDeletesTheServerEntry() = runBlocking {
        source.onRead = { if (it == 8L) source.gone = true }
        assertEquals(TransferOutcome.Failed(UploadFailure.FILE_CHANGED, ""), transfer().run(record()))
        assertEquals(listOf("create", "put u1 0+8", "delete u1"), server.log)
    }

    @Test fun aFileShorterAtTheReadFailsAndDeletesTheServerEntry() = runBlocking {
        source.onRead = { if (it == 8L) source.bytes = BYTES.copyOf(12) }
        assertEquals(TransferOutcome.Failed(UploadFailure.FILE_CHANGED, ""), transfer().run(record()))
        assertEquals(listOf("create", "put u1 0+8", "delete u1"), server.log)
    }

    @Test fun aServerStuckAtOneOffsetEndsTheRunForWorkManager() = runBlocking {
        repeat(6) { server.fail("put", UploadApiError.OffsetMismatch(0)) }
        assertEquals(TransferOutcome.Retry, transfer().run(record())); assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L), sleeps)
        assertEquals(6, server.log.count { it.startsWith("put") }); assertEquals("put u1 0+8", server.log.last())
    }

    @Test fun chunksAcceptedWithoutGrowingTheCountEndTheRunForWorkManager() = runBlocking {
        server.discardChunks = true
        assertEquals(TransferOutcome.Retry, transfer().run(record())); assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L), sleeps)
        assertEquals(6, server.log.count { it.startsWith("put") }); assertEquals("put u1 0+8", server.log.last())
    }

    @Test fun anEntryThatVanishesAfterEveryCreateEndsTheRunForWorkManager() = runBlocking {
        repeat(6) { server.fail("put", UploadApiError.NotFound()) }
        assertEquals(TransferOutcome.Retry, transfer().run(record())); assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L), sleeps)
        assertEquals(6, server.log.count { it == "create" }); assertEquals("put u1 0+8", server.log.last())
    }

    @Test fun progressBetweenStallsResetsTheCount() = runBlocking {
        (1..5).forEach { server.failOn("put", it, UploadApiError.OffsetMismatch(0)) }
        (7..11).forEach { server.failOn("put", it, UploadApiError.OffsetMismatch(8)) }
        assertEquals(TransferOutcome.Sent, transfer().run(record()))
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L).let { it + it }, sleeps)
    }

    @Test fun aServerThatAlternatesBetweenTwoOffsetsEndsTheRunForWorkManager() = runBlocking {
        (2..40).forEach { server.failOn("put", it, UploadApiError.OffsetMismatch(if (it % 2 == 0) 10 else 8)) }   // put@8 → 409(10), put@10 → 409(8)
        assertEquals(TransferOutcome.Retry, transfer().run(record())); assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L), sleeps)
        assertEquals("put u1 10+8", server.log.last())
    }

    @Test fun aLinkThatDropsEveryChunkAfterStoringPartOfItStillFinishes() = runBlocking {
        server.dropChunksAfter = 3
        assertEquals(TransferOutcome.Sent, transfer().run(record())); assertEquals(List(7) { 5_000L }, sleeps)
        assertEquals(listOf("put u1 0+8", "put u1 3+8", "put u1 6+8", "put u1 9+8", "put u1 12+8", "put u1 15+5", "put u1 18+2"), server.log.filter { it.startsWith("put") })
    }

    @Test fun anUnansweredSizeQueryMidUploadKeepsTheServerEntry() = runBlocking {
        go = { source.unreadable = server.log.any { it.startsWith("put") }; true }
        val outcome = transfer().run(record()) as TransferOutcome.Failed
        assertEquals(UploadFailure.UNEXPECTED, outcome.failure); assertEquals(listOf("create", "put u1 0+8"), server.log)
        val (id, chunkMax, received) = confirmed.last()
        val kept = UploadRecords(listOf(record())).progress(record().key, id, chunkMax, received)
            .failed(record().key, outcome.failure, outcome.detail).find(record().key)!!
        assertEquals("u1", kept.uploadId); assertEquals(8L, kept.receivedBytes)
    }

    @Test fun nextChunkLengthHandlesFilesOverTwoGiB() {
        val gib = 1L shl 30
        assertEquals(8_388_608, UploadTransfer.nextChunkLength(0, 3 * gib, 8_388_608)); assertEquals(10, UploadTransfer.nextChunkLength(3 * gib - 10, 3 * gib, 8_388_608))
        assertEquals(65_536, UploadTransfer.nextChunkLength(0, 1_000_000, 0)); assertEquals(67_108_864, UploadTransfer.nextChunkLength(0, 1L shl 40, 1L shl 40))
    }
}

private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** In-memory server with the contract's rules: create is idempotent per client id (a known complete entry answers
 *  complete), ids are u1, u2…, a chunk is appended only at offset == received (else OffsetMismatch(received)), a chunk
 *  to a complete entry answers OffsetMismatch(size), complete checks size (else OffsetMismatch(received)) and SHA-256
 *  (else Rejected CHECKSUM_MISMATCH and the entry is removed). Chunk length is not checked against chunkMax.
 *  Every call is logged as "create" | "status u1" | "put u1 0+8" | "complete u1" | "delete u1".
 *  fail(op, e): the next not yet failed call of op throws e without effect (calls queue up); failOn(op, n, e): the n-th
 *  call of op does; failAfter(op, e): the next call of op takes effect and then throws e (a lost answer);
 *  corruptOnStore: stored bytes have their first byte flipped; truncateOnNextComplete(n): the next complete first cuts
 *  the entry back to n bytes (a server that lost its tail).
 *  discardChunks: a chunk is answered with the unchanged count and not stored; dropChunksAfter = n: a chunk stores its
 *  first n bytes and its answer is lost (Transient). A call past the 1000th fails the test (a transfer that loops). */
private class FakeServer(var chunkMax: Long = 8) : UploadService {
    data class Created(val clientId: String, val fileName: String, val size: Long, val start: String, val durationMs: Long)
    class Entry(val id: String, val clientId: String, val size: Long, var bytes: ByteArray, var complete: Boolean)

    val log = mutableListOf<String>(); val created = mutableListOf<Created>(); var corruptOnStore = false; var discardChunks = false
    var dropChunksAfter: Int? = null

    private val entries = LinkedHashMap<String, Entry>()
    private var nextId = 1
    private val calls = mutableMapOf<String, Int>()
    private val failures = mutableMapOf<String, ArrayDeque<Throwable>>()
    private val failuresOn = mutableMapOf<Pair<String, Int>, Throwable>()
    private val failuresAfter = mutableMapOf<String, ArrayDeque<Throwable>>()
    private var truncateTo: Int? = null

    fun entry(id: String): Entry? = entries[id]

    fun seed(id: String, clientId: String, bytes: ByteArray, size: Long = 20, complete: Boolean = false) {
        entries[id] = Entry(id, clientId, size, bytes.copyOf(), complete)
    }

    fun fail(op: String, e: Throwable) { failures.getOrPut(op) { ArrayDeque() }.addLast(e) }
    fun failOn(op: String, n: Int, e: Throwable) { failuresOn[op to n] = e }
    fun failAfter(op: String, e: Throwable) { failuresAfter.getOrPut(op) { ArrayDeque() }.addLast(e) }
    fun truncateOnNextComplete(n: Int) { truncateTo = n }

    override suspend fun create(clientId: String, fileName: String, sizeBytes: Long, start: String, durationMs: Long): UploadCreated =
        call("create", "create") {
            created += Created(clientId, fileName, sizeBytes, start, durationMs)
            val entry = entries.values.firstOrNull { it.clientId == clientId }
                ?: Entry(newId(), clientId, sizeBytes, ByteArray(0), complete = false).also { entries[it.id] = it }
            UploadCreated(entry.id, entry.complete, entry.bytes.size.toLong(), chunkMax)
        }

    override suspend fun status(uploadId: String): UploadEntry = call("status", "status $uploadId") {
        val entry = entries[uploadId] ?: throw UploadApiError.NotFound()
        UploadEntry(entry.id, entry.complete, entry.bytes.size.toLong(), entry.size)
    }

    override suspend fun putChunk(uploadId: String, offset: Long, bytes: ByteArray, onSent: (Long) -> Unit): Long =
        call("put", "put $uploadId $offset+${bytes.size}") {
            val entry = entries[uploadId] ?: throw UploadApiError.NotFound()
            if (entry.complete) throw UploadApiError.OffsetMismatch(entry.size)
            if (offset != entry.bytes.size.toLong()) throw UploadApiError.OffsetMismatch(entry.bytes.size.toLong())
            if (discardChunks) return@call entry.bytes.size.toLong()
            dropChunksAfter?.let { n ->
                entry.bytes += bytes.copyOf(minOf(n, bytes.size))
                throw UploadApiError.Transient("connection reset")
            }
            val stored = bytes.copyOf()
            if (corruptOnStore && stored.isNotEmpty()) stored[0] = (stored[0].toInt() xor 0xFF).toByte()
            entry.bytes += stored
            onSent(bytes.size.toLong())
            entry.bytes.size.toLong()
        }

    override suspend fun complete(uploadId: String, sha256: String): Unit = call("complete", "complete $uploadId") {
        val entry = entries[uploadId] ?: throw UploadApiError.NotFound()
        truncateTo?.let { entry.bytes = entry.bytes.copyOf(it); truncateTo = null }
        if (entry.bytes.size.toLong() != entry.size) throw UploadApiError.OffsetMismatch(entry.bytes.size.toLong())
        if (sha256Hex(entry.bytes) != sha256) {
            entries.remove(uploadId)
            throw UploadApiError.Rejected(UploadFailure.CHECKSUM_MISMATCH, "checksum_mismatch")
        }
        entry.complete = true
    }

    override suspend fun delete(uploadId: String): Unit = call("delete", "delete $uploadId") {
        entries.remove(uploadId)
    }

    private fun newId(): String {
        while ("u$nextId" in entries) nextId++
        return "u${nextId++}"
    }

    /** Logs the call, then throws a planned failure without effect, or runs [effect] and throws a planned lost answer. */
    private inline fun <T> call(op: String, line: String, effect: () -> T): T {
        check(log.size < 1_000) { "runaway transfer: ${log.takeLast(3)}" }
        log += line
        val n = (calls[op] ?: 0) + 1
        calls[op] = n
        (failuresOn.remove(op to n) ?: failures[op]?.removeFirstOrNull())?.let { throw it }
        val result = effect()
        failuresAfter[op]?.removeFirstOrNull()?.let { throw it }
        return result
    }
}

/** gone: currentSize() is null and read() throws; sizeAfterFirstRead: currentSize() reports it once read() ran once;
 *  unreadable: currentSize() and read() throw (the provider cannot answer: a revoked grant, a dead provider process);
 *  onRead(offset) runs first in every read(). */
private class FakeSource(var bytes: ByteArray, var duration: Long? = 600_000) : UploadSource {
    var gone = false; var sizeAfterFirstRead: Long? = null; var unreadable = false; var onRead: (Long) -> Unit = {}
    private var reads = 0

    override suspend fun currentSize(): Long? = when {
        unreadable -> throw UploadSourceException("currentSize: no answer")
        gone -> null
        reads > 0 && sizeAfterFirstRead != null -> sizeAfterFirstRead
        else -> bytes.size.toLong()
    }

    override suspend fun read(offset: Long, length: Int): ByteArray {
        onRead(offset)
        if (unreadable || gone || offset + length > bytes.size) throw UploadSourceException("no $length bytes at $offset")
        reads++
        return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
    }

    override suspend fun sha256(): String {
        if (gone) throw UploadSourceException("gone")
        return sha256Hex(bytes)
    }

    override suspend fun durationMs(): Long? = duration
}
