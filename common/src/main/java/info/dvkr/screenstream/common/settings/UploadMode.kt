package info.dvkr.screenstream.common.settings

/**
 * When finished local recordings are uploaded to the server: only on request, automatically on an unmetered
 * network (Wi-Fi), or automatically on any network. Stored by [name] under [AppSettings.Key.RECORDING_UPLOAD_MODE].
 */
public enum class UploadMode {
    MANUAL, AUTO_UNMETERED, AUTO_ANY;

    public companion object {
        /** A missing or unknown name (a mode a later version added, then a downgrade) reads as [MANUAL]. */
        public fun fromStored(name: String?): UploadMode = entries.firstOrNull { it.name == name } ?: MANUAL
    }
}
