package info.dvkr.screenstream.viewer.views

import info.dvkr.screenstream.viewer.ViewerApiError
import info.dvkr.screenstream.viewer.ViewerStream
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class ViewSummary(val id: String, val name: String, @SerialName("stream_count") val streamCount: Int = 0)

/** A view of another user shared to one of the caller's teams. */
@Serializable
internal data class SharedViewSummary(
    val id: String,
    val name: String,
    @SerialName("stream_count") val streamCount: Int = 0,
    @SerialName("owner_name") val ownerName: String = ""
)

internal data class ViewList(val own: List<ViewSummary>, val shared: List<SharedViewSummary>)

/**
 * [path] is null, [online] false and [stopReason] null when the caller's teams do not cover the stream ([accessible] false). [width],
 * [height], [fps]: the stream's video as the server's ffprobe knows it, for a live stream the caller can reach; null until it knows them.
 */
@Serializable
internal data class ViewStreamEntry(
    val id: String,
    val name: String,
    val kind: String = "device",
    val path: String? = null,
    val online: Boolean = false,
    @SerialName("stop_reason") val stopReason: String? = null,
    val accessible: Boolean = false,
    val width: Int? = null,
    val height: Int? = null,
    val fps: Double? = null
) {
    fun toViewerStream(): ViewerStream = ViewerStream(id, name, path.orEmpty(), kind, online, stopReason, null)
}

/** [streams] in the view's order; [editable] only for the owner. */
@Serializable
internal data class ViewDetail(
    val id: String,
    val name: String,
    val editable: Boolean = false,
    @SerialName("owner_name") val ownerName: String = "",
    val streams: List<ViewStreamEntry> = emptyList()
)

/** The names of the teams the view is shared to, and whether it has a public link. */
internal data class ViewSharing(val teams: List<String>, val published: Boolean)

internal enum class ViewFailure {
    GONE, INVALID_NAME, INVALID_STREAMS, STREAM_NOT_VISIBLE, NETWORK, SESSION, OTHER;

    companion object {
        fun of(error: Throwable): ViewFailure = when (error) {
            is ViewerApiError.Unexpected -> when (error.status to error.code) {
                404 to "view_not_found" -> GONE
                400 to "invalid_name" -> INVALID_NAME
                400 to "invalid_streams" -> INVALID_STREAMS
                400 to "stream_not_visible" -> STREAM_NOT_VISIBLE
                else -> OTHER
            }

            is ViewerApiError.Network -> NETWORK
            is ViewerApiError.Unauthorized, is ViewerApiError.AccountBlocked -> SESSION
            else -> OTHER
        }
    }
}
