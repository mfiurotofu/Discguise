package com.music.bitchord.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A processor that cannot take a format must decline it, not throw the
 * track away: Media3 reads a throw out of `configure` as the sink
 * refusing the stream, and every track in the library failed that way
 * once a float-emitting stage upstream of the stock silence skipper
 * (16-bit PCM only, and in the chain whether its switch is on or not)
 * was armed.
 */
class DecliningAudioProcessorChainTest {

    /** Refuses every format, as the stock silence skipper refuses float. */
    private class RefusingProcessor : AudioProcessor {
        private val empty: ByteBuffer = ByteBuffer.allocate(0)
        override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)

        override fun isActive(): Boolean = false
        override fun queueInput(buffer: ByteBuffer) = Unit
        override fun queueEndOfStream() = Unit
        override fun getOutput(): ByteBuffer = empty
        override fun isEnded(): Boolean = true
        override fun flush() = Unit
        override fun reset() = Unit
    }

    /** Takes what it is given and hands it on unchanged. */
    private class PassingProcessor : AudioProcessor {
        private val empty: ByteBuffer = ByteBuffer.allocate(0)
        private var configured = false
        override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            configured = true
            return inputAudioFormat
        }

        override fun isActive(): Boolean = configured
        override fun queueInput(buffer: ByteBuffer) = Unit
        override fun queueEndOfStream() = Unit
        override fun getOutput(): ByteBuffer = empty
        override fun isEnded(): Boolean = true
        override fun flush() = Unit
        override fun reset() {
            configured = false
        }
    }

    private fun chainWith(vararg processors: AudioProcessor) = DecliningAudioProcessorChain(
        DefaultAudioSink.DefaultAudioProcessorChain(
            arrayOf<AudioProcessor>(*processors),
            SilenceSkippingAudioProcessor(),
            SonicAudioProcessor(),
        ),
    )

    @Test
    fun aRefusingProcessorDeclinesInsteadOfThrowing() {
        val wrapped = chainWith(RefusingProcessor()).audioProcessors.first()
        val result = wrapped.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, result)
        assertFalse(wrapped.isActive)
    }

    @Test
    fun aTakingProcessorPassesThroughUnchanged() {
        val wrapped = chainWith(PassingProcessor()).audioProcessors.first()
        val format = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT)
        assertEquals(format, wrapped.configure(format))
        assertTrue(wrapped.isActive)
    }

    @Test
    fun theStockSilenceSkipperDeclinesFloatThroughTheChain() {
        val processors = chainWith().audioProcessors
        val silence = processors[processors.size - 2]
        val result = silence.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT))
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, result)
        assertFalse(silence.isActive)
    }

    @Test
    fun theStockSilenceSkipperStillTakesPcm16ThroughTheChain() {
        // Enabled, as the chain leaves it when the setting is on: a disabled
        // skipper answers NOT_SET for any format at all, which is the stock
        // way of staying out of the chain, not a decline.
        val skipper = SilenceSkippingAudioProcessor()
        skipper.setEnabled(true)
        val chain = DecliningAudioProcessorChain(
            DefaultAudioSink.DefaultAudioProcessorChain(
                emptyArray<AudioProcessor>(),
                skipper,
                SonicAudioProcessor(),
            ),
        )
        val wrapped = chain.audioProcessors[chain.audioProcessors.size - 2]
        val format = AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT)
        assertEquals(format, wrapped.configure(format))
        assertTrue(wrapped.isActive)
    }

    @Test
    fun flushReachesSonicThroughBothOverloads() {
        // Media3 1.11's Sonic implements only flush(StreamMetadata); the
        // no-arg AudioProcessor.flush() default throws IllegalStateException
        // by design. The wrapper must carry both overloads across, or the
        // sink's first flush kills every track after configure succeeded.
        val sonic = chainWith().audioProcessors.last()
        sonic.configure(AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT))
        sonic.flush()
        sonic.flush(AudioProcessor.StreamMetadata.DEFAULT)
    }
}
