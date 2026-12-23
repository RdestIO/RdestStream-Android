package info.dvkr.screenstream.recording

import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/** A finished recording in the recordings folder. [uri] is the document URI as a string. */
public data class RecordingFile(val name: String, val uri: String, val sizeBytes: Long)

public object RecordingFileName {

    private val NAME = Regex("""^RdestStream_(\d{8})_(\d{6})(?:_\d+)?\.mp4$""")
    private val STAMP = DateTimeFormatter.ofPattern("uuuuMMddHHmmss").withResolverStyle(ResolverStyle.STRICT)

    /**
     * Start of a finished recording as written in its name: the phone's local time, without a zone.
     * `null` when the name is not a finished recording (`.part`, probe files, impossible dates).
     */
    public fun parse(name: String): LocalDateTime? {
        val match = NAME.matchEntire(name) ?: return null
        return try {
            LocalDateTime.parse(match.groupValues[1] + match.groupValues[2], STAMP)
        } catch (_: DateTimeException) {
            null
        }
    }

    /** [parse] placed in [zone]: a time in a spring gap moves forward, an autumn overlap takes the earlier offset. */
    public fun startTime(name: String, zone: ZoneId): ZonedDateTime? = parse(name)?.let { ZonedDateTime.of(it, zone) }
}
