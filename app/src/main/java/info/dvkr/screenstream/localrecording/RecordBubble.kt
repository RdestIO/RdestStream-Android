package info.dvkr.screenstream.localrecording

import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingState

/** The record bubble's colour. Painted from the state collector and at window creation, both through [of]. */
internal enum class RecordBubbleLook {
    IDLE, RECORDING, ERROR;

    internal companion object {
        internal fun of(state: RecordingState): RecordBubbleLook = when (state) {
            is RecordingState.Idle -> if (state.lastError != null) ERROR else IDLE
            RecordingState.Starting, is RecordingState.Recording, RecordingState.Stopping -> RECORDING
        }
    }
}

/**
 * The record bubble's "no sound" mark, and the card's and the ongoing notification's "No sound". MUTED counts: its file has a silent
 * track, as UNAVAILABLE's has.
 */
internal object RecordBubbleSound {
    internal fun silent(state: RecordingState): Boolean = state is RecordingState.Recording && state.audio != RecordingAudio.ON
}

/** What a tap on the record bubble does. */
internal enum class RecordBubbleTap {
    STOP,

    /** The file is being saved; a stop is already under way. Inert: the bubble looks the same, so a repeated stop tap must not abandon the file. */
    NONE,

    /** No usable folder: the picker cannot be opened over other apps, so the app opens on the folder setting. */
    OPEN_FOLDER_SETTING,

    START_IN_BACKGROUND,

    /** A start that needs the system consent (or a grabber permission): only an activity can show it. */
    START_VIA_APP,

    /**
     * Another blocker (no space). Started through the app all the same: the module's start records the blocker as
     * the last error, which the card on the Stream tab then names. If the blocker has gone meanwhile, it records.
     */
    SHOW_BLOCKER_IN_APP;

    internal companion object {
        /** [startBlocker] and [canStartFromBackground] are read only for an idle recording. */
        internal fun decide(
            state: RecordingState,
            startBlocker: () -> RecordingError?,
            canStartFromBackground: () -> Boolean
        ): RecordBubbleTap = when (state) {
            RecordingState.Starting, is RecordingState.Recording -> STOP
            RecordingState.Stopping -> NONE
            is RecordingState.Idle -> when (startBlocker()) {
                null -> if (canStartFromBackground()) START_IN_BACKGROUND else START_VIA_APP
                RecordingError.NO_FOLDER, RecordingError.FOLDER_UNAVAILABLE -> OPEN_FOLDER_SETTING
                else -> SHOW_BLOCKER_IN_APP
            }
        }
    }
}

/**
 * Before [RecordBubbleTap.OPEN_FOLDER_SETTING] opens the app: the blocker becomes the last error, as a blocked start leaves it, so the
 * folder setting shows the error. A blocker gone since the tap leaves no start behind.
 */
internal fun RecordingController.keepStartBlocker() {
    if (markStarting()) abortStarting(null)
}
