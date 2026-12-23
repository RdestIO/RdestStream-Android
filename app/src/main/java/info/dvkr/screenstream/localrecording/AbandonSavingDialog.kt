package info.dvkr.screenstream.localrecording

/**
 * The confirmation behind the card's "Abandon saving" button, tied to the save it was opened for
 * ([info.dvkr.screenstream.recording.RecordingController.savingId]): shown only while that save lasts, so a save that completes
 * meanwhile closes it and it never carries over into another save; only its confirm abandons, and only that save.
 */
internal data class AbandonSavingDialog(private val openedFor: Long? = null) {

    fun shown(savingId: Long?): Boolean = openedFor != null && openedFor == savingId

    /** The card's "Abandon saving" button. */
    fun onButton(savingId: Long?): AbandonSavingDialog = copy(openedFor = savingId)

    /** Every save id the card sees: another one closes it for good. */
    fun onSavingId(savingId: Long?): AbandonSavingDialog = if (savingId == openedFor) this else copy(openedFor = null)

    /** "Abandon": [abandon] runs once, for the save it was opened for, only while that save lasts. */
    fun onConfirm(savingId: Long?, abandon: (Long) -> Unit): AbandonSavingDialog {
        if (shown(savingId)) openedFor?.let(abandon)
        return copy(openedFor = null)
    }

    /** "Wait", back or a tap outside. */
    fun onWait(): AbandonSavingDialog = copy(openedFor = null)

    /** The screen left the foreground: what it sees on return is a new state. */
    fun onLeftForeground(): AbandonSavingDialog = copy(openedFor = null)
}
