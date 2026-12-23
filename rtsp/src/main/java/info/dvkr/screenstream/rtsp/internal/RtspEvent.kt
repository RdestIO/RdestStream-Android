package info.dvkr.screenstream.rtsp.internal

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Parcelable
import info.dvkr.screenstream.rtsp.RtspModuleService
import kotlinx.parcelize.Parcelize

internal open class RtspEvent(val priority: Int) {

    internal object Priority {
        internal const val NONE: Int = -1
        internal const val RESTART_IGNORE: Int = 10
        internal const val RECOVER_IGNORE: Int = 20
        internal const val START_PROJECTION: Int = 21

        // Handler.removeMessages(what) purges ALL messages with that `what`, delayed or not, so the
        // reconnect timer and the abort completion MUST use separate whats: CancelScheduled clears
        // only RECONNECT_TIMER, never RECONNECT_ABORT.
        internal const val RECONNECT_TIMER: Int = 22
        internal const val RECONNECT_ABORT: Int = 23

        internal const val DESTROY_IGNORE: Int = 30
    }

    internal sealed class Intentable(priority: Int) : RtspEvent(priority), Parcelable {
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
        @Parcelize internal data object RecoverError : Intentable(Priority.RECOVER_IGNORE)

        // The foreground notification's Stop while only a recording holds the capture: ends the recording and the capture.
        @Parcelize internal data class StopCapture(val reason: String) : Intentable(Priority.DESTROY_IGNORE)

        internal fun toIntent(context: Context): Intent = RtspModuleService.getIntent(context).putExtra(EXTRA_PARCELABLE, this)
    }

    internal data class CastPermissionsDenied(val startAttemptId: String) : RtspEvent(Priority.RECOVER_IGNORE)
    internal data class StartProjection(
        val startAttemptId: String, val intent: Intent, val foregroundStartProcessed: Boolean = false, val foregroundStartError: Throwable? = null
    ) : RtspEvent(Priority.START_PROJECTION)
}
