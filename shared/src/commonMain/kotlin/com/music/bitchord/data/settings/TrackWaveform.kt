package com.music.bitchord.data.settings

import com.music.bitchord.playback.smart.EnergySample
import kotlin.math.abs

/**
 * One track's whole-length loudness contour for the player's waveform seek
 * bar: [WaveformMath.BAR_COUNT] peak amplitudes in 0..1 across the track's
 * duration, measured once in the background and kept on disk (see
 * WaveformStore on the Android side). A track with no [TrackWaveform] yet
 * simply keeps the plain bar — the waveform is an enrichment, never a
 * requirement for the seek bar to work.
 */
class TrackWaveform(
    val trackId: String,
    val bars: FloatArray,
)

/** The arithmetic behind [TrackWaveform]: pure, so it is testable off-device. */
object WaveformMath {

    const val BAR_COUNT = 128

    /**
     * Scales [peaks] so its loud passages reach 1, judged by a high
     * percentile rather than the single biggest peak — one transient would
     * otherwise set the scale for the whole picture. The same judgement
     * MixWaveform makes for the Automix popup's bands.
     */
    fun normalize(peaks: FloatArray): FloatArray {
        val out = FloatArray(peaks.size)
        val sorted = peaks.filter { it > 0f }.sorted()
        if (sorted.isEmpty()) return out
        val reference = sorted[(sorted.size * 0.97).toInt().coerceAtMost(sorted.size - 1)]
        if (reference <= 1e-6f) return out
        for (i in peaks.indices) out[i] = (peaks[i] / reference).coerceIn(0f, 1f)
        return out
    }

    /** Max-pools [values] down (or stretches up) to exactly [count] bars. */
    fun resample(values: FloatArray, count: Int): FloatArray {
        if (count <= 0 || values.isEmpty()) return FloatArray(0)
        if (values.size == count) return values.copyOf()
        val out = FloatArray(count)
        for (i in 0 until count) {
            val from = i * values.size / count
            val to = maxOf(from + 1, (i + 1) * values.size / count).coerceAtMost(values.size)
            var peak = 0f
            for (j in from until to) if (values[j] > peak) peak = values[j]
            out[i] = peak
        }
        return out
    }

    /**
     * Buckets an analysis energy curve into [count] bars over
     * [durationSeconds]: each bar takes the loudest sample that falls in it,
     * and a bar no sample falls in keeps the previous bar's value — the curve
     * is a smear at this scale anyway; what matters is the shape. Null when
     * the curve cannot describe the track: empty, or ending well before the
     * track does (a curve measured off a shorter cut must not be drawn over
     * a longer one).
     */
    fun fromEnergyCurve(curve: List<EnergySample>, durationSeconds: Double, count: Int = BAR_COUNT): FloatArray? {
        if (curve.isEmpty() || durationSeconds <= 0.0 || count <= 0) return null
        val sorted = curve.sortedBy { it.time }
        if (sorted.last().time < durationSeconds * 0.9) return null
        val raw = FloatArray(count)
        var carried = 0f
        var index = 0
        for (bar in 0 until count) {
            val end = durationSeconds * (bar + 1) / count
            var peak = carried
            while (index < sorted.size && sorted[index].time < end) {
                val energy = sorted[index].energy.toFloat()
                if (energy > peak) peak = energy
                index++
            }
            raw[bar] = peak
            carried = peak
        }
        return normalize(raw)
    }
}

/**
 * Reduces a streamed decode into [count] peak bars over [durationSeconds],
 * chunk by chunk, so a whole track's PCM is never held. [coverage] is how
 * far into the track decoded audio actually reached; a copy that stops
 * early reports its true coverage rather than letting a silent tail be
 * drawn as music.
 */
class WaveformPeakBinner(private val count: Int, private val durationSeconds: Double) {

    private val peaks = FloatArray(count)

    var coveredSeconds: Double = 0.0
        private set

    fun add(samples: FloatArray, atSeconds: Double, sampleRate: Int) {
        if (sampleRate <= 0 || durationSeconds <= 0.0 || count <= 0 || samples.isEmpty()) return
        val binsPerSample = count / (durationSeconds * sampleRate)
        val firstBin = atSeconds * count / durationSeconds
        for (i in samples.indices) {
            val bin = (firstBin + i * binsPerSample).toInt()
            if (bin < 0) continue
            if (bin >= count) break
            val amplitude = abs(samples[i])
            if (amplitude > peaks[bin]) peaks[bin] = amplitude
        }
        val end = atSeconds + samples.size.toDouble() / sampleRate
        if (end > coveredSeconds) coveredSeconds = end
    }

    val coverage: Double
        get() = if (durationSeconds > 0.0) (coveredSeconds / durationSeconds).coerceIn(0.0, 1.0) else 0.0

    fun bars(): FloatArray = WaveformMath.normalize(peaks)
}
