/*
 * Based on rtsp/src/main/java/com/pedro/rtsp/rtp/packets/OpusPacket.kt
 * of RootEncoder 2.5.9 (https://github.com/pedroSG94/RootEncoder), changed for this app.
 *
 * Copyright (C) 2024 pedroSG94.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package info.dvkr.screenstream.rtsp.internal.rtsp.packets

import info.dvkr.screenstream.rtsp.internal.MediaFrame
import info.dvkr.screenstream.rtsp.internal.RtpFrame

internal class OpusPacket : BaseRtpPacket(0, PAYLOAD_TYPE + 1) {

    companion object {
        const val PAYLOAD_TYPE = 96
    }

    private var rtpTimestamp: Long = 0
    private var tsInitialized: Boolean = false
    private var samplesPerPacket: Int = 960 // default for 20 ms @ 48 kHz

    fun setAudioInfo(sampleRate: Int) {
        setClock(48_000)
        samplesPerPacket = (sampleRate / 50)
        if (samplesPerPacket <= 0) samplesPerPacket = 960
        tsInitialized = false
        rtpTimestamp = 0
    }

    override fun createPacket(mediaFrame: MediaFrame): List<RtpFrame> {
        // RFC 7587: one Opus packet per RTP packet (no fragmentation)
        val fixed = mediaFrame.data.removeInfo(mediaFrame.info)
        val length = fixed.remaining()
        val tsNs = mediaFrame.info.timestamp * 1000
        val buffer = getBuffer(length + RTP_HEADER_LENGTH)
        fixed.get(buffer, RTP_HEADER_LENGTH, length)
        if (!tsInitialized) {
            rtpTimestamp = toRtpTimestampFromNs(tsNs)
            tsInitialized = true
        } else {
            rtpTimestamp += samplesPerPacket.toLong()
        }
        setRtpTimestamp(buffer, rtpTimestamp)
        updateSeq(buffer)
        return listOf(RtpFrame.Audio(buffer, rtpTimestamp, buffer.size))
    }
}
