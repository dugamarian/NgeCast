package com.example.airngeplay

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * AirTunes (RAOP, AirPlay 1) sender.
 *
 * Deliberately free of Android APIs so the wire format can be unit tested on the JVM
 * and the exact same code can drive a speaker from a desktop harness.
 *
 * The target receiver advertises `et=0` (no RSA/AES key exchange) and `cn=0` (raw PCM
 * instead of ALAC), so the session is plain L16/44100/2 carried over RTP.
 *
 * The handshake is the classic AirTunes one:
 * ```
 * OPTIONS -> ANNOUNCE -> SETUP -> RECORD
 * ```
 * `SETUP` carries the local UDP ports for the control and timing channels; the reply
 * carries the receiver's `server_port` (where the audio RTP goes), `control_port`
 * (where our sync packets go) and `timing_port` (where our timing requests go).
 *
 * Two details are easy to get wrong and cost a lot of debugging time:
 *  - the request URI is `rtsp://<our own ip>/<random id>`, not the receiver's address;
 *  - the `c=` line of the SDP carries the *receiver's* address.
 * Receivers answer `400 Bad Request` to the SETUP when either is wrong.
 */
class RaopSender(
    private val host: String,
    private val port: Int = DEFAULT_PORT,
    private val latencySamples: Int = DEFAULT_LATENCY_SAMPLES,
    private val logger: (String) -> Unit = {},
) {

    private val running = AtomicBoolean(false)

    private lateinit var rtsp: RtspClient
    private lateinit var audioSocket: DatagramSocket
    private lateinit var controlSocket: DatagramSocket
    private lateinit var timingSocket: DatagramSocket
    private lateinit var receiverAddress: InetAddress

    private var sessionId: String? = null
    private var audioPort = DEFAULT_AUDIO_PORT
    private var receiverControlPort = DEFAULT_CONTROL_PORT
    private var receiverTimingPort = DEFAULT_TIMING_PORT

    /** RTP sequence number of the next audio packet. */
    private var sequence = 0

    /**
     * RTP clock of the next audio packet, in frames.
     *
     * The clock starts at the latency offset: AirPlay counts the latency into the
     * timestamps it puts on the wire, and the sync packet points back at the same
     * position without it.
     */
    @Volatile
    private var rtpTimestamp = latencySamples

    private val ssrc: Int = Random.nextInt()

    /** Recently sent RTP packets, indexed by `seq % HISTORY_SIZE`, for retransmission. */
    private var timingRequests = 0

    private val history = arrayOfNulls<ByteArray>(HISTORY_SIZE)

    private val firstSyncPending = AtomicBoolean(true)
    private val firstAudioPending = AtomicBoolean(true)

    /** URI of the session; AirTunes identifies it by our own address. */
    private var sessionUri = ""

    // ------------------------------------------------------------------ lifecycle

    /**
     * Performs the RTSP handshake and opens the UDP channels. Throws if the receiver
     * refuses the session.
     */
    fun start() {
        check(running.compareAndSet(false, true)) { "RaopSender is already running" }
        try {
            receiverAddress = InetAddress.getByName(host)

            // The receiver needs to know where to send timing and control packets, so
            // these local ports have to exist before SETUP goes out.
            controlSocket = DatagramSocket()
            timingSocket = DatagramSocket()

            rtsp = RtspClient(host, port)
            rtsp.connect()

            // AirTunes identifies the session by *our* address plus a random number.
            val localAddress = rtsp.localAddress ?: receiverAddress
            val announceId = Random.nextInt(100_000_000, 1_000_000_000)
            sessionUri = "rtsp://${localAddress.hostAddress}/$announceId"

            val options = rtsp.request("OPTIONS", "*")
            require(options.code == 200) {
                "OPTIONS rejected with ${options.code} ${options.reason}"
            }

            val announce = rtsp.request(
                method = "ANNOUNCE",
                uri = sessionUri,
                headers = listOf("Content-Type" to "application/sdp"),
                body = buildSdp(announceId, localAddress),
            )
            require(announce.code == 200) {
                "ANNOUNCE rejected with ${announce.code} ${announce.reason}"
            }

            val setup = rtsp.request(
                method = "SETUP",
                uri = sessionUri,
                headers = listOf(
                    "Transport" to "RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;" +
                        "control_port=${controlSocket.localPort};" +
                        "timing_port=${timingSocket.localPort}",
                ),
            )
            require(setup.code == 200) { "SETUP rejected with ${setup.code} ${setup.reason}" }
            sessionId = setup.header("session")

            val transport = setup.header("transport").orEmpty()
            audioPort = transportParameter(transport, "server_port") ?: DEFAULT_AUDIO_PORT
            receiverControlPort = transportParameter(transport, "control_port") ?: DEFAULT_CONTROL_PORT
            receiverTimingPort = transportParameter(transport, "timing_port") ?: DEFAULT_TIMING_PORT
            logger(
                "SETUP: session=${sessionId ?: "-"} server_port=$audioPort " +
                    "control_port=$receiverControlPort timing_port=$receiverTimingPort"
            )

            // Answer timing requests before RECORD so the receiver can measure the
            // clock offset as soon as the stream starts.
            startTimingThread()

            audioSocket = DatagramSocket()

            val record = try {
                rtsp.request(
                    method = "RECORD",
                    uri = sessionUri,
                    headers = listOfNotNull(
                        sessionId?.let { "Session" to it },
                        "Range" to "npt=0-",
                        "RTP-Info" to "seq=$sequence;rtptime=$rtpTimestamp",
                    ),
                    timeoutMs = RECORD_TIMEOUT_MS,
                )
            } catch (e: SocketTimeoutException) {
                // Some receivers only answer RECORD once the first audio packet
                // arrived, so a silent receiver is not necessarily a failure.
                logger("RECORD was not answered, continuing anyway")
                null
            }
            if (record != null && record.code != 200) {
                logger("RECORD answered with ${record.code} ${record.reason}")
            } else if (record != null) {
                logger("RECORD accepted")
            }

            startControlThread()
            startSyncThread()
            startKeepaliveThread()
        } catch (t: Throwable) {
            closeSockets()
            running.set(false)
            throw t
        }
    }

    /**
     * Sends one chunk of little-endian PCM16 stereo samples.
     *
     * The payload is byte swapped to big endian on the way out: RTP's L16 format is
     * always in network byte order.
     */
    fun send(pcm: ByteArray) {
        if (!running.get()) return
        require(pcm.size % BYTES_PER_FRAME == 0) {
            "PCM chunk of ${pcm.size} bytes is not a whole number of stereo frames"
        }
        val frames = pcm.size / BYTES_PER_FRAME

        // The first sync packet has to precede the first audio packet so the receiver
        // knows where the stream starts.
        if (firstSyncPending.compareAndSet(true, false)) {
            sendSyncPacket(first = true)
        }

        val packet = ByteArray(RTP_HEADER_SIZE + pcm.size)
        val marker = firstAudioPending.getAndSet(false)
        buildRtpHeader(sequence, rtpTimestamp, ssrc, marker).copyInto(packet)
        swapToBigEndian(pcm, packet, RTP_HEADER_SIZE)

        history[sequence % HISTORY_SIZE] = packet
        audioSocket.send(DatagramPacket(packet, packet.size, receiverAddress, audioPort))
        sequence = (sequence + 1) and 0xFFFF
        rtpTimestamp = (rtpTimestamp + frames) and 0xFFFF_FFFF.toInt()
    }

    /**
     * Sets the receiver volume, [step] from 0 (mute) to [VOLUME_STEPS]. AirPlay maps
     * -30 dB..0 dB onto its slider and uses -144 for mute. Blocks on the network.
     */
    fun setVolume(step: Int) {
        val clamped = step.coerceIn(0, VOLUME_STEPS)
        val db = if (clamped == 0) -144.0 else -30.0 + 30.0 * clamped / VOLUME_STEPS
        try {
            val reply = rtsp.request(
                method = "SET_PARAMETER",
                uri = sessionUri,
                headers = listOfNotNull(
                    sessionId?.let { "Session" to it },
                    "Content-Type" to "text/parameters",
                ),
                body = "volume: %.6f\r\n".format(java.util.Locale.ROOT, db),
                timeoutMs = 2_000,
            )
            logger("volume $clamped/$VOLUME_STEPS answered with ${reply.code}")
        } catch (e: IOException) {
            logger("volume failed: ${e.message}")
        }
    }

    /** Tears the session down and releases every socket. */
    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            rtsp.request(
                method = "TEARDOWN",
                uri = sessionUri,
                headers = listOfNotNull(sessionId?.let { "Session" to it }),
                timeoutMs = 1_000,
            )
        } catch (e: IOException) {
            logger("TEARDOWN failed: ${e.message}")
        }
        closeSockets()
    }

    // ------------------------------------------------------------------ background threads

    private fun startTimingThread() {
        thread(name = "raop-timing") {
            timingSocket.soTimeout = TIMING_POLL_MS
            var lastRequestAt = 0L
            while (running.get()) {
                try {
                    val packet = DatagramPacket(ByteArray(TIMING_PACKET_SIZE), TIMING_PACKET_SIZE)
                    timingSocket.receive(packet)
                    handleTimingPacket(packet)
                } catch (e: SocketTimeoutException) {
                    // Receivers normally ask for the timing themselves, but some wait
                    // for the sender to start the exchange.
                    val now = System.currentTimeMillis()
                    if (now - lastRequestAt > TIMING_REQUEST_INTERVAL_MS) {
                        lastRequestAt = now
                        sendTimingRequest()
                    }
                } catch (e: IOException) {
                    if (running.get()) logger("timing socket error: ${e.message}")
                    return@thread
                }
            }
        }
    }

    private fun handleTimingPacket(packet: DatagramPacket) {
        val type = packet.data.getOrNull(1)?.toInt()?.and(0xFF) ?: return
        when (type) {
            TIMING_REQUEST -> {
                if (timingRequests++ == 0) logger("first timing request from the receiver")
                val receivedAt = toNtpTimestamp(System.currentTimeMillis())
                val reply = buildTimingReply(
                    sequence = readUInt16(packet.data, 2),
                    // The reply echoes the requester's send time (bytes 24..31) as the reference.
                    referenceTime = readUInt64(packet.data, 24),
                    receivedAt = receivedAt,
                    sentAt = toNtpTimestamp(System.currentTimeMillis()),
                )
                timingSocket.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
            }

            TIMING_REPLY -> logger("timing reply from ${packet.address}")

            else -> logger("unknown timing packet 0x${type.toString(16)}")
        }
    }

    private fun sendTimingRequest() {
        val request = ByteArray(TIMING_PACKET_SIZE)
        request[0] = 0x80.toByte()
        request[1] = TIMING_REQUEST.toByte()
        writeUInt16(request, 2, SYNC_SEQUENCE)
        timingSocket.send(DatagramPacket(request, request.size, receiverAddress, receiverTimingPort))
    }

    private fun startControlThread() {
        thread(name = "raop-control") {
            controlSocket.soTimeout = CONTROL_POLL_MS
            while (running.get()) {
                try {
                    val packet = DatagramPacket(ByteArray(CONTROL_PACKET_SIZE), CONTROL_PACKET_SIZE)
                    controlSocket.receive(packet)
                    val type = packet.data.getOrNull(1)?.toInt()?.and(0xFF)
                    when (type) {
                        RESEND_REQUEST -> resend(
                            first = readUInt16(packet.data, 4),
                            count = readUInt16(packet.data, 6),
                        )

                        else -> logger("unknown control packet 0x${type?.toString(16)}")
                    }
                } catch (e: SocketTimeoutException) {
                    // Keep waiting.
                } catch (e: IOException) {
                    if (running.get()) logger("control socket error: ${e.message}")
                    return@thread
                }
            }
        }
    }

    /**
     * Answers a retransmit request: each packet goes back to the receiver's control
     * port as `0x80 0xD6 <seq>` followed by the original RTP packet. Packets that fell
     * out of the history are skipped; the receiver then plays silence for them.
     */
    private fun resend(first: Int, count: Int) {
        logger("resend seq=$first count=$count")
        for (i in 0 until minOf(count, HISTORY_SIZE)) {
            val seq = (first + i) and 0xFFFF
            val original = history[seq % HISTORY_SIZE] ?: continue
            if (readUInt16(original, 2) != seq) continue
            val reply = ByteArray(RESEND_HEADER_SIZE + original.size)
            reply[0] = 0x80.toByte()
            reply[1] = RESEND_REPLY.toByte()
            writeUInt16(reply, 2, 1)
            original.copyInto(reply, RESEND_HEADER_SIZE)
            controlSocket.send(DatagramPacket(reply, reply.size, receiverAddress, receiverControlPort))
        }
    }

    private fun startSyncThread() {
        thread(name = "raop-sync") {
            while (running.get()) {
                Thread.sleep(SYNC_INTERVAL_MS.toLong())
                if (!running.get()) return@thread
                // The first sync packet goes out together with the first audio packet.
                if (firstSyncPending.get()) continue
                try {
                    sendSyncPacket(first = false)
                } catch (e: IOException) {
                    logger("sync failed: ${e.message}")
                }
            }
        }
    }

    /**
     * Tells the receiver which RTP timestamp maps to which wall clock time.
     *
     * The packet carries the position without the latency offset in one field and
     * with it in another; the difference between the two is the latency we announce.
     */
    private fun sendSyncPacket(first: Boolean) {
        val withLatency = rtpTimestamp
        val withoutLatency = (withLatency - latencySamples) and 0xFFFF_FFFF.toInt()
        val packet = buildSyncPacket(
            rtpTimestampWithoutLatency = withoutLatency,
            ntpTimestamp = toNtpTimestamp(System.currentTimeMillis()),
            rtpTimestampWithLatency = withLatency,
            first = first,
        )
        controlSocket.send(
            DatagramPacket(packet, packet.size, receiverAddress, receiverControlPort)
        )
    }

    private fun startKeepaliveThread() {
        thread(name = "raop-keepalive") {
            while (running.get()) {
                Thread.sleep(KEEPALIVE_INTERVAL_MS.toLong())
                if (!running.get()) return@thread
                try {
                    rtsp.request("OPTIONS", "*", timeoutMs = 2_000)
                } catch (e: IOException) {
                    logger("keepalive failed: ${e.message}")
                }
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun closeSockets() {
        runCatching { audioSocket.close() }
        runCatching { controlSocket.close() }
        runCatching { timingSocket.close() }
        runCatching { rtsp.close() }
    }

    /**
     * The session description.
     *
     * `c=` carries the receiver's address and `o=` ours; receivers reject the
     * session when that is the other way round.
     */
    private fun buildSdp(announceId: Int, localAddress: InetAddress): String {
        val ourIp = localAddress.hostAddress
        val theirIp = receiverAddress.hostAddress
        return buildString {
            append("v=0\r\n")
            append("o=iTunes ").append(announceId).append(" 0 IN IP4 ").append(ourIp).append("\r\n")
            append("s=iTunes\r\n")
            append("c=IN IP4 ").append(theirIp).append("\r\n")
            append("t=0 0\r\n")
            append("m=audio 0 RTP/AVP 96\r\n")
            append("a=rtpmap:96 L16/").append(SAMPLE_RATE).append('/').append(CHANNELS).append("\r\n")
            append("\r\n")
        }
    }

    private fun transportParameter(transport: String, name: String): Int? =
        transport.split(';')
            .firstOrNull { it.trim().startsWith("$name=") }
            ?.substringAfter('=')
            ?.trim()
            ?.toIntOrNull()

    companion object {
        const val SAMPLE_RATE = 44_100
        const val CHANNELS = 2
        const val BYTES_PER_FRAME = CHANNELS * 2
        const val FRAMES_PER_PACKET = 352
        const val PAYLOAD_BYTES = FRAMES_PER_PACKET * BYTES_PER_FRAME
        const val RTP_HEADER_SIZE = 12

        const val DEFAULT_PORT = 1024
        const val DEFAULT_LATENCY_SAMPLES = 88_200 // two seconds, the usual AirPlay 1 delay

        private const val DEFAULT_AUDIO_PORT = 6000
        private const val DEFAULT_CONTROL_PORT = 6001
        private const val DEFAULT_TIMING_PORT = 6002

        private const val TIMING_PACKET_SIZE = 32
        private const val CONTROL_PACKET_SIZE = 64

        private const val TIMING_REQUEST = 0xD2
        private const val TIMING_REPLY = 0xD3
        private const val RESEND_REQUEST = 0xD5
        private const val RESEND_REPLY = 0xD6

        const val VOLUME_STEPS = 30
        const val INITIAL_VOLUME_STEP = 15
        private const val RESEND_HEADER_SIZE = 4

        /** About eight seconds of audio: comfortably longer than the 2 s latency. */
        private const val HISTORY_SIZE = 1024

        /** AirTunes uses this sequence number in the control channel. */
        private const val SYNC_SEQUENCE = 0x0007

        private const val TIMING_POLL_MS = 500
        private const val CONTROL_POLL_MS = 1_000
        private const val TIMING_REQUEST_INTERVAL_MS = 3_000
        private const val SYNC_INTERVAL_MS = 1_000
        private const val KEEPALIVE_INTERVAL_MS = 30_000
        /** The Bose only answers RECORD after its first clock sync, which can take ~5 s. */
        private const val RECORD_TIMEOUT_MS = 10_000

        /** Seconds between the NTP epoch (1900) and the Unix epoch (1970). */
        private const val NTP_EPOCH_OFFSET = 2_208_988_800L

        /**
         * Converts Unix milliseconds into a 64 bit NTP timestamp: 32 bits of seconds
         * since 1900 followed by 32 bits of fraction.
         */
        fun toNtpTimestamp(millisSinceEpoch: Long): Long {
            val seconds = Math.floorDiv(millisSinceEpoch, 1_000L) + NTP_EPOCH_OFFSET
            val fraction = Math.floorMod(millisSinceEpoch, 1_000L) * 0x1_0000_0000L / 1_000L
            return (seconds shl 32) or (fraction and 0xFFFF_FFFFL)
        }

        /** Seconds part of an NTP timestamp. */
        fun ntpSeconds(timestamp: Long): Long = timestamp ushr 32

        /** Fraction part of an NTP timestamp. */
        fun ntpFraction(timestamp: Long): Long = timestamp and 0xFFFF_FFFFL

        /** Builds the 12 byte RTP header for an L16 audio packet. */
        fun buildRtpHeader(sequence: Int, timestamp: Int, ssrc: Int, marker: Boolean): ByteArray {
            val header = ByteArray(RTP_HEADER_SIZE)
            header[0] = 0x80.toByte()
            header[1] = (RTP_PAYLOAD_TYPE or if (marker) RTP_MARKER else 0).toByte()
            writeUInt16(header, 2, sequence)
            writeUInt32(header, 4, timestamp)
            writeUInt32(header, 8, ssrc)
            return header
        }

        /**
         * Copies little-endian PCM16 into [dst] as big-endian, the byte order RTP's
         * L16 payload uses.
         */
        fun swapToBigEndian(source: ByteArray, dst: ByteArray, dstOffset: Int) {
            var i = 0
            while (i + 1 < source.size) {
                dst[dstOffset + i] = source[i + 1]
                dst[dstOffset + i + 1] = source[i]
                i += 2
            }
        }

        /**
         * Builds a control channel sync packet.
         *
         * ```
         * 0      leader (0x90 for the first packet, 0x80 afterwards)
         * 1      type, always 0xD4
         * 2..3   sequence number, AirTunes uses 7
         * 4..7   RTP timestamp without the latency offset
         * 8..15  NTP timestamp of the moment the audio was sent
         * 16..19 RTP timestamp with the latency offset
         * ```
         */
        fun buildSyncPacket(
            rtpTimestampWithoutLatency: Int,
            ntpTimestamp: Long,
            rtpTimestampWithLatency: Int,
            first: Boolean,
        ): ByteArray {
            val packet = ByteArray(SYNC_PACKET_SIZE)
            packet[0] = if (first) 0x90.toByte() else 0x80.toByte()
            packet[1] = 0xD4.toByte()
            writeUInt16(packet, 2, SYNC_SEQUENCE)
            writeUInt32(packet, 4, rtpTimestampWithoutLatency)
            writeUInt64(packet, 8, ntpTimestamp)
            writeUInt32(packet, 16, rtpTimestampWithLatency)
            return packet
        }

        /**
         * Builds a control channel timing reply.
         *
         * ```
         * 0      leader
         * 1      type, 0xD3
         * 2..3   sequence number
         * 4..7   filler
         * 8..15  reference time, echoed from the request
         * 16..23 NTP time the request was received
         * 24..31 NTP time the reply was sent
         * ```
         */
        fun buildTimingReply(
            sequence: Int,
            referenceTime: Long,
            receivedAt: Long,
            sentAt: Long,
        ): ByteArray {
            val packet = ByteArray(TIMING_PACKET_SIZE)
            packet[0] = 0x80.toByte()
            packet[1] = TIMING_REPLY.toByte()
            writeUInt16(packet, 2, sequence)
            writeUInt64(packet, 8, referenceTime)
            writeUInt64(packet, 16, receivedAt)
            writeUInt64(packet, 24, sentAt)
            return packet
        }

        private const val RTP_PAYLOAD_TYPE = 0x60
        private const val RTP_MARKER = 0x80
        private const val SYNC_PACKET_SIZE = 20

        fun writeUInt16(dst: ByteArray, offset: Int, value: Int) {
            dst[offset] = (value ushr 8).toByte()
            dst[offset + 1] = value.toByte()
        }

        fun writeUInt32(dst: ByteArray, offset: Int, value: Int) {
            dst[offset] = (value ushr 24).toByte()
            dst[offset + 1] = (value ushr 16).toByte()
            dst[offset + 2] = (value ushr 8).toByte()
            dst[offset + 3] = value.toByte()
        }

        fun writeUInt64(dst: ByteArray, offset: Int, value: Long) {
            writeUInt32(dst, offset, (value ushr 32).toInt())
            writeUInt32(dst, offset + 4, value.toInt())
        }

        fun readUInt16(src: ByteArray, offset: Int): Int =
            ((src[offset].toInt() and 0xFF) shl 8) or (src[offset + 1].toInt() and 0xFF)

        fun readUInt32(src: ByteArray, offset: Int): Int =
            ((src[offset].toInt() and 0xFF) shl 24) or
                ((src[offset + 1].toInt() and 0xFF) shl 16) or
                ((src[offset + 2].toInt() and 0xFF) shl 8) or
                (src[offset + 3].toInt() and 0xFF)

        fun readUInt64(src: ByteArray, offset: Int): Long =
            (readUInt32(src, offset).toLong() shl 32) or
                (readUInt32(src, offset + 4).toLong() and 0xFFFF_FFFFL)
    }
}
