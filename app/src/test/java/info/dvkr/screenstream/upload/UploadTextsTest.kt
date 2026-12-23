package info.dvkr.screenstream.upload

import info.dvkr.screenstream.R
import kotlin.test.Test
import kotlin.test.assertEquals

class UploadTextsTest {

    @Test fun everyFailureHasItsOwnMessage() =
        assertEquals(UploadFailure.entries.size, UploadFailure.entries.map { it.messageRes() }.toSet().size)

    @Test fun eachFailureNamesItsReason() = assertEquals(
        mapOf(
            UploadFailure.TOO_LARGE to R.string.app_upload_error_too_large,
            UploadFailure.CHECKSUM_MISMATCH to R.string.app_upload_error_checksum,
            UploadFailure.INVALID_MEDIA to R.string.app_upload_error_invalid_media,
            UploadFailure.SERVER_FULL to R.string.app_upload_error_server_full,
            UploadFailure.FILE_CHANGED to R.string.app_upload_error_file_changed,
            UploadFailure.UNSUPPORTED to R.string.app_upload_error_unsupported,
            UploadFailure.UNEXPECTED to R.string.app_pairing_error_unexpected,
        ),
        UploadFailure.entries.associateWith { it.messageRes() }
    )
}
