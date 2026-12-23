package info.dvkr.screenstream.network

/**
 * The part of an answer outside the contract that "Unexpected server error: %1$s" shows: the HTTP status and the server's
 * error code. The exception message is for the log; its English words would reach the Polish text.
 */
internal fun unexpectedAnswerText(statusCode: Int, errorCode: String): String =
    if (errorCode.isBlank()) statusCode.toString() else "$statusCode $errorCode"
