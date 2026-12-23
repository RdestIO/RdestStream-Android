package info.dvkr.screenstream.upload

import android.content.Context
import androidx.annotation.StringRes
import info.dvkr.screenstream.R

@StringRes
internal fun UploadFailure.messageRes(): Int = when (this) {
    UploadFailure.TOO_LARGE -> R.string.app_upload_error_too_large
    UploadFailure.CHECKSUM_MISMATCH -> R.string.app_upload_error_checksum
    UploadFailure.INVALID_MEDIA -> R.string.app_upload_error_invalid_media
    UploadFailure.SERVER_FULL -> R.string.app_upload_error_server_full
    UploadFailure.FILE_CHANGED -> R.string.app_upload_error_file_changed
    UploadFailure.UNSUPPORTED -> R.string.app_upload_error_unsupported
    UploadFailure.UNEXPECTED -> R.string.app_pairing_error_unexpected
}

/** The reason as the operator reads it; [detail] fills in only the unexpected error. */
internal fun UploadFailure.message(context: Context, detail: String): String =
    if (this == UploadFailure.UNEXPECTED) context.getString(messageRes(), detail) else context.getString(messageRes())
