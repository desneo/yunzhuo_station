package com.yunzhuo.station.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RtspRtpProtocolTest {

    @Test
    fun parsesRealGortsplibHevcSdpAndResolvesControlUrl() {
        // 实机 192.168.8.2:554/H264Stream 抓取的真实 gortsplib SDP 样本
        val sdp = """
            v=0
            o=- 0 0 IN IP4 127.0.0.1
            s=H264Stream
            c=IN IP4 0.0.0.0
            t=0 0
            m=video 0 RTP/AVP 96
            a=control:trackID=0
            a=rtpmap:96 H265/90000
            a=fmtp:96 sprop-pps=RAHA8o54OzQ=; sprop-sps=QgEBAWAAAAMAoAAAAwAAAwB7oAPAgBDljS7kUvzcBAQEAg==; sprop-vps=QAEMAf//AWAAAAMAoAAAAwAAAwB7rAk=
        """.trimIndent()

        val track = RtspSdpParser.parseVideoTrack(sdp, "rtsp://192.168.8.2:554/H264Stream/")
        assertNotNull(track)
        track!!
        assertEquals(RtspSdpParser.VideoCodecType.H265, track.codec)
        assertEquals(96, track.payloadType)
        assertEquals(90000, track.clockRate)
        assertEquals("rtsp://192.168.8.2:554/H264Stream/trackID=0", track.controlUrl)
        // 应按 VPS -> SPS -> PPS 顺序提取并补齐 Annex-B 00 00 00 01 起始码
        assertEquals(3, track.csdUnits.size)
        assertEquals(32, (track.csdUnits[0][4].toInt() ushr 1) and 0x3F) // VPS
        assertEquals(33, (track.csdUnits[1][4].toInt() ushr 1) and 0x3F) // SPS
        assertEquals(34, (track.csdUnits[2][4].toInt() ushr 1) and 0x3F) // PPS
    }

    @Test
    fun parsesH264SdpIgnoringAudioTrackAndAuthHeaders() {
        val sdp = """
            v=0
            m=audio 0 RTP/AVP 97
            a=rtpmap:97 MPEG4-GENERIC/16000/1
            a=control:trackID=1
            m=video 0 RTP/AVP 96
            a=rtpmap:96 H264/90000
            a=fmtp:96 packetization-mode=1; sprop-parameter-sets=Z0IAKeKQFge2BqwYBBuHiRFQ,aM48gA==
            a=control:rtsp://192.168.8.2:554/stream/video
        """.trimIndent()

        val track = RtspSdpParser.parseVideoTrack(sdp, "rtsp://192.168.8.2:554/stream")!!
        assertEquals(RtspSdpParser.VideoCodecType.H264, track.codec)
        assertEquals("rtsp://192.168.8.2:554/stream/video", track.controlUrl)
        assertEquals(2, track.csdUnits.size)
        assertEquals(7, track.csdUnits[0][4].toInt() and 0x1F) // SPS
        assertEquals(8, track.csdUnits[1][4].toInt() and 0x1F) // PPS

        val url = RtspSdpParser.parseUrl("rtsp://admin:12345@192.168.8.2:554/H264Stream")
        assertEquals("rtsp://192.168.8.2:554/H264Stream", url.cleanUrl)
        assertEquals("admin", url.username)
        assertEquals("12345", url.password)

        val session = RtspSdpParser.parseSessionHeader("abc123;timeout=45")!!
        assertEquals("abc123", session.sessionId)
        assertEquals(45, session.timeoutSec)

        assertEquals(5000 to 5001, RtspSdpParser.parseServerPorts("RTP/AVP/UDP;unicast;client_port=40000-40001;server_port=5000-5001"))
        assertEquals(0 to 1, RtspSdpParser.parseInterleavedChannels("RTP/AVP/TCP;unicast;interleaved=0-1"))

        val digest = RtspSdpParser.buildAuthorizationHeader(
            method = "DESCRIBE",
            uri = url.cleanUrl,
            username = url.username,
            password = url.password,
            wwwAuthenticate = "Digest realm=\"RTSP\", nonce=\"0123456789abcdef\"",
        )
        assertNotNull(digest)
        assertTrue(digest!!.startsWith("Digest username=\"admin\""))
    }

    @Test
    fun depacketizesHevcFuWithSeqWrapAndDropsCorruptedFrame() {
        val dep = RtpVideoDepacketizer(RtspSdpParser.VideoCodecType.H265, expectedPayloadType = 96)

        // 构造一个跨越 seq 65535 -> 0 的 HEVC FU IDR 关键帧 (type 19)
        // PayloadHdr: type=49 -> byte0 = (49 << 1) = 0x62, byte1 = 0x01
        val fu1 = rtpPacket(
            pt = 96,
            seq = 65535,
            ts = 90000L,
            marker = false,
            payload = byteArrayOf(0x62, 0x01, (0x80 or 19).toByte(), 0x11, 0x22),
        )
        val fu2 = rtpPacket(
            pt = 96,
            seq = 0,
            ts = 90000L,
            marker = true,
            payload = byteArrayOf(0x62, 0x01, (0x40 or 19).toByte(), 0x33, 0x44),
        )

        assertTrue(dep.pushRtpPacket(fu1).isEmpty())
        val aus = dep.pushRtpPacket(fu2)
        assertEquals(1, aus.size)
        assertTrue(aus[0].isKeyFrame)
        assertEquals(0L, aus[0].presentationTimeUs)
        // 重组后的 NAL: 00 00 00 01 + [(19 << 1)=0x26, 0x01] + 11 22 33 44
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0x11, 0x22, 0x33, 0x44),
            aus[0].data,
        )

        // 中途丢包（seq 1 -> 3，缺少 seq 2）应直接丢弃残缺帧
        val broken1 = rtpPacket(96, seq = 1, ts = 93600L, marker = false, payload = byteArrayOf(0x62, 0x01, (0x80 or 1).toByte(), 0xAA.toByte()))
        val brokenEnd = rtpPacket(96, seq = 3, ts = 93600L, marker = true, payload = byteArrayOf(0x62, 0x01, (0x40 or 1).toByte(), 0xBB.toByte()))
        assertTrue(dep.pushRtpPacket(broken1).isEmpty())
        assertTrue(dep.pushRtpPacket(brokenEnd).isEmpty())
        assertEquals(1L, dep.droppedIncompleteFrames)

        // 下一正常单 NAL P 帧（ts 间隔 3600 -> 40ms = 40000us）立即恢复
        val okP = rtpPacket(96, seq = 4, ts = 97200L, marker = true, payload = byteArrayOf(0x02, 0x01, 0x55, 0x66))
        val pAus = dep.pushRtpPacket(okP)
        assertEquals(1, pAus.size)
        assertFalse(pAus[0].isKeyFrame)
        assertEquals(80_000L, pAus[0].presentationTimeUs)
    }

    @Test
    fun depacketizesAvcStapAAndFuA() {
        val dep = RtpVideoDepacketizer(RtspSdpParser.VideoCodecType.H264, expectedPayloadType = 96)

        // STAP-A: SPS (0x67, 0x42) + PPS (0x68, 0xCE)
        val stapPayload = byteArrayOf(
            24,
            0, 2, 0x67, 0x42,
            0, 2, 0x68, 0xCE.toByte(),
        )
        val stapOut = dep.pushRtpPacket(rtpPacket(96, seq = 10, ts = 1000L, marker = true, payload = stapPayload))
        assertEquals(1, stapOut.size)
        assertTrue(stapOut[0].hasParameterSets)
        assertEquals(2, dep.latestParameterSets().size)

        // FU-A IDR (type=5, NRI=0x60 -> indicator 0x7C)
        val f1 = rtpPacket(96, seq = 11, ts = 4600L, marker = false, payload = byteArrayOf(0x7C, (0x80 or 5).toByte(), 0x01))
        val f2 = rtpPacket(96, seq = 12, ts = 4600L, marker = true, payload = byteArrayOf(0x7C, (0x40 or 5).toByte(), 0x02))
        assertTrue(dep.pushRtpPacket(f1).isEmpty())
        val idrOut = dep.pushRtpPacket(f2)
        assertEquals(1, idrOut.size)
        assertTrue(idrOut[0].isKeyFrame)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0x01, 0x02), idrOut[0].data)
        assertEquals(40_000L, idrOut[0].presentationTimeUs)
    }

    private fun rtpPacket(
        pt: Int,
        seq: Int,
        ts: Long,
        marker: Boolean,
        payload: ByteArray,
    ): ByteArray {
        val out = ByteArray(12 + payload.size)
        out[0] = 0x80.toByte() // V=2
        out[1] = ((if (marker) 0x80 else 0) or (pt and 0x7F)).toByte()
        out[2] = ((seq ushr 8) and 0xFF).toByte()
        out[3] = (seq and 0xFF).toByte()
        out[4] = ((ts ushr 24) and 0xFF).toByte()
        out[5] = ((ts ushr 16) and 0xFF).toByte()
        out[6] = ((ts ushr 8) and 0xFF).toByte()
        out[7] = (ts and 0xFF).toByte()
        payload.copyInto(out, 12)
        return out
    }
}
