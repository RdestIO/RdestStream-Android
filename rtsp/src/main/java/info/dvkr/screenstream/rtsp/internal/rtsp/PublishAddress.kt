package info.dvkr.screenstream.rtsp.internal.rtsp

import info.dvkr.screenstream.rtsp.settings.RtspSettings.Values.ProtocolPolicy

/**
 * An address the RTSP client can publish to. The one check behind the Stream tab's Start, the background and overlay starts and the
 * service's start: without such an address nothing starts and no screen-capture consent is asked for.
 */
internal fun isPublishAddress(serverAddress: String): Boolean = runCatching { RtspUrl.parse(serverAddress) }.isSuccess

internal fun publishesOverTls(serverAddress: String): Boolean = runCatching { RtspUrl.parse(serverAddress).tlsEnabled }.getOrDefault(false)

/**
 * The media transport of a session. RTSPS: RTP interleaved in the TLS stream (TCP), whatever [requested] says; over UDP the client would
 * send plain RTP beside the TLS connection, as it has no SRTP. [requested] applies to a plain rtsp:// address only.
 */
internal fun mediaTransport(tlsEnabled: Boolean, requested: ProtocolPolicy): ProtocolPolicy = if (tlsEnabled) ProtocolPolicy.TCP else requested
