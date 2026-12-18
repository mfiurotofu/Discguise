package com.music.bitchord.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.music.bitchord.data.settings.ParametricEqBand
import com.music.bitchord.data.settings.ParametricEqConfig
import com.music.bitchord.data.settings.ParametricEqFilterType
import com.music.bitchord.playback.equalizer.BiquadUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What Tinque's parametric EQ actually does to a signal, measured the same
 * way [EqualizerProcessorTest] measures the graphic equaliser: the risk is
 * not a crash but a filter quietly shaped wrong — above all a left band
 * leaking into the right channel, which is the whole point of the port.
 * (Tinque's own test file mixes these checks with its EEL text parser,
 * which was not ported; the processor half is re-measured here.)
 */
class ParametricEqProcessorTest {

    private fun runProcessor(config: ParametricEqConfig, input: FloatArray): FloatArray {
        val processor = ParametricEqAudioProcessor()
        processor.configure(AudioProcessor.AudioFormat(SAMPLE_RATE, 2, C.ENCODING_PCM_FLOAT))
        processor.flush()
        processor.setConfig(config)
        val buffer = ByteBuffer.allocateDirect(input.size * 4).order(ByteOrder.nativeOrder())
        input.forEach { buffer.putFloat(it) }
        buffer.flip()
        processor.queueInput(buffer)
        val out = processor.output.order(ByteOrder.nativeOrder())
        return FloatArray(out.remaining() / 4) { out.float }
    }

    @Test
    fun `a disabled config passes pcm through unchanged`() {
        val input = floatArrayOf(0.5f, -0.25f, 0.125f, 0.75f, -0.6f, 0.3f)
        val out = runProcessor(ParametricEqConfig(enabled = false, globalPreampDb = -12f), input)
        assertTrue(input.contentEquals(out))
    }

    @Test
    fun `an enabled but flat config passes pcm through unchanged`() {
        val input = floatArrayOf(0.5f, -0.25f, 0.125f, 0.75f)
        val out = runProcessor(ParametricEqConfig(enabled = true), input)
        assertTrue(input.contentEquals(out))
    }

    @Test
    fun `preamp scales both channels by the decibels it was given`() {
        val input = floatArrayOf(0.8f, -0.4f, 0.2f, 0.1f)
        val out = runProcessor(
            ParametricEqConfig(enabled = true, globalPreampDb = -6f, globalBands = emptyList()),
            input,
        )
        val scale = 10.0.pow(-6.0 / 20.0).toFloat()
        input.forEachIndexed { i, sample ->
            assertEquals("sample $i", sample * scale, out[i], 1e-4f)
        }
    }

    @Test
    fun `channel swap exchanges left and right`() {
        val input = floatArrayOf(0.8f, -0.4f, 0.3f, 0.9f)
        val out = runProcessor(
            ParametricEqConfig(enabled = true, swapChannels = true, globalBands = emptyList()),
            input,
        )
        assertEquals(input[1], out[0], 1e-6f)
        assertEquals(input[0], out[1], 1e-6f)
        assertEquals(input[3], out[2], 1e-6f)
        assertEquals(input[2], out[3], 1e-6f)
    }

    @Test
    fun `a left band lifts the left channel at its centre and leaves the right alone`() {
        val frames = 4_800
        val input = FloatArray(frames * 2)
        for (f in 0 until frames) {
            val s = (0.5 * sin(2.0 * PI * 1_000.0 * f / SAMPLE_RATE)).toFloat()
            input[f * 2] = s
            input[f * 2 + 1] = s
        }
        val out = runProcessor(
            ParametricEqConfig(
                enabled = true,
                globalBands = emptyList(),
                leftBands = listOf(
                    ParametricEqBand(
                        frequencyHz = 1_000f,
                        q = 1.0f,
                        gainDb = 12f,
                        filterType = ParametricEqFilterType.PEAKING,
                    ),
                ),
                rightBands = emptyList(),
            ),
            input,
        )
        val inAmp = measureAmplitude(input, channel = 0, fromFrame = SETTLE_FRAMES)
        val leftDb = 20.0 * log10(measureAmplitude(out, 0, SETTLE_FRAMES) / inAmp)
        val rightDb = 20.0 * log10(measureAmplitude(out, 1, SETTLE_FRAMES) / inAmp)
        assertEquals("left channel at the band's centre", 12.0, leftDb, 1.0)
        assertEquals("right channel untouched", 0.0, rightDb, 0.5)
    }

