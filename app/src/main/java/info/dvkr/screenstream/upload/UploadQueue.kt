package info.dvkr.screenstream.upload

import info.dvkr.screenstream.common.settings.UploadMode

internal data class UploadConditions(val mode: UploadMode, val unmetered: Boolean, val streaming: Boolean)

/** The network the background work waits for; [NONE] means no work is needed. */
internal enum class RequiredNetwork { NONE, ANY, UNMETERED }

/** Which upload goes next and on which network (spec 6.7). */
internal object UploadQueue {

    /** Judges only the origin against [conditions]; the caller checks that the record is still [UploadStatus.QUEUED]. */
    fun isEligible(record: UploadRecord, conditions: UploadConditions): Boolean = when (record.origin) {
        UploadOrigin.MANUAL -> true
        UploadOrigin.AUTO -> conditions.mode != UploadMode.MANUAL && !conditions.streaming &&
                (conditions.mode == UploadMode.AUTO_ANY || conditions.unmetered)
    }

    /** The eligible queued record with the lowest sequence; a waiting automatic item never holds back a later manual one. */
    fun next(records: List<UploadRecord>, conditions: UploadConditions): UploadRecord? =
        records.filter { it.status == UploadStatus.QUEUED && isEligible(it, conditions) }.minByOrNull { it.sequence }

    fun requiredNetwork(records: List<UploadRecord>, mode: UploadMode, streaming: Boolean): RequiredNetwork {
        val queued = records.filter { it.status == UploadStatus.QUEUED }
        if (queued.any { it.origin == UploadOrigin.MANUAL }) return RequiredNetwork.ANY
        if (streaming || queued.none { it.origin == UploadOrigin.AUTO }) return RequiredNetwork.NONE
        return when (mode) {
            UploadMode.MANUAL -> RequiredNetwork.NONE
            UploadMode.AUTO_UNMETERED -> RequiredNetwork.UNMETERED
            UploadMode.AUTO_ANY -> RequiredNetwork.ANY
        }
    }
}
