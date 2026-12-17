package com.music.bitchord.playback.smart

import com.music.bitchord.data.settings.WaveformMath
import com.music.bitchord.data.settings.WaveformPeakBinner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveformMathTest {

    @Test
    fun `normalize lifts loud passages to one and keeps silence at zero`() {
        val out = WaveformMath.normalize(floatArrayOf(0f, 0.25f, 0.5f, 0.5f, 0.5f))
        assertEquals(0f, out[0], 1e-6f)
        assertEquals(1f, out[2], 1e-6f)
        assertTrue(out.all { it in 0f..1f })
    }

    @Test
    fun `normalize of pure silence is silence`() {
        val out = WaveformMath.normalize(FloatArray(16))
        assertTrue(out.all { it == 0f })
    }

    @Test
    fun `resample max-pools into fewer bars`() {
        val out = WaveformMath.resample(floatArrayOf(0.1f, 0.9f, 0.2f, 0.3f), 2)
        assertEquals(2, out.size)
        assertEquals(0.9f, out[0], 1e-6f)
        assertEquals(0.3f, out[1], 1e-6f)
    }

    @Test
    fun `energy curve buckets by time and normalizes`() {
        val curve = (0..100).map { EnergySample(time = it.toDouble(), energy = if (it in 40..60) 4.0 else 1.0) }
        val bars = WaveformMath.fromEnergyCurve(curve, durationSeconds = 100.0, count = 10)
        assertNotNull(bars)
        bars!!
        assertEquals(10, bars.size)
        assertEquals(1f, bars[5], 1e-6f)
        assertEquals(0.25f, bars[0], 1e-6f)
    }

    @Test
    fun `energy curve that ends early is refused`() {
        val curve = (0..40).map { EnergySample(time = it.toDouble(), energy = 1.0) }
        assertNull(WaveformMath.fromEnergyCurve(curve, durationSeconds = 100.0, count = 10))
        assertNull(WaveformMath.fromEnergyCurve(emptyList(), durationSeconds = 100.0, count = 10))
    }

    @Test
    fun `peak binner places peaks by time and reports coverage`() {
        val binner = WaveformPeakBinner(count = 4, durationSeconds = 4.0)
        // One second of samples at 4 Hz: a loud sample half a second in.
        binner.add(floatArrayOf(0f, 0f, 0.8f, 0f), atSeconds = 0.0, sampleRate = 4)
        assertEquals(0.25, binner.coverage, 1e-9)
        val bars = binner.bars()
        assertEquals(1f, bars[0], 1e-6f)
        assertEquals(0f, bars[3], 1e-6f)
    }

    @Test
    fun `peak binner ignores junk input`() {
        val binner = WaveformPeakBinner(count = 4, durationSeconds = 4.0)
        binner.add(floatArrayOf(1f), atSeconds = 0.0, sampleRate = 0)
        binner.add(FloatArray(0), atSeconds = 0.0, sampleRate = 44100)
        assertEquals(0.0, binner.coverage, 1e-9)
    }
}
