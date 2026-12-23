package info.dvkr.screenstream.localrecording

import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingState

/**
 * Turns the recording states, in the order a collector sees them, into notification changes. Stateful: one instance
 * per collector. The state flow conflates, so an end is recognised by "this session was seen recording", not by
 * comparing two neighbouring states.
 *
 * The ongoing notification is shown only while a stream runs too: in record-only the streaming module's foreground
 * notification is the recording's notification (its Stop ends the recording), and a second one would duplicate it.
 * While the file is being saved (Stopping) it stays, without the clock.
 */
internal class RecordingNotificationPlan {

    internal sealed interface Action {
        data class ShowOngoing(val startedAtElapsedRealtimeMs: Long, val noSound: Boolean, val saving: Boolean = false) : Action
        data object CancelOngoing : Action
        data class ShowError(val error: RecordingError) : Action
        data object CancelError : Action
    }

    private var ongoing: Action.ShowOngoing? = null

    // A posted notification outlives the process that posted it, so the first Idle clears whatever may be left.
    private var ongoingMayBeStale = true
    private var sessionRecorded = false

    /** [streaming]: the active module's network side runs (StreamingModule.isStreaming). */
    internal fun next(state: RecordingState, streaming: Boolean): List<Action> = when (state) {
        is RecordingState.Recording -> {
            val show = if (streaming) Action.ShowOngoing(state.startedAtElapsedRealtimeMs, RecordBubbleSound.silent(state)) else null
            buildList {
                // A new recording makes the previous one's error notification stale.
                if (sessionRecorded.not()) add(Action.CancelError)
                when {
                    // Segment changes alone post nothing.
                    show != null -> if (show != ongoing) add(show)
                    ongoing != null || ongoingMayBeStale -> add(Action.CancelOngoing)
                }
            }.also {
                sessionRecorded = true
                ongoing = show
                ongoingMayBeStale = false
            }
        }

        RecordingState.Starting -> emptyList()

        RecordingState.Stopping -> buildList {
            val shown = ongoing ?: return@buildList
            if (streaming) {
                val saving = shown.copy(saving = true)
                if (saving != shown) add(saving)
                ongoing = saving
            } else {
                add(Action.CancelOngoing)
                ongoing = null
            }
        }

        is RecordingState.Idle -> buildList {
            if (ongoing != null || ongoingMayBeStale) add(Action.CancelOngoing)
            val error = state.lastError
            // A blocked or failed start has not recorded anything: the card and the bubble report it.
            if (sessionRecorded && error != null) add(Action.ShowError(error))
        }.also {
            ongoing = null
            ongoingMayBeStale = false
            sessionRecorded = false
        }
    }
}
