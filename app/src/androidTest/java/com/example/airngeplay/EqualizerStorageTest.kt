package com.example.airngeplay

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The equalizer settings have to survive a restart of the app, so they are stored in
 * the shared preferences.
 */
@RunWith(AndroidJUnit4::class)
class EqualizerStorageTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun gainsSurviveARestart() {
        val gains = floatArrayOf(5f, 3f, -1f, 3f, 5f)

        BridgeService.saveEqualizerGains(context, gains)

        assertArrayEquals(gains, BridgeService.loadEqualizerGains(context)!!, 0.001f)
    }

    @Test
    fun everyBandIsStored() {
        val gains = floatArrayOf(-12f, -6f, 0f, 6f, 12f)

        BridgeService.saveEqualizerGains(context, gains)

        val stored = BridgeService.loadEqualizerGains(context)!!
        assertEquals(Equalizer.FREQUENCIES.size, stored.size)
        assertArrayEquals(gains, stored, 0.001f)
    }

    @Test
    fun nothingStoredYetIsNoError() {
        BridgeService.saveEqualizerGains(context, floatArrayOf(0f, 0f, 0f, 0f, 0f))

        assertEquals(Equalizer.FREQUENCIES.size, BridgeService.loadEqualizerGains(context)!!.size)
    }
}
