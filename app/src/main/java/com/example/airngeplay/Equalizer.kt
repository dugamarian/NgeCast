package com.example.airngeplay

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

/**
 * Five band graphic equalizer for the captured audio.
 *
 * The app captures the playback itself, so the equalizer has to run on the samples
 * before they are sent: `android.media.audiofx.Equalizer` only attaches to the audio
 * sessions of other apps and cannot touch a playback capture.
 *
 * Every band is a peaking biquad filter (RBJ audio EQ cookbook) and the cascade runs
 * on the samples in place. The automatic preamp takes the biggest boost out of the
 * signal, so the boosted bands stay inside the 16 bit range; the shape of the
 * equalizer stays the same, the whole stream just gets that much quieter.
 *
 * Pure Kotlin on purpose: the filter can be unit tested on the JVM.
 */
class Equalizer(private val sampleRate: Int = 44_100) {

    /** Coefficients of one peaking biquad section. */
    private class Band(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double,
    )

    /** Immutable snapshot of the filter, swapped in one go when the gains change. */
    private class Settings(val bands: List<Band>, val preamp: Double) {
        val bypass: Boolean get() = bands.isEmpty()
    }

    /** Filter memory of one band and one channel. */
    private class Memory {
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0
    }

    @Volatile
    private var settings = Settings(emptyList(), 1.0)

    /** One memory per band and channel; it survives a change of the gains. */
    private val memories = Array(FREQUENCIES.size) { Array(CHANNELS) { Memory() } }

    /** The preamp in dB that keeps the boosted bands inside the 16 bit range. */
    val preampDb: Float
        get() = (20.0 * log10(settings.preamp)).toFloat()

    /** The gains the equalizer currently runs with, in dB. */
    val gains: FloatArray
        get() = currentGains.copyOf()

    private var currentGains = NORMAL_GAINS.copyOf()

    /**
     * Sets the gain of every band in dB.
     *
     * The UI thread calls this while the capture thread reads the coefficients, so
     * the whole filter is replaced in one atomic write.
     */
    fun setGains(db: FloatArray) {
        require(db.size == FREQUENCIES.size) {
            "Expected ${FREQUENCIES.size} band gains, got ${db.size}"
        }
        val gains = FloatArray(db.size) { db[it].coerceIn(MIN_GAIN_DB, MAX_GAIN_DB) }
        currentGains = gains

        if (gains.all { it == 0f }) {
            // Normal is a bypass, so it costs nothing at all.
            settings = Settings(emptyList(), 1.0)
            return
        }

        val bands = FREQUENCIES.mapIndexed { index, frequency ->
            peakingBand(frequency.toDouble(), gains[index].toDouble(), Q, sampleRate)
        }
        val loudestBoost = gains.filter { it > 0f }.maxOrNull() ?: 0f
        val preamp = 10.0.pow(-loudestBoost.toDouble() / 20.0)
        settings = Settings(bands, preamp)
    }

    /**
     * Runs the equalizer over a chunk of little-endian PCM16 stereo samples.
     *
     * The chunk is modified in place and the result is clamped to the 16 bit range.
     */
    fun process(pcm: ByteArray) {
        val current = settings
        if (current.bypass) return

        val bands = current.bands
        val preamp = current.preamp
        var offset = 0
        while (offset + 3 < pcm.size) {
            val left = readSample(pcm, offset) * preamp
            val right = readSample(pcm, offset + 2) * preamp
            writeSample(pcm, offset, runCascade(bands, 0, left))
            writeSample(pcm, offset + 2, runCascade(bands, 1, right))
            offset += 4
        }
    }

    private fun runCascade(bands: List<Band>, channel: Int, input: Double): Double {
        var value = input
        for (index in bands.indices) {
            val band = bands[index]
            val memory = memories[index][channel]
            val output = band.b0 * value + band.b1 * memory.x1 + band.b2 * memory.x2 -
                band.a1 * memory.y1 - band.a2 * memory.y2
            memory.x2 = memory.x1
            memory.x1 = value
            memory.y2 = memory.y1
            memory.y1 = output
            value = output
        }
        return value
    }

    private fun readSample(data: ByteArray, offset: Int): Double =
        ((data[offset + 1].toInt() shl 8) or (data[offset].toInt() and 0xFF)).toDouble()

    private fun writeSample(data: ByteArray, offset: Int, value: Double) {
        val sample = value.coerceIn(-MAX_SAMPLE, MAX_SAMPLE).toInt()
        data[offset] = (sample and 0xFF).toByte()
        data[offset + 1] = ((sample ushr 8) and 0xFF).toByte()
    }

    /** A ready made setting. */
    class Preset(val name: String, val gains: FloatArray)

    companion object {
        /** Centre frequencies of the five bands, in Hz. */
        val FREQUENCIES = floatArrayOf(60f, 230f, 910f, 3_600f, 14_000f)

        /** Quality factor of every band. */
        const val Q = 1.0

        const val MIN_GAIN_DB = -12f
        const val MAX_GAIN_DB = 12f

        const val CHANNELS = 2
        private const val MAX_SAMPLE = 32_767.0

        val NORMAL_GAINS = floatArrayOf(0f, 0f, 0f, 0f, 0f)

        /**
         * The presets. The numbers are a starting point, they are meant to be tuned
         * by ear on the speaker.
         */
        val PRESETS = listOf(
            Preset("Normal", floatArrayOf(0f, 0f, 0f, 0f, 0f)),
            Preset("Pop", floatArrayOf(-1f, 2f, 4f, 2f, -1f)),
            Preset("Rock", floatArrayOf(5f, 3f, -1f, 3f, 5f)),
            Preset("India", floatArrayOf(5f, 2f, 1f, 3f, 3f)),
            Preset("K-Pop", floatArrayOf(4f, 1f, -1f, 3f, 5f)),
            Preset("Bass", floatArrayOf(7f, 4f, 0f, 0f, 0f)),
            Preset("Vokal", floatArrayOf(-2f, 0f, 4f, 3f, 1f)),
        )

        /** The preset that matches these gains exactly, or null. */
        fun presetFor(gains: FloatArray): Preset? = PRESETS.firstOrNull { preset ->
            preset.gains.size == gains.size && preset.gains.indices.all { preset.gains[it] == gains[it] }
        }

        /** Peaking biquad section, as described in the RBJ audio EQ cookbook. */
        private fun peakingBand(frequency: Double, gainDb: Double, q: Double, sampleRate: Int): Band {
            val amplitude = 10.0.pow(gainDb / 40.0)
            val omega = 2.0 * PI * frequency / sampleRate
            val alpha = sin(omega) / (2.0 * q)
            val cosOmega = cos(omega)
            val a0 = 1.0 + alpha / amplitude
            return Band(
                b0 = (1.0 + alpha * amplitude) / a0,
                b1 = (-2.0 * cosOmega) / a0,
                b2 = (1.0 - alpha * amplitude) / a0,
                a1 = (-2.0 * cosOmega) / a0,
                a2 = (1.0 - alpha / amplitude) / a0,
            )
        }
    }
}
