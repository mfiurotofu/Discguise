/*
 * Copyright (C) 2026 BitChord Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package com.music.bitchord.playback

import android.util.Log
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.nio.ByteBuffer

/**
 * A [DefaultAudioSink.AudioProcessorChain] whose processors decline a
 * format they cannot take instead of refusing the whole stream.
 *
 * Media3 calls `configure` on every processor in the chain for every new
 * format, whether the processor's own switch is on or not, and a throw
 * out of any one of them — [AudioProcessor.UnhandledAudioFormatException]
 * is the documented one — becomes a configuration failure for the whole
 * sink: the renderer reports the track as unplayable before a single
 * frame is written. The stock silence skipper is exactly such a thrower
 * (16-bit PCM only), and the shapers ahead of it in this chain emit float
 * when armed, so arming DSEE HX or DAR handed it a format it throws for
 * and made every track in the library fail at the sink — silence
 * skipping's own switch off the whole time, because the switch only
 * gates its processing, never its place in the chain.
 *
 * The processors here are wrapped so the throw becomes a decline:
 * [AudioProcessor.AudioFormat.NOT_SET], the chain's own way of saying a
 * processor is not taking part, which leaves the format — and the track —
 * alone. A processor that can take the format behaves exactly as it did
 * unwrapped, and the speed and silence switches keep landing on the real
 * processors underneath, through [inner].
 *
 * The flush delegation below is shaped by a second trap in the same
 * interface: Media3 1.11 split `flush` in two, the no-arg overload's
 * default now throws IllegalStateException by design, and the stock
 * Sonic processor implements only the metadata-carrying overload. A
 * wrapper delegating no-arg to no-arg therefore hands Sonic's flush to
 * that throw — which is what the first version of this class did, and
 * every track then died at the sink's first flush, after configure had
 * already succeeded, as an unexpected runtime error at position zero.
 * Both overloads are delegated here, the no-arg one through
 * [AudioProcessor.StreamMetadata.DEFAULT], which is what
 * BaseAudioProcessor's own no-arg flush does.
 */
@UnstableApi
internal class DecliningAudioProcessorChain(
    private val inner: DefaultAudioSink.DefaultAudioProcessorChain,
) : DefaultAudioSink.AudioProcessorChain {

    private val processors: Array<AudioProcessor> =
        inner.audioProcessors.map { processor -> DecliningAudioProcessor(processor) }.toTypedArray()

    override fun getAudioProcessors(): Array<AudioProcessor> = processors

    override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters =
        inner.applyPlaybackParameters(playbackParameters)

    override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean): Boolean =
        inner.applySkipSilenceEnabled(skipSilenceEnabled)

    override fun getMediaDuration(positionUs: Long): Long =
        inner.getMediaDuration(positionUs)

    override fun getSkippedOutputFrameCount(): Long =
        inner.skippedOutputFrameCount
}

/** [inner], with its configure-time refusal turned into a decline; see [DecliningAudioProcessorChain]. */
@UnstableApi
private class DecliningAudioProcessor(
    private val inner: AudioProcessor,
) : AudioProcessor {

    private var active = false

    override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val output = try {
            inner.configure(inputAudioFormat)
        } catch (error: AudioProcessor.UnhandledAudioFormatException) {
            active = false
            Log.i(TAG, "${inner.javaClass.simpleName} declined $inputAudioFormat; taking no part in this stream")
            return AudioProcessor.AudioFormat.NOT_SET
        }
        active = inner.isActive
        return output
    }

    override fun isActive(): Boolean = active

    override fun queueInput(buffer: ByteBuffer) = inner.queueInput(buffer)

    override fun queueEndOfStream() = inner.queueEndOfStream()

    override fun getOutput(): ByteBuffer = inner.output

    override fun isEnded(): Boolean = inner.isEnded

    override fun flush() = inner.flush(AudioProcessor.StreamMetadata.DEFAULT)

    override fun flush(streamMetadata: AudioProcessor.StreamMetadata) = inner.flush(streamMetadata)

    override fun getDurationAfterProcessorApplied(durationUs: Long): Long =
        inner.getDurationAfterProcessorApplied(durationUs)

    override fun reset() {
        active = false
        inner.reset()
    }

    private companion object {
        const val TAG = "DecliningProcessor"
    }
}
