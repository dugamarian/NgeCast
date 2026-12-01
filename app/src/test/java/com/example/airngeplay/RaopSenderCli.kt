package com.example.airngeplay

import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

/**
 * Desktop harness that streams a sine wave straight to an AirPlay receiver.
 *
 * It exercises the whole RAOP handshake without a phone in the loop, so a broken
 * protocol can be told apart from a broken capture:
 *
 * `./gradlew :app:runRaopCli --args="Bose-SoundTouch-0752CB.local 1024 5 440"`
 */
object RaopSenderCli {

    @JvmStatic
    fun main(args: Array<String>) {
        val host = args.getOrNull(0) ?: "Bose-SoundTouch-0752CB.local"
        val port = args.getOrNull(1)?.toIntOrNull() ?: 1024
        val seconds = args.getOrNull(2)?.toDoubleOrNull() ?: 5.0
        val frequency = args.getOrNull(3)?.toDoubleOrNull() ?: 440.0

        println("Streaming ${frequency} Hz to $host:$port for $seconds s")
        val sender = RaopSender(host, port) { message -> println("[raop] $message") }
        sender.start()

        val frames = RaopSender.FRAMES_PER_PACKET
        val chunk = ByteArray(frames * RaopSender.BYTES_PER_FRAME)
        val chunkNanos = frames * 1_000_000_000L / RaopSender.SAMPLE_RATE
        val chunks = (seconds * 1_000_000_000L / chunkNanos).toInt()

        val startedAt = System.nanoTime()
        var sampleIndex = 0L
        for (chunkIndex in 0 until chunks) {
            for (frame in 0 until frames) {
                val sample = (sin(2.0 * PI * frequency * sampleIndex / RaopSender.SAMPLE_RATE) * 20_000)
                    .toInt()
                    .toShort()
                    .toInt()
                val low = (sample and 0xFF).toByte()
                val high = ((sample ushr 8) and 0xFF).toByte()
                for (channel in 0 until 2) {
                    chunk[frame * RaopSender.BYTES_PER_FRAME + channel * 2] = low
                    chunk[frame * RaopSender.BYTES_PER_FRAME + channel * 2 + 1] = high
                }
                sampleIndex += 1
            }
            sender.send(chunk)

            val deadline = startedAt + (chunkIndex + 1) * chunkNanos
            val remaining = deadline - System.nanoTime()
            if (remaining > 0) {
                TimeUnit.NANOSECONDS.sleep(remaining)
            }
        }

        sender.stop()
        println("Done")
    }
}
