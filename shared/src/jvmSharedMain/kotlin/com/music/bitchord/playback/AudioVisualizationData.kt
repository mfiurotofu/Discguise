package com.music.bitchord.playback

import java.util.concurrent.atomic.AtomicReference

/**
 * One frame of PCM-derived levels, as published by the playback sinks.
 *
 * Brought over from the MusicBeatSP fork, where the frame, its holder and
 * the analyzer were one file in the app. Here the holder lives in the
 * shared module because both ends are in different modules: the app's
 * sinks publish (see AudioVisualizationPcmAnalyzer) and the shared player
 * screen reads. The clock is [AudioVisualizationData.nowMs] -- a monotonic
 * millisecond reading available on every JVM target -- where the fork read
 * `SystemClock` directly.
 */
data class AudioVisualizationFrame(
    val peak: Float = 0f,
    val spectrum: FloatArray = FloatArray(32),
    val capturedAtMs: Long = 0L,
    val hasSignal: Boolean = false,
)

/** Latest PCM-derived levels shared by the settings screen and both playback sinks. */
object AudioVisualizationData {
    private val latest = AtomicReference(AudioVisualizationFrame())

    fun current(): AudioVisualizationFrame = latest.get()

    /** Monotonic milliseconds, for ageing a frame against its capture stamp. */
    fun nowMs(): Long = System.nanoTime() / 1_000_000L

    fun publish(peak: Float? = null, spectrum: FloatArray? = null) {
        while (true) {
            val previous = latest.get()
            val next = AudioVisualizationFrame(
                peak = peak?.coerceIn(0f, 1f) ?: previous.peak,
                spectrum = spectrum ?: previous.spectrum,
                capturedAtMs = nowMs(),
                hasSignal = true,
            )
            if (latest.compareAndSet(previous, next)) return
        }
    }
}
