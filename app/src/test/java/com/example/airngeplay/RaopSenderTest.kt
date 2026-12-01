package com.example.airngeplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Covers the parts of the RAOP wire format that are easy to get wrong: the RTP
 * header, the byte order of the PCM payload, the NTP timestamps and the two control
 * channel packets.
 */
class RaopSenderTest {

    @Test
    fun rtpHeaderUsesPayloadType96WithAMarkerOnTheFirstPacket() {
        val header = RaopSender.buildRtpHeader(
            sequence = 0x1234,
            timestamp = 0x0000_ABCD.toInt(),
            ssrc = 0xDEAD_BEEF.toInt(),
            marker = true,
        )

        assertEquals(RaopSender.RTP_HEADER_SIZE, header.size)
        assertEquals(0x80.toByte(), header[0])
        assertEquals(0xE0.toByte(), header[1])
        assertEquals(0x1234, RaopSender.readUInt16(header, 2))
        assertEquals(0x0000_ABCD.toInt(), RaopSender.readUInt32(header, 4))
        assertEquals(0xDEAD_BEEF.toInt(), RaopSender.readUInt32(header, 8))
    }

    @Test
    fun rtpHeaderDropsTheMarkerOnLaterPackets() {
        val header = RaopSender.buildRtpHeader(1, 352, 1, marker = false)
        assertEquals(0x60.toByte(), header[1])
    }

    @Test
    fun pcmIsSwappedToBigEndian() {
        // 0x1234 sits in memory as 34 12 and has to reach the wire as 12 34.
        val pcm = byteArrayOf(0x34, 0x12, 0xCC.toByte(), 0xBB.toByte())
        val out = ByteArray(pcm.size)

        RaopSender.swapToBigEndian(pcm, out, 0)

        assertArrayEquals(byteArrayOf(0x12, 0x34, 0xBB.toByte(), 0xCC.toByte()), out)
    }

    @Test
    fun audioPacketIsTheRtpHeaderFollowedByBigEndianPcm() {
        val pcm = ByteArray(RaopSender.PAYLOAD_BYTES) { (it % 256).toByte() }
        val packet = ByteArray(RaopSender.RTP_HEADER_SIZE + pcm.size)

        RaopSender.buildRtpHeader(0, 0, 0x1122_3344.toInt(), marker = true).copyInto(packet)
        RaopSender.swapToBigEndian(pcm, packet, RaopSender.RTP_HEADER_SIZE)

        assertEquals(RaopSender.RTP_HEADER_SIZE + RaopSender.PAYLOAD_BYTES, packet.size)
        assertEquals(0xE0.toByte(), packet[1])
        // The first sample was 0x0001 in memory, so 0x0100 on the wire.
        assertEquals(0x01.toByte(), packet[RaopSender.RTP_HEADER_SIZE])
        assertEquals(0x00.toByte(), packet[RaopSender.RTP_HEADER_SIZE + 1])
    }

    @Test
    fun ntpTimestampUsesTheNtpEpoch() {
        val timestamp = RaopSender.toNtpTimestamp(1_500_000_000_000L)

        assertEquals(3_708_988_800L, RaopSender.ntpSeconds(timestamp))
        assertEquals(0L, RaopSender.ntpFraction(timestamp))
    }

    @Test
    fun ntpFractionCarriesTheSubSecondPart() {
        val timestamp = RaopSender.toNtpTimestamp(1_500_000_000_123L)

        assertEquals(3_708_988_800L, RaopSender.ntpSeconds(timestamp))
        assertEquals(528_280_977L, RaopSender.ntpFraction(timestamp))
    }

    @Test
    fun ntpTimestampHandlesTimesBeforeTheUnixEpoch() {
        val timestamp = RaopSender.toNtpTimestamp(-500L)

        assertEquals(2_208_988_799L, RaopSender.ntpSeconds(timestamp))
        assertEquals(0x8000_0000L, RaopSender.ntpFraction(timestamp))
    }

    @Test
    fun syncPacketCarriesThePositionWithAndWithoutTheLatency() {
        val ntp = RaopSender.toNtpTimestamp(1_500_000_000_000L)
        val latency = RaopSender.DEFAULT_LATENCY_SAMPLES

        val packet = RaopSender.buildSyncPacket(
            rtpTimestampWithoutLatency = 0,
            ntpTimestamp = ntp,
            rtpTimestampWithLatency = latency,
            first = true,
        )

        assertEquals(20, packet.size)
        assertEquals(0x90.toByte(), packet[0])
        assertEquals(0xD4.toByte(), packet[1])
        assertEquals(7, RaopSender.readUInt16(packet, 2))
        assertEquals(0, RaopSender.readUInt32(packet, 4))
        assertEquals(ntp, RaopSender.readUInt64(packet, 8))
        assertEquals(latency, RaopSender.readUInt32(packet, 16))
    }

    @Test
    fun laterSyncPacketsAreNotFlaggedAsTheFirstOne() {
        val packet = RaopSender.buildSyncPacket(0, 0L, 88_200, first = false)
        assertEquals(0x80.toByte(), packet[0])
        assertEquals(0xD4.toByte(), packet[1])
    }

    @Test
    fun timingReplyEchoesTheReferenceTimeAndCarriesBothTimestamps() {
        val received = RaopSender.toNtpTimestamp(1_500_000_000_000L)
        val sent = RaopSender.toNtpTimestamp(1_500_000_000_500L)

        val packet = RaopSender.buildTimingReply(
            sequence = 7,
            referenceTime = 0x0102_0304_0506_0708L,
            receivedAt = received,
            sentAt = sent,
        )

        assertEquals(32, packet.size)
        assertEquals(0x80.toByte(), packet[0])
        assertEquals(0xD3.toByte(), packet[1])
        assertEquals(7, RaopSender.readUInt16(packet, 2))
        assertEquals(0, RaopSender.readUInt32(packet, 4))
        assertEquals(0x0102_0304_0506_0708L, RaopSender.readUInt64(packet, 8))
        assertEquals(received, RaopSender.readUInt64(packet, 16))
        assertEquals(sent, RaopSender.readUInt64(packet, 24))
    }
}
