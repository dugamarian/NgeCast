package com.example.airngeplay

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Minimal RTSP/1.0 client over TCP.
 *
 * AirPlay receivers speak RTSP on the port they advertise over mDNS (1024 for the
 * `_raop._tcp` service). Only the handful of methods the RAOP handshake needs are
 * implemented here.
 */
class RtspClient(
    private val host: String,
    private val port: Int,
    private val timeoutMs: Int = 5_000,
) {
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var cseq = 0

    /** Address the receiver sees us coming from; used for the SDP and the request URI. */
    val localAddress: InetAddress? get() = socket?.localAddress

    data class Response(
        val code: Int,
        val reason: String,
        val headers: Map<String, String>,
    ) {
        fun header(name: String): String? = headers[name.lowercase()]
    }

    fun connect() {
        val s = Socket()
        s.connect(InetSocketAddress(host, port), timeoutMs)
        s.soTimeout = timeoutMs
        s.tcpNoDelay = true
        socket = s
        input = BufferedInputStream(s.getInputStream())
        output = BufferedOutputStream(s.getOutputStream())
    }

    /**
     * Sends a request and reads the response.
     *
     * @param timeoutMs how long to wait for the response; a timeout raises
     *   [SocketTimeoutException] instead of [IOException].
     */
    @Synchronized
    fun request(
        method: String,
        uri: String,
        headers: List<Pair<String, String>> = emptyList(),
        body: String? = null,
        timeoutMs: Int = this.timeoutMs,
    ): Response {
        send(method, uri, headers, body)
        socket?.soTimeout = timeoutMs
        return readResponse()
    }

    /** Sends a request without waiting for a response. */
    fun send(
        method: String,
        uri: String,
        headers: List<Pair<String, String>> = emptyList(),
        body: String? = null,
    ) {
        val out = output ?: throw IOException("RTSP client is not connected")
        cseq += 1

        val payload = body?.toByteArray(Charsets.UTF_8)
        val request = StringBuilder()
        request.append(method).append(' ').append(uri).append(" RTSP/1.0\r\n")
        request.append("CSeq: ").append(cseq).append("\r\n")
        request.append("User-Agent: ").append(USER_AGENT).append("\r\n")
        for ((name, value) in headers) {
            request.append(name).append(": ").append(value).append("\r\n")
        }
        if (payload != null) {
            request.append("Content-Length: ").append(payload.size).append("\r\n")
        }
        request.append("\r\n")

        out.write(request.toString().toByteArray(Charsets.UTF_8))
        if (payload != null) out.write(payload)
        out.flush()
    }

    fun close() {
        try {
            socket?.close()
        } catch (_: IOException) {
            // Nothing useful to do while tearing the connection down.
        }
        socket = null
        input = null
        output = null
    }

    private fun readResponse(): Response {
        val stream = input ?: throw IOException("RTSP client is not connected")
        val statusLine = readLine(stream) ?: throw IOException("RTSP connection closed by peer")
        val parts = statusLine.split(' ', limit = 3)
        check(parts.size >= 2 && parts[1].toIntOrNull() != null) {
            "Malformed RTSP status line: $statusLine"
        }
        val code = parts[1].toInt()
        val reason = parts.getOrElse(2) { "" }

        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(stream) ?: break
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator > 0) {
                headers[line.substring(0, separator).trim().lowercase()] =
                    line.substring(separator + 1).trim()
            }
        }
        // Drain any body so the next response starts on a status line.
        repeat(headers["content-length"]?.toIntOrNull() ?: 0) {
            if (stream.read() == -1) throw IOException("RTSP connection closed mid-body")
        }
        return Response(code, reason, headers)
    }

    private fun readLine(stream: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val byte = stream.read()
            if (byte == -1) {
                return if (buffer.size() == 0) null else buffer.toString(Charsets.UTF_8.name())
            }
            if (byte == '\n'.code) {
                val bytes = buffer.toByteArray()
                val end = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, end, Charsets.UTF_8)
            }
            buffer.write(byte)
        }
    }

    companion object {
        private const val USER_AGENT = "AirNgePlay/1.0"
    }
}
