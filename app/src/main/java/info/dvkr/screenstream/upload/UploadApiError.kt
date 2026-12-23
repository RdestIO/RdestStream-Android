package info.dvkr.screenstream.upload

import kotlinx.serialization.Serializable

/** Why the server ended an upload for good. Persisted in the upload records, so the names are stable. */
@Serializable
internal enum class UploadFailure { TOO_LARGE, CHECKSUM_MISMATCH, INVALID_MEDIA, SERVER_FULL, FILE_CHANGED, UNSUPPORTED, UNEXPECTED }

internal sealed class UploadApiError(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /** 401 `invalid_token`: the device token is no longer valid. Any other 401 (a proxy, a captive portal) is [Transient]. */
    internal class Unauthorized : UploadApiError("unauthorized")

    /** 404/405 on the create call: the server has no upload endpoints. */
    internal class NotSupported(val status: Int) : UploadApiError("HTTP $status: uploads not supported")

    /** The upload entry is gone (evicted, cleaned up, or rejected by `complete`). */
    internal class NotFound : UploadApiError("upload_not_found")

    /** 409 with the server's byte count: the next offset comes from [receivedBytes]. */
    internal class OffsetMismatch(val receivedBytes: Long) : UploadApiError("offset_mismatch: $receivedBytes")

    /** The item ends here, no automatic retry. [detail] never contains the token. */
    internal class Rejected(val failure: UploadFailure, val detail: String) : UploadApiError(detail)

    /** Worth another attempt; [retryAfterMs] is the server's minimum wait. */
    internal class Transient(val detail: String, val retryAfterMs: Long? = null, cause: Throwable? = null) :
        UploadApiError(detail, cause)

    companion object {
        fun from(status: Int, errorCode: String, receivedBytes: Long?, creating: Boolean, retryAfterSeconds: Long?): UploadApiError {
            val detail = "HTTP $status [$errorCode]"
            return when {
                status == 401 -> if (errorCode == "invalid_token") Unauthorized() else Transient(detail)
                creating && (status == 404 || status == 405) -> NotSupported(status)
                status == 404 -> NotFound()
                status == 409 && errorCode == "offset_mismatch" ->
                    if (receivedBytes != null) OffsetMismatch(receivedBytes) else Transient(detail)
                status == 413 -> Rejected(UploadFailure.TOO_LARGE, detail)
                status == 422 && errorCode == "checksum_mismatch" -> Rejected(UploadFailure.CHECKSUM_MISMATCH, detail)
                status == 422 && errorCode == "invalid_media" -> Rejected(UploadFailure.INVALID_MEDIA, detail)
                status == 507 -> Rejected(UploadFailure.SERVER_FULL, detail)
                status == 429 -> Transient(detail, retryAfterSeconds?.let { it * 1000L })
                status == 408 || status >= 500 -> Transient(detail)
                // A redirect Ktor does not follow (PUT, POST): a proxy or a captive portal.
                status in 300..399 -> Transient(detail)
                else -> Rejected(UploadFailure.UNEXPECTED, detail)
            }
        }
    }
}
