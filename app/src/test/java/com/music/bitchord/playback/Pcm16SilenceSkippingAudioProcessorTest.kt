package com.music.bitchord.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The stock silence skipper throws for any format but 16-bit PCM, which the
 * sink reads as the track being unplayable. Ours must decline instead —
 * above all for the float the chain's upsamplers hand it — while leaving
 * the 16-bit behaviour exactly the stock one.
 */
class Pcm16SilenceSkippingAudioProcessorTest {

    private fun processor() = Pcm16SilenceSkippingAudioProcessor(
        1_000_000L,
        SilenceSkippingAudioProcessor.DEFAULT_SILENCE_RETENTION_RATIO,
        SilenceSkippingAudioProcessor.DEFAULT_MAX_SILENCE_TO_KEEP_DURATION_US,
        SilenceSkippingAudioProcessor.DEFAULT_MIN_VOLUME_TO_KEEP_PERCENTAGE,
        SilenceSkippingAudioProcessor.DEFAULT_SILENCE_THRESHOLD_LEVEL,
    )

    @Test
    fun floatFormatIsDeclinedNotThrown() {
        val format = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT)
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, processor().configure(format))
    }

    @Test
    fun pcm16FormatPassesThrough() {
        val format = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT)
        val result = processor().configure(format)
        assertEquals(44_100, result.sampleRate)
        assertEquals(2, result.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, result.encoding)
    }
}