    @Test
    fun `a peaking band's response at its centre is the gain it was given`() {
        val coeffs = BiquadUtils.computeCoefficients(
            ParametricEqBand(frequencyHz = 1_000f, q = 1.0f, gainDb = 9f),
            SAMPLE_RATE.toDouble(),
        )
        val atCentre = BiquadUtils.magnitudeResponse(coeffs, 1_000.0, SAMPLE_RATE.toDouble())
        assertEquals(9.0, atCentre, 0.05)

        val identity = BiquadUtils.computeCoefficients(
            ParametricEqBand(frequencyHz = 1_000f, q = 1.0f, gainDb = 0f),
            SAMPLE_RATE.toDouble(),
        )
        assertEquals(1.0, identity.b0, 0.0)
        assertEquals(0.0, identity.b1, 0.0)
        assertEquals(0.0, identity.b2, 0.0)
        assertEquals(0.0, identity.a1, 0.0)
        assertEquals(0.0, identity.a2, 0.0)
    }

    @Test
    fun `band string encoding round trips`() {
        val bands = listOf(
            ParametricEqBand(
                frequencyHz = 63f, q = 0.9f, gainDb = 3.5f,
                filterType = ParametricEqFilterType.LOW_SHELF, enabled = true,
            ),
            ParametricEqBand(
                frequencyHz = 4_000f, q = 2.5f, gainDb = -4f,
                filterType = ParametricEqFilterType.PEAKING, enabled = false,
            ),
        )
        val decoded = ParametricEqBand.decode(ParametricEqBand.encode(bands))
        assertEquals(bands.size, decoded.size)
        bands.forEachIndexed { i, band ->
            assertEquals(band.frequencyHz, decoded[i].frequencyHz, 0.001f)
            assertEquals(band.q, decoded[i].q, 0.001f)
            assertEquals(band.gainDb, decoded[i].gainDb, 0.001f)
            assertEquals(band.filterType, decoded[i].filterType)
            assertEquals(band.enabled, decoded[i].enabled)
        }
    }

    @Test
    fun `a config only claims active processing when something is set`() {
        assertFalse(ParametricEqConfig(enabled = true).hasActiveProcessing)
        assertFalse(
            ParametricEqConfig(
                enabled = true,
                globalBands = listOf(ParametricEqBand(frequencyHz = 100f, q = 1f, gainDb = 0f)),
            ).hasActiveProcessing,
        )
        assertTrue(
            ParametricEqConfig(
                enabled = true,
                globalBands = listOf(ParametricEqBand(frequencyHz = 100f, q = 1f, gainDb = 1f)),
            ).hasActiveProcessing,
        )
        // A filter that shapes without gain (a low-pass) counts even at 0 dB.
        assertTrue(
            ParametricEqConfig(
                enabled = true,
                leftBands = listOf(
                    ParametricEqBand(
                        frequencyHz = 8_000f, q = 0.707f, gainDb = 0f,
                        filterType = ParametricEqFilterType.LOW_PASS,
                    ),
                ),
            ).hasActiveProcessing,
        )
        assertFalse(
            ParametricEqConfig(
                enabled = false,
                globalPreampDb = -6f,
            ).hasActiveProcessing,
        )
    }

    /** Amplitude of one channel at 1 kHz, read by correlation — phase-blind, drift-free. */
    private fun measureAmplitude(samples: FloatArray, channel: Int, fromFrame: Int): Double {
        val frames = samples.size / 2
        var re = 0.0
        var im = 0.0
        for (f in fromFrame until frames) {
            val s = samples[f * 2 + channel].toDouble()
            val phase = 2.0 * PI * 1_000.0 * f / SAMPLE_RATE
            re += s * cos(phase)
            im -= s * sin(phase)
        }
        val n = (frames - fromFrame).toDouble()
        return 2.0 * sqrt(re * re + im * im) / n
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val SETTLE_FRAMES = 480
    }
}
