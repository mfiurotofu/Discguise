package com.music.bitchord.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives the real sink chain — the same processors in the same order as
 * PlaybackService.buildAudioSink, wrapped in the declining chain — the way
 * Media3's AudioProcessingPipeline drives it: configure in order, threading
 * the format through the processors that take part, flush, then buffers
 * through the active processors in sequence, then end of stream.
 *
 * Written for the 2026-12-19 outage's second act: with the configure wall
 * gone, every track still died at position 0 with an unexpected runtime
 * error. The seat turned out to be the first flight's own wrapper: it
 * delegated the no-arg flush() to the same overload on the wrapped
 * processor, but Media3 1.11's Sonic processor implements only the
 * metadata-carrying flush(StreamMetadata), and the no-arg default throws
 * IllegalStateException by design. Every scenario below — armed or not —
 * failed on that flush before ever reaching a buffer, which is why the
 * driver below flushes through both overloads, as the sink does.
 */
class ArmedChainFlowTest {

    private fun realChain(
        dsee: DseeHxAudioProcessor,
        dar: DarPcmUpsamplingAudioProcessor,
        surround: Surround360AudioProcessor,
    ): Array<AudioProcessor> {
        val inner = DefaultAudioSink.DefaultAudioProcessorChain(
            arrayOf<AudioProcessor>(
                dsee,
                ConvolutionEqAudioProcessor(),
                ParametricEqAudioProcessor(),
                StereoWidthAudioProcessor(),
                dar,
                surround,
            ),
            SilenceSkippingAudioProcessor(
                200_000L,
                SilenceSkippingAudioProcessor.DEFAULT_SILENCE_RETENTION_RATIO,
                SilenceSkippingAudioProcessor.DEFAULT_MAX_SILENCE_TO_KEEP_DURATION_US,
                SilenceSkippingAudioProcessor.DEFAULT_MIN_VOLUME_TO_KEEP_PERCENTAGE,
                SilenceSkippingAudioProcessor.DEFAULT_SILENCE_THRESHOLD_LEVEL,
            ),
            SonicAudioProcessor(),
        )
        return DecliningAudioProcessorChain(inner).audioProcessors
    }

    private fun pcm16Chunks(framesPerChunk: List<Int>): List<ByteBuffer> =
        framesPerChunk.map { frames ->
            val buffer = ByteBuffer.allocate(frames * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
            var sample = 0
            for (i in 0 until frames * 2) {
                buffer.putShort(((sample * 37) % 20_000 - 10_000).toShort())
                sample++
            }
            buffer.flip()
            buffer
        }

    private fun floatChunks(framesPerChunk: List<Int>): List<ByteBuffer> =
        framesPerChunk.map { frames ->
            val buffer = ByteBuffer.allocate(frames * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
            var sample = 0
            for (i in 0 until frames * 2) {
                buffer.putFloat(((sample * 37) % 20_000 - 10_000) / 32768f)
                sample++
            }
            buffer.flip()
            buffer
        }

    /** Feeds [chunks] through [processors] in order, Media3-pipeline style. Returns total output bytes. */
    private fun runPipeline(
        processors: Array<AudioProcessor>,
        inputFormat: AudioProcessor.AudioFormat,
        chunks: List<ByteBuffer>,
    ): Long {
        var format = inputFormat
        val active = mutableListOf<AudioProcessor>()
        for (processor in processors) {
            val out = processor.configure(format)
            if (processor.isActive()) {
                active += processor
                if (out != AudioProcessor.AudioFormat.NOT_SET) format = out
            }
        }
        processors.forEach { it.flush() }
        processors.forEach { it.flush(AudioProcessor.StreamMetadata.DEFAULT) }

        var stream: List<ByteArray> = chunks.map { chunk ->
            val bytes = ByteArray(chunk.remaining())
            chunk.get(bytes)
            bytes
        }
        for (processor in active) {
            val collected = ArrayList<ByteArray>()
            fun drain() {
                while (true) {
                    val out = processor.output
                    if (!out.hasRemaining()) break
                    val bytes = ByteArray(out.remaining())
                    out.get(bytes)
                    collected += bytes
                }
            }
            for (bytes in stream) {
                processor.queueInput(ByteBuffer.wrap(bytes))
                drain()
            }
            processor.queueEndOfStream()
            var guard = 0
            while (!processor.isEnded && guard++ < 10_000) drain()
            drain()
            stream = collected
        }
        return stream.sumOf { it.size.toLong() }
    }

    @Test
    fun darArmedChainProcessesPcm16ToTheEnd() {
        val dar = DarPcmUpsamplingAudioProcessor().apply {
            enabled = true
            supportedOutputSampleRates = emptySet()
            maxOutputSampleRateHz = 192_000
        }
        val chain = realChain(DseeHxAudioProcessor(), dar, Surround360AudioProcessor())
        val outBytes = runPipeline(
            chain,
            AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT),
            pcm16Chunks(listOf(4096, 4096, 1000, 4096, 123)),
        )
        assertTrue("expected upsampled float output, got $outBytes bytes", outBytes > 0)
    }

    @Test
    fun dseeArmedChainProcessesPcm16ToTheEnd() {
        val dsee = DseeHxAudioProcessor().apply {
            enabled = true
            sourceCodec = "flac"
            supportedOutputSampleRates = emptySet()
            maxOutputSampleRateHz = 48_000
        }
        val chain = realChain(dsee, DarPcmUpsamplingAudioProcessor(), Surround360AudioProcessor())
        val outBytes = runPipeline(
            chain,
            AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT),
            pcm16Chunks(listOf(4096, 4096, 1000, 4096, 123)),
        )
        assertTrue("expected float output, got $outBytes bytes", outBytes > 0)
    }

    @Test
    fun darArmedChainProcessesFloatInputToTheEnd() {
        val dar = DarPcmUpsamplingAudioProcessor().apply {
            enabled = true
            supportedOutputSampleRates = emptySet()
            maxOutputSampleRateHz = 192_000
        }
        val chain = realChain(DseeHxAudioProcessor(), dar, Surround360AudioProcessor())
        val outBytes = runPipeline(
            chain,
            AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_FLOAT),
            floatChunks(listOf(4096, 4096, 1000, 123)),
        )
        assertTrue("expected upsampled float output, got $outBytes bytes", outBytes > 0)
    }

    @Test
    fun nothingArmedChainProcessesPcm16ToTheEnd() {
        val chain = realChain(
            DseeHxAudioProcessor(),
            DarPcmUpsamplingAudioProcessor(),
            Surround360AudioProcessor(),
        )
        val outBytes = runPipeline(
            chain,
            AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT),
            pcm16Chunks(listOf(4096, 1000, 123)),
        )
        assertTrue("expected output, got $outBytes bytes", outBytes > 0)
    }
}
