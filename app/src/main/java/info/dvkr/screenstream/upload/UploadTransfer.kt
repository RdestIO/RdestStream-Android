package info.dvkr.screenstream.upload

import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.recording.RecordingFileName
import kotlinx.coroutines.CancellationException
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal sealed interface TransferOutcome {
    data object Sent : TransferOutcome
    data class Failed(val failure: UploadFailure, val detail: String) : TransferOutcome

    /** The in-run retries are used up; WorkManager's backoff takes over. */
    data object Retry : TransferOutcome
    data object Unauthorized : TransferOutcome
    data object NotSupported : TransferOutcome

    /** [UploadTransfer.Listener.shouldContinue] answered `false`. */
    data object Stopped : TransferOutcome
}

/**
 * Uploads one recording: creates or resumes the server entry, sends chunks from the offset the server reports
 * (never from the record), then completes with the file's SHA-256. A WorkManager stop arrives as
 * [CancellationException] and passes through.
 */
internal class UploadTransfer(
    private val service: UploadService,
    private val source: UploadSource,
    private val zone: ZoneId,
    private val sleep: suspend (Long) -> Unit,
    private val listener: Listener
) {

    interface Listener {
        /** The server confirmed [receivedBytes] of [uploadId]. */
        suspend fun onConfirmed(uploadId: String, chunkMaxBytes: Long, receivedBytes: Long)

        /** [chunkSentBytes] of the chunk that starts at [receivedBytes] are written. */
        fun onSending(receivedBytes: Long, chunkSentBytes: Long)

        /** Asked before every chunk and before `complete`. */
        suspend fun shouldContinue(): Boolean
    }

    suspend fun run(record: UploadRecord): TransferOutcome {
        XLog.d(getLog("run", "${record.fileName}: ${record.sizeBytes} B, upload ${record.uploadId}"))
        return Attempt(record).run().also { XLog.i(getLog("run", "${record.fileName}: $it")) }
    }

    private sealed interface Step {
        data class Done(val outcome: TransferOutcome) : Step
    }

    private sealed interface Request : Step {
        data object Create : Request
        data class Status(val uploadId: String) : Request

        /** The next chunk, or `complete` once the server has every byte. */
        data class Send(val uploadId: String) : Request
    }

    /**
     * One [run]. A count from `create`, `status`, a chunk's `200` or a followed `409` becomes the held count. A count
     * above the highest one of this run (the mark) resets the failed attempts; the run's first count only sets the mark.
     * Failed attempts: a transient error, a `409` at the held count, a chunk's `409` below it, a chunk's `200` at or
     * below its offset, and a `404` between a `create` and the next rise of the mark. Followed without counting:
     * a `409` above the held count, the `409` of `complete` below it (the server lost its tail), and any other `404`.
     */
    private inner class Attempt(private val record: UploadRecord) {
        private val sizeBytes = record.sizeBytes

        /** The entry a resync asks about and a changed file deletes; `null` once the server reports it gone. */
        private var uploadId: String? = record.uploadId
        private var chunkMaxBytes = record.chunkMaxBytes
        private var receivedBytes = 0L
        private var highestBytes: Long? = null
        private var failures = 0

        /** `true` from a `create` until the mark rises: a `404` in between means the entry vanishes as it is made. */
        private var createdWithoutProgress = false

        suspend fun run(): TransferOutcome = try {
            if (sizeChanged()) fileChanged("size before the start") else transfer()
        } catch (error: UploadSourceException) {
            unreadable(error)
        }

        private suspend fun transfer(): TransferOutcome {
            var step: Step = uploadId?.takeIf { chunkMaxBytes > 0 }?.let { Request.Status(it) } ?: Request.Create
            while (true) {
                step = when (val current = step) {
                    is Step.Done -> return current.outcome
                    is Request -> try {
                        perform(current)
                    } catch (error: UploadApiError) {
                        recover(current, error)
                    }
                }
            }
        }

        private suspend fun perform(request: Request): Step = when (request) {
            Request.Create -> create()
            is Request.Status -> service.status(request.uploadId).let { confirmed(request.uploadId, it.receivedBytes, it.complete) }
            is Request.Send -> send(request.uploadId)
        }

        private suspend fun create(): Step {
            val start = RecordingFileName.startTime(record.fileName, zone)?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                ?: return Step.Done(TransferOutcome.Failed(UploadFailure.UNEXPECTED, "file name"))
            val created = service.create(record.key.clientId(), record.fileName, sizeBytes, start, source.durationMs() ?: 0)
            uploadId = created.id
            chunkMaxBytes = created.chunkMaxBytes
            return confirmed(created.id, created.receivedBytes, created.complete).also { createdWithoutProgress = true }
        }

        private suspend fun send(id: String): Step {
            if (receivedBytes > sizeBytes) return Step.Done(TransferOutcome.Failed(UploadFailure.UNEXPECTED, "received_bytes > size_bytes"))
            if (listener.shouldContinue().not()) return Step.Done(TransferOutcome.Stopped)
            if (sizeChanged()) return Step.Done(fileChanged("size during the upload"))
            if (receivedBytes == sizeBytes) {
                service.complete(id, source.sha256())
                return Step.Done(TransferOutcome.Sent)
            }
            val offset = receivedBytes
            val bytes = source.read(offset, nextChunkLength(offset, sizeBytes, chunkMaxBytes))
            val received = service.putChunk(id, offset, bytes) { sent -> listener.onSending(offset, sent) }
            hold(id, received)
            if (received <= offset) return failedAttempt("chunk at $offset answered $received")
            return Request.Send(id)
        }

        private suspend fun confirmed(id: String, received: Long, complete: Boolean): Step {
            hold(id, received)
            return if (complete) Step.Done(TransferOutcome.Sent) else Request.Send(id)
        }

        /** Holds the server's [received] count; a count above the mark raises it and resets the failed attempts. */
        private suspend fun hold(id: String, received: Long) {
            receivedBytes = received
            listener.onConfirmed(id, chunkMaxBytes, received)
            val mark = highestBytes
            if (mark == null) {
                highestBytes = received
            } else if (received > mark) {
                highestBytes = received
                failures = 0
                createdWithoutProgress = false
            }
        }

        private suspend fun recover(request: Request, error: UploadApiError): Step {
            XLog.w(this@UploadTransfer.getLog("recover", "${record.fileName} $request: ${error.message}"))
            return when (error) {
                is UploadApiError.OffsetMismatch -> {
                    // Only a create can answer 409 without a known entry (a server outside the contract); nothing to continue.
                    val id = uploadId
                        ?: return Step.Done(TransferOutcome.Failed(UploadFailure.UNEXPECTED, error.message.orEmpty()))
                    // `complete` goes out only once every byte is held, so a 409 then is its answer.
                    val fromComplete = request is Request.Send && receivedBytes == sizeBytes
                    when {
                        error.receivedBytes == receivedBytes -> failedAttempt("409 at the count already held")
                        error.receivedBytes < receivedBytes && fromComplete.not() -> failedAttempt("409 below the count held")
                        else -> confirmed(id, error.receivedBytes, complete = false)
                    }
                }

                is UploadApiError.NotFound -> {
                    uploadId = null
                    if (createdWithoutProgress) failedAttempt("404 right after a create") else Request.Create
                }

                is UploadApiError.Transient -> failedAttempt(error.detail, error.retryAfterMs)
                is UploadApiError.Rejected -> Step.Done(TransferOutcome.Failed(error.failure, error.detail))
                is UploadApiError.Unauthorized -> Step.Done(TransferOutcome.Unauthorized)
                is UploadApiError.NotSupported -> Step.Done(TransferOutcome.NotSupported)
            }
        }

        /** Waits per [UploadRetryPolicy.inRunDelayMs] (at least [retryAfterMs]), then resyncs; `Retry` once they are used up. */
        private suspend fun failedAttempt(reason: String, retryAfterMs: Long? = null): Step {
            failures++
            val delayMs = UploadRetryPolicy.inRunDelayMs(failures) ?: return Step.Done(TransferOutcome.Retry)
            val waitMs = maxOf(delayMs, retryAfterMs ?: 0)
            XLog.w(this@UploadTransfer.getLog("failedAttempt", "${record.fileName}: $reason; attempt $failures, wait $waitMs ms"))
            sleep(waitMs)
            return uploadId?.let { Request.Status(it) } ?: Request.Create
        }

        private suspend fun sizeChanged(): Boolean = source.currentSize() != sizeBytes

        /**
         * Only a file that is gone or has another size loses its server entry. Any other read failure keeps the entry
         * (and the record's upload id), so a retry resumes from the server's count.
         */
        private suspend fun unreadable(error: UploadSourceException): TransferOutcome {
            val size = try {
                source.currentSize()
            } catch (_: UploadSourceException) {
                return readFailed(error)
            }
            return if (size != sizeBytes) fileChanged("${error.message}; size now $size") else readFailed(error)
        }

        private fun readFailed(error: UploadSourceException): TransferOutcome {
            XLog.w(this@UploadTransfer.getLog("readFailed", "${record.fileName}: ${error.message}"))
            return TransferOutcome.Failed(UploadFailure.UNEXPECTED, error.message.orEmpty())
        }

        /** Deletes the server entry, if any: the bytes it holds no longer match the file. */
        private suspend fun fileChanged(reason: String): TransferOutcome {
            XLog.w(this@UploadTransfer.getLog("fileChanged", "${record.fileName}: $reason"))
            uploadId?.let { id ->
                try {
                    service.delete(id)
                } catch (error: UploadApiError) {
                    XLog.w(this@UploadTransfer.getLog("fileChanged", "delete $id: ${error.message}"))
                }
            }
            return TransferOutcome.Failed(UploadFailure.FILE_CHANGED, "")
        }
    }

    companion object {
        const val MIN_CHUNK_BYTES = 65_536
        const val MAX_CHUNK_BYTES = 67_108_864

        /**
         * The server's maximum, at most [MAX_CHUNK_BYTES] and [MIN_CHUNK_BYTES] when the server gave none (≤ 0),
         * never past the end of the file. Computed in `Long`.
         */
        fun nextChunkLength(receivedBytes: Long, sizeBytes: Long, chunkMaxBytes: Long): Int {
            val chunk = if (chunkMaxBytes > 0) minOf(chunkMaxBytes, MAX_CHUNK_BYTES.toLong()) else MIN_CHUNK_BYTES.toLong()
            return minOf(chunk, sizeBytes - receivedBytes).toInt()
        }
    }
}
