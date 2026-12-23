package info.dvkr.screenstream.webrtc.internal

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Parcelable
import info.dvkr.screenstream.webrtc.WebRtcModuleService
import kotlinx.parcelize.Parcelize

internal open class WebRtcEvent(val priority: Int) {

    internal object Priority {
        internal const val NONE: Int = -1
        internal const val STOP_IGNORE: Int = 10
        internal const val RECOVER_IGNORE: Int = 20
        internal const val START_PROJECTION: Int = 21

        // Handler.removeMessages(what) drops ALL queued messages with that what, delayed or not, so the
        // reconnect timer and the abort completion MUST use two different whats: CancelScheduled may
        // never wipe a queued abort completion. RECONNECT_ABORT carries InternalEvent.ReconnectAbortDone
        // (Task 5) — the delayed watchdog copy spec rule 10(b) obliges every AbortTransport caller to post.
        // WebRTC has nothing to join, so apply() (Step 5) ALSO feeds AbortCompleted back synchronously as
        // the fast path; reducer rule 3 is idempotent, so whichever copy loses the race is a no-op.
        internal const val RECONNECT_TIMER: Int = 22
        internal const val RECONNECT_ABORT: Int = 23

        internal const val DESTROY_IGNORE: Int = 30
    }

    internal sealed class Intentable(priority: Int) : WebRtcEvent(priority), Parcelable {
        internal companion object {
            private const val EXTRA_PARCELABLE = "EXTRA_PARCELABLE"

            @Suppress("DEPRECATION")
            internal fun fromIntent(intent: Intent): Intentable? =
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(EXTRA_PARCELABLE)
                else intent.getParcelableExtra(EXTRA_PARCELABLE, Intentable::class.java)
        }

        @Parcelize internal data class StartService(val token: String) : Intentable(Priority.NONE)
        @Parcelize internal data class StartProjection(val startAttemptId: String, val intent: Intent) : Intentable(Priority.START_PROJECTION)
        @Parcelize internal data class StopStream(val reason: String) : Intentable(Priority.RECOVER_IGNORE)
        // DESTROY_IGNORE: a RecoverError (stream only) must not drop a queued recording stop.
        @Parcelize internal data class StopRecording(val reason: String) : Intentable(Priority.DESTROY_IGNORE)
        @Parcelize internal data object RecoverError : Intentable(Priority.RECOVER_IGNORE)

        internal fun toIntent(context: Context): Intent = WebRtcModuleService.getIntent(context).putExtra(EXTRA_PARCELABLE, this)
    }

    internal data class CastPermissionsDenied(val startAttemptId: String) : WebRtcEvent(Priority.RECOVER_IGNORE)
    internal data class StartProjection(
        val startAttemptId: String, val intent: Intent, val foregroundStartProcessed: Boolean = false, val foregroundStartError: Throwable? = null
    ) : WebRtcEvent(Priority.START_PROJECTION)
}
