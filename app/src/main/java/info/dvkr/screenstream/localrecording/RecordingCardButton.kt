package info.dvkr.screenstream.localrecording

import info.dvkr.screenstream.recording.RecordingState

/** The recording card's button. */
internal enum class RecordingCardButton {
    CHOOSE_FOLDER, START, STOP,

    /** While the file is being saved: asks whether to give up waiting ([AbandonSavingDialog]). */
    ABANDON_SAVING;

    internal companion object {
        internal fun of(state: RecordingState, folderNotChosen: Boolean): RecordingCardButton = when (state) {
            is RecordingState.Idle -> if (folderNotChosen) CHOOSE_FOLDER else START
            RecordingState.Starting, is RecordingState.Recording -> STOP
            RecordingState.Stopping -> ABANDON_SAVING
        }
    }
}
