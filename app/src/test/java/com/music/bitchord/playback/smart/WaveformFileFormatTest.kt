package com.music.bitchord.playback.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WaveformFileFormatTest {

    @Test
    fun `round trip keeps the duration and the bars`() {
        val bars = floatArrayOf(0f, 0.5f, 1f, 0.25f)
        val decoded = WaveformFileFormat.decode(WaveformFileFormat.encode(bars, durationMs = 187_000L))
        assertEquals(187_000L, decoded!!.first)
        assertEquals(bars.size, decoded.second.size)
        bars.forEachIndexed { index, value ->
            assertEquals(value, decoded.second[index], 1f / 255f)
        }
    }

    @Test
    fun `garbage is refused`() {
        assertNull(WaveformFileFormat.decode(ByteArray(0)))
        assertNull(WaveformFileFormat.decode(byteArrayOf(1, 2, 3, 4, 5)))
        val wrongMagic = WaveformFileFormat.encode(floatArrayOf(0.5f), 1_000L)
        wrongMagic[0] = 0
        assertNull(WaveformFileFormat.decode(wrongMagic))
    }

    @Test
    fun `truncated bars are refused`() {
        val full = WaveformFileFormat.encode(FloatArray(128) { 0.5f }, 1_000L)
        assertNull(WaveformFileFormat.decode(full.copyOf(full.size - 10)))
    }
}
