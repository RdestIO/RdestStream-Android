/*
 * Based on rtsp/src/main/java/com/pedro/rtsp/rtp/packets/G711Packet.kt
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

internal class G711Packet : BaseRtpPacket(0, PAYLOAD_TYPE) {

    companion object {
        const val PAYLOAD_TYPE = 8 // PCMA
    }

    private var nextRtpTs: Long = -1L

    fun setAudioInfo(sampleRate: Int) {
        setClock(sampleRate.toLong())
        nextRtpTs = -1L
    }

    override fun createPacket(mediaFrame: MediaFrame): List<RtpFrame> {
        val fixedBuffer = mediaFrame.data.removeInfo(mediaFrame.info)
        val length = fixedBuffer.remaining()
        val maxPayload = MAX_PACKET_SIZE - RTP_HEADER_LENGTH
        val tsNs = mediaFrame.info.timestamp * 1000
        var sum = 0
        val frames = mutableListOf<RtpFrame>()

        var rtpTs = if (nextRtpTs >= 0) nextRtpTs else toRtpTimestampFromNs(tsNs)

        while (sum < length) {
            val size = if (length - sum < maxPayload) (length - sum) else maxPayload
            val buffer = getBuffer(size + RTP_HEADER_LENGTH)
            fixedBuffer.get(buffer, RTP_HEADER_LENGTH, size)
            setRtpTimestamp(buffer, rtpTs)
            updateSeq(buffer)

            if (sum + size >= length) {
                markPacket(buffer)
            }

            val rtpFrame = RtpFrame.Audio(buffer, rtpTs, buffer.size)
            sum += size
            frames.add(rtpFrame)

            // For PCMA mono, 1 byte == 1 sample
            rtpTs += size
        }
        nextRtpTs = rtpTs
        return frames
    }
}
