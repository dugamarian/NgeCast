package com.example.airngeplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin

/**
 * Covers the equalizer: the bypass, the gain of a single band and the 16 bit range.
 */
class EqualizerTest {

    private val sampleRate = 44_100

    @Test
    fun normalLeavesTheSamplesAlone() {
        val equalizer = Equalizer(sampleRate)
        val pcm = sine(440.0, 0.2, 8_000.0)
        val original = pcm.copyOf()

        equalizer.setGains(Equalizer.NORMAL_GAINS)
        equalizer.process(pcm)

        assertArrayEquals(original, pcm)
    }

    @Test
    fun goingBackToNormalRestoresTheBypass() {
        val equalizer = Equalizer(sampleRate)
        equalizer.setGains(floatArrayOf(6f, 0f, 0f, 0f, 0f))
        val pcm = sine(440.0, 0.2, 8_000.0)
        val original = pcm.copyOf()

        equalizer.setGains(Equalizer.NORMAL_GAINS)
        equalizer.process(pcm)

        assertArrayEquals(original, pcm)
    }

    @Test
    fun boostingOneBandLiftsThatBandAndLeavesTheOthersAlone() {
        val equalizer = Equalizer(sampleRate)
        equalizer.setGains(floatArrayOf(0f, 0f, 6f, 0f, 0f))

        val boosted = sine(910.0, 1.0, 8_000.0)
        equalizer.process(boosted)
        val boostedRms = rms(boosted)

        // A fresh equalizer, so the filter memory of the first sine cannot leak in.
        val other = Equalizer(sampleRate)
        other.setGains(floatArrayOf(0f, 0f, 6f, 0f, 0f))
        val untouched = sine(60.0, 1.0, 8_000.0)
        other.process(untouched)
        val untouchedRms = rms(untouched)

        // 6 dB is twice the amplitude, so the boosted band has to be twice as loud as
        // the band that was left alone.
        assertEquals(2.0, boostedRms / untouchedRms, 0.1)
    }

    @Test
    fun thePreampTakesTheBiggestBoostOutOfTheSignal() {
        val equalizer = Equalizer(sampleRate)
        equalizer.setGains(floatArrayOf(0f, 0f, 6f, 0f, 0f))

        val pcm = sine(60.0, 1.0, 8_000.0)
        val inputRms = rms(pcm)
        equalizer.process(pcm)
        val outputRms = rms(pcm)

        // The band at 60 Hz was not touched, so only the preamp is left.
        assertEquals(-6f, equalizer.preampDb, 0.01f)
        assertEquals(10.0.pow(equalizer.preampDb / 20.0), outputRms / inputRms, 0.01)
    }

    @Test
    fun aBigBoostStaysInsideThe16BitRange() {
        val equalizer = Equalizer(sampleRate)
        equalizer.setGains(floatArrayOf(12f, 12f, 12f, 12f, 12f))

        val pcm = sine(910.0, 0.5, 32_767.0)
        equalizer.process(pcm)

        for (offset in pcm.indices step 2) {
            val sample = (pcm[offset + 1].toInt() shl 8) or (pcm[offset].toInt() and 0xFF)
            assertTrue("sample $sample is out of range", sample in -32_768..32_767)
        }
    }

    @Test
    fun thePresetsCoverAllBands() {
        assertEquals(Equalizer.FREQUENCIES.size, Equalizer.PRESETS.first().gains.size)
        for (preset in Equalizer.PRESETS) {
            assertEquals(preset.name, Equalizer.presetFor(preset.gains)?.name)
        }
        assertEquals(null, Equalizer.presetFor(floatArrayOf(1f, 0f, 0f, 0f, 0f)))
    }

    /** A sine wave as little-endian PCM16 stereo. */
    private fun sine(frequency: Double, seconds: Double, amplitude: Double): ByteArray {
        val frames = (seconds * sampleRate).toInt()
        val pcm = ByteArray(frames * 4)
        for (frame in 0 until frames) {
            val sample = (sin(2.0 * PI * frequency * frame / sampleRate) * amplitude).toInt()
            for (channel in 0 until 2) {
                val offset = frame * 4 + channel * 2
                pcm[offset] = (sample and 0xFF).toByte()
                pcm[offset + 1] = ((sample ushr 8) and 0xFF).toByte()
            }
        }
        return pcm
    }

    private fun rms(pcm: ByteArray): Double {
        var sum = 0.0
        var count = 0
        for (offset in pcm.indices step 2) {
            val sample = (pcm[offset + 1].toInt() shl 8) or (pcm[offset].toInt() and 0xFF)
            sum += abs(sample.toDouble()) * abs(sample.toDouble())
            count += 1
        }
        return if (count == 0) 0.0 else kotlin.math.sqrt(sum / count)
    }
}
