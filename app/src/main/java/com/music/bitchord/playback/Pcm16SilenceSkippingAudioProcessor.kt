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

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor

/**
 * [SilenceSkippingAudioProcessor] that declines a format it cannot take
 * instead of refusing the whole stream.
 *
 * The stock processor's `onConfigure` throws
 * [AudioProcessor.UnhandledAudioFormatException] for anything that is not
 * 16-bit PCM, and Media3's sink turns that throw into a configuration
 * failure for the track — before a single frame is written, the renderer
 * reports an error and the queue moves on. The processor sits in the chain
 * whether or not its switch is on (the switch only gates processing), and
 * the chain ahead of it can hand it float: DSEE HX and the DAR upsampler
 * both emit float when armed. Arming either one therefore made every
 * track in the library unplayable, from every source, until it was
 * disarmed again — the failure had nothing to do with silence skipping
 * itself.
 *
 * Returning [AudioProcessor.AudioFormat.NOT_SET] is the chain's own way
 * of saying "not mine": the pipeline leaves the format untouched and the
 * processor stays out of the active set, which is all that should ever
 * happen to a stream silence skipping cannot serve. 16-bit PCM, the one
 * form it does serve, goes through the stock behaviour unchanged.
 */
@UnstableApi
internal class Pcm16SilenceSkippingAudioProcessor(
    minSilenceDurationUs: Long,
    silenceRetentionRatio: Float,
    maxSilenceToKeepDurationUs: Long,
    minVolumeToKeepPercentage: Int,
    silenceThresholdLevel: Short,
) : SilenceSkippingAudioProcessor(
    minSilenceDurationUs,
    silenceRetentionRatio,
    maxSilenceToKeepDurationUs,
    minVolumeToKeepPercentage,
    silenceThresholdLevel,
) {
    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            AudioProcessor.AudioFormat.NOT_SET
        } else {
            super.onConfigure(inputAudioFormat)
        }
}
