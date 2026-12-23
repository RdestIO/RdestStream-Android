package info.dvkr.screenstream.rtsp.settings

import info.dvkr.screenstream.rtsp.internal.StreamVideoPolicy

/**
 * The values the stream runs with. Debug options on: the stored ones. Off: encoders "Auto", [StreamVideoPolicy.AUTO_FPS]
 * and the default audio bitrate; size and video bitrate come from [StreamVideoPolicy]. Nothing is written back.
 */
internal fun RtspSettings.Data.effective(debugOptionsEnabled: Boolean): RtspSettings.Data =
    if (debugOptionsEnabled) this
    else copy(
        videoCodecAutoSelect = true,
        videoCodec = "",
        videoFps = StreamVideoPolicy.AUTO_FPS,
        audioCodecAutoSelect = true,
        audioCodec = "",
        audioBitrateBits = RtspSettings.Default.AUDIO_BITRATE
    )

/** The video encoder asked for: `null` for "Auto", whatever name is remembered with it. */
internal fun RtspSettings.Data.requestedVideoEncoder(): String? = if (videoCodecAutoSelect) null else videoCodec

/** The audio encoder asked for: `null` for "Auto", whatever name is remembered with it. */
internal fun RtspSettings.Data.requestedAudioEncoder(): String? = if (audioCodecAutoSelect) null else audioCodec
