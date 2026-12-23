package info.dvkr.screenstream.whep

/**
 * The HTTP side of one WHEP session, used by one attempt. The player gives [exchange] 20 s, then reports
 * [WhepEvent.Rejected]. When the attempt ends, the player cancels a running [exchange] and then calls [close] exactly
 * once, also when no session was created.
 */
public interface WhepSignaling {
    /** Returns the SDP answer; a refusal or a failed request throws [WhepSignalingException]. Stops when cancelled. */
    public suspend fun exchange(offerSdp: String): String

    /**
     * Deletes the session the answer created. The session location is kept as soon as a response carries it, so a session
     * created by a response that arrived while [exchange] was being cancelled is deleted too. Sends nothing when no session
     * was created. Must not throw; the player waits for it at most 2 s.
     */
    public suspend fun close()
}

/** [status]: null without a response. [codecMismatch]: the server found no codec of the stream in the offer. */
public class WhepSignalingException(
    public val status: Int?,
    public val codecMismatch: Boolean,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)
