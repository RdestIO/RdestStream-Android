package info.dvkr.screenstream.identity

import android.os.Build
import info.dvkr.screenstream.BuildConfig
import info.dvkr.screenstream.identity.AppHeaderNames.ANDROID_RELEASE
import info.dvkr.screenstream.identity.AppHeaderNames.ANDROID_SDK
import info.dvkr.screenstream.identity.AppHeaderNames.APP_VERSION
import info.dvkr.screenstream.identity.AppHeaderNames.APP_VERSION_CODE
import info.dvkr.screenstream.identity.AppHeaderNames.DEVICE_MODEL

/** The app and phone as the server's statistics see them; [headers] leaves out every value the server would reject. */
internal data class AppIdentity(
    val versionName: String,
    val versionCode: Int,
    val sdkInt: Int,
    val release: String?,
    val manufacturer: String?,
    val model: String?
) {

    fun headers(): List<Pair<String, String>> = listOfNotNull(
        versionName.takeIf { VERSION_NAME.matches(it) }?.let { APP_VERSION to it },
        versionCode.takeIf { it >= 1 }?.let { APP_VERSION_CODE to it.toString() },
        sdkInt.takeIf { it in 1..999 }?.let { ANDROID_SDK to it.toString() },
        cleanHeaderText(release, 16)?.let { ANDROID_RELEASE to percentEncodeHeader(it) },
        deviceModel(manufacturer, model)?.let { DEVICE_MODEL to percentEncodeHeader(it) }
    )

    companion object {
        private val VERSION_NAME = Regex("^[0-9A-Za-z.+-]{1,32}$")

        fun current(): AppIdentity = AppIdentity(
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            sdkInt = Build.VERSION.SDK_INT,
            release = Build.VERSION.RELEASE,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL
        )
    }
}

/** Without ISO control characters, trimmed, at most [maxChars] code points; `null` when nothing is left. */
internal fun cleanHeaderText(raw: String?, maxChars: Int): String? {
    if (raw == null) return null
    val stripped = buildString {
        var i = 0
        while (i < raw.length) {
            val codePoint = raw.codePointAt(i)
            if (!Character.isISOControl(codePoint)) appendCodePoint(codePoint)
            i += Character.charCount(codePoint)
        }
    }.trim()
    val cut = if (stripped.codePointCount(0, stripped.length) <= maxChars) stripped
    else stripped.substring(0, stripped.offsetByCodePoints(0, maxChars))
    return cut.trim().ifEmpty { null }
}

/** UTF-8 bytes outside 0x20–0x7E, and `%`, as `%XX`. */
internal fun percentEncodeHeader(value: String): String = buildString {
    value.encodeToByteArray().forEach { byte ->
        val b = byte.toInt() and 0xFF
        if (b in 0x20..0x7E && b != '%'.code) append(b.toChar())
        else append('%').append(HEX_DIGITS[b shr 4]).append(HEX_DIGITS[b and 0x0F])
    }
}

/** [model] preceded by [manufacturer], unless it already starts with it in any case; cleaned as [cleanHeaderText] with 64. */
internal fun deviceModel(manufacturer: String?, model: String?): String? {
    val m = cleanHeaderText(manufacturer, 64)
    val d = cleanHeaderText(model, 64)
    val joined = when {
        m == null -> d
        d == null -> m
        d.startsWith(m, ignoreCase = true) -> d
        else -> "$m $d"
    }
    return cleanHeaderText(joined, 64)
}

private const val HEX_DIGITS = "0123456789ABCDEF"
