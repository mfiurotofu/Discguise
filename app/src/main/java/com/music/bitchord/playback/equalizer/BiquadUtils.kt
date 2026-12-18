package com.music.bitchord.playback.equalizer

import com.music.bitchord.data.settings.ParametricEqBand
import com.music.bitchord.data.settings.ParametricEqConfig
import com.music.bitchord.data.settings.ParametricEqFilterType
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * High-precision 64-bit floating-point Biquad filter coefficient and frequency-response
 * computation based on the Robert Bristow-Johnson (RBJ) Audio EQ Cookbook and
 * RootlessJamesDSP / EEL2 LiveProg implementation.
 */
object BiquadUtils {

    /**
     * Normalized biquad coefficients (divided by a0 so a0 = 1.0).
     * Transfer function:
     *   H(z) = (b0 + b1*z^-1 + b2*z^-2) / (1 + a1*z^-1 + a2*z^-2)
     * Difference equation:
     *   y[n] = b0*x[n] + b1*x[n-1] + b2*x[n-2] - a1*y[n-1] - a2*y[n-2]
     */
    data class BiquadCoefficients(
        val b0: Double = 1.0,
        val b1: Double = 0.0,
        val b2: Double = 0.0,
        val a1: Double = 0.0,
        val a2: Double = 0.0,
    )

    data class ChannelFrequencyResponse(
        val frequencies: DoubleArray,
        val globalGainsDb: DoubleArray,
        val leftGainsDb: DoubleArray,
        val rightGainsDb: DoubleArray,
    )

    fun computeCoefficients(
        band: ParametricEqBand,
        sampleRate: Double = 48_000.0,
    ): BiquadCoefficients {
        if (!band.enabled) return BiquadCoefficients()
        return computeCoefficients(
            frequency = band.frequencyHz.toDouble(),
            gainDb = band.gainDb.toDouble(),
            q = band.q.toDouble(),
            filterType = band.filterType,
            sampleRate = sampleRate,
        )
    }

    fun computeCoefficients(
        frequency: Double,
        gainDb: Double,
        q: Double,
        filterType: ParametricEqFilterType,
        sampleRate: Double = 48_000.0,
    ): BiquadCoefficients {
        if (sampleRate <= 0.0 || !frequency.isFinite() || !q.isFinite() || !gainDb.isFinite()) {
            return BiquadCoefficients()
        }
        val nyquistSafeMax = (sampleRate * 0.495).coerceAtLeast(ParametricEqBand.MIN_FREQUENCY_HZ.toDouble())
        val safeFreq = frequency.coerceIn(ParametricEqBand.MIN_FREQUENCY_HZ.toDouble(), nyquistSafeMax)
        val safeQ = q.coerceIn(ParametricEqBand.MIN_Q.toDouble(), ParametricEqBand.MAX_Q.toDouble())
        val safeGain = gainDb.coerceIn(ParametricEqBand.MIN_GAIN_DB.toDouble(), ParametricEqBand.MAX_GAIN_DB.toDouble())

        val w0 = 2.0 * PI * safeFreq / sampleRate
        val sinW0 = sin(w0)
        val cosW0 = cos(w0)
        val alpha = sinW0 / (2.0 * safeQ)
        val A = 10.0.pow(safeGain / 40.0)

        val b0: Double
        val b1: Double
        val b2: Double
        val a0: Double
        val a1: Double
        val a2: Double

        when (filterType) {
            ParametricEqFilterType.PEAKING -> {
                if (safeGain == 0.0) return BiquadCoefficients()
                b0 = 1.0 + alpha * A
                b1 = -2.0 * cosW0
                b2 = 1.0 - alpha * A
                a0 = 1.0 + alpha / A
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha / A
            }
            ParametricEqFilterType.LOW_SHELF -> {
                if (safeGain == 0.0) return BiquadCoefficients()
                val sqrtA = sqrt(A)
                val twoSqrtAAlpha = 2.0 * sqrtA * alpha
                b0 = A * ((A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha)
                b1 = 2.0 * A * ((A - 1.0) - (A + 1.0) * cosW0)
                b2 = A * ((A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha)
                a0 = (A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha
                a1 = -2.0 * ((A - 1.0) + (A + 1.0) * cosW0)
                a2 = (A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha
            }
            ParametricEqFilterType.HIGH_SHELF -> {
                if (safeGain == 0.0) return BiquadCoefficients()
                val sqrtA = sqrt(A)
                val twoSqrtAAlpha = 2.0 * sqrtA * alpha
                b0 = A * ((A + 1.0) + (A - 1.0) * cosW0 + twoSqrtAAlpha)
                b1 = -2.0 * A * ((A - 1.0) + (A + 1.0) * cosW0)
                b2 = A * ((A + 1.0) + (A - 1.0) * cosW0 - twoSqrtAAlpha)
                a0 = (A + 1.0) - (A - 1.0) * cosW0 + twoSqrtAAlpha
                a1 = 2.0 * ((A - 1.0) - (A + 1.0) * cosW0)
                a2 = (A + 1.0) - (A - 1.0) * cosW0 - twoSqrtAAlpha
            }
            ParametricEqFilterType.LOW_PASS -> {
                b0 = (1.0 - cosW0) / 2.0
                b1 = 1.0 - cosW0
                b2 = (1.0 - cosW0) / 2.0
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
            ParametricEqFilterType.HIGH_PASS -> {
                b0 = (1.0 + cosW0) / 2.0
                b1 = -(1.0 + cosW0)
                b2 = (1.0 + cosW0) / 2.0
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
            ParametricEqFilterType.BAND_PASS -> {
                b0 = alpha
                b1 = 0.0
                b2 = -alpha
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
            ParametricEqFilterType.NOTCH -> {
                b0 = 1.0
                b1 = -2.0 * cosW0
                b2 = 1.0
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
            ParametricEqFilterType.ALL_PASS -> {
                b0 = 1.0 - alpha
                b1 = -2.0 * cosW0
                b2 = 1.0 + alpha
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
        }

        if (!a0.isFinite() || a0 == 0.0) return BiquadCoefficients()
        val invA0 = 1.0 / a0
        return BiquadCoefficients(
            b0 = b0 * invA0,
            b1 = b1 * invA0,
            b2 = b2 * invA0,
            a1 = a1 * invA0,
            a2 = a2 * invA0,
        )
    }

    /**
     * Evaluates |H(e^(j*w))| in dB at [frequency] Hz.
     */
    fun magnitudeResponse(
        coeffs: BiquadCoefficients,
        frequency: Double,
        sampleRate: Double = 48_000.0,
    ): Double {
        val omega = 2.0 * PI * frequency / sampleRate
        val cosW = cos(omega)
        val cos2W = cos(2.0 * omega)
        val sinW = sin(omega)
        val sin2W = sin(2.0 * omega)

        val numReal = coeffs.b0 + coeffs.b1 * cosW + coeffs.b2 * cos2W
        val numImag = -(coeffs.b1 * sinW + coeffs.b2 * sin2W)

        val denReal = 1.0 + coeffs.a1 * cosW + coeffs.a2 * cos2W
        val denImag = -(coeffs.a1 * sinW + coeffs.a2 * sin2W)

        val numMagSq = numReal * numReal + numImag * numImag
        val denMagSq = denReal * denReal + denImag * denImag

        return if (denMagSq > 0.0 && numMagSq > 0.0) {
            10.0 * log10(numMagSq / denMagSq)
        } else {
            0.0
        }
    }

    fun computeCombinedResponse(
        bands: List<ParametricEqBand>,
        preampDb: Double = 0.0,
        numPoints: Int = 256,
        minFreq: Double = 20.0,
        maxFreq: Double = 20_000.0,
        sampleRate: Double = 48_000.0,
    ): List<Pair<Double, Double>> {
        val logMin = ln(minFreq)
        val logMax = ln(maxFreq)
        val activeCoeffs = bands.filter { it.enabled }.map { computeCoefficients(it, sampleRate) }
        return List(numPoints) { i ->
            val t = i.toDouble() / (numPoints - 1).coerceAtLeast(1).toDouble()
            val freq = exp(logMin + t * (logMax - logMin))
            var gain = preampDb
            for (c in activeCoeffs) {
                gain += magnitudeResponse(c, freq, sampleRate)
            }
            freq to gain
        }
    }

    fun computeChannelResponses(
        config: ParametricEqConfig,
        numPoints: Int = 240,
        minFreq: Double = 20.0,
        maxFreq: Double = 20_000.0,
        sampleRate: Double = 48_000.0,
    ): ChannelFrequencyResponse {
        val logMin = ln(minFreq)
        val logMax = ln(maxFreq)
        val freqs = DoubleArray(numPoints)
        val globalGains = DoubleArray(numPoints)
        val leftGains = DoubleArray(numPoints)
        val rightGains = DoubleArray(numPoints)

        val globalCoeffs = config.globalBands.filter { it.enabled }.map { computeCoefficients(it, sampleRate) }
        val leftCoeffs = config.leftBands.filter { it.enabled }.map { computeCoefficients(it, sampleRate) }
        val rightCoeffs = config.rightBands.filter { it.enabled }.map { computeCoefficients(it, sampleRate) }

        val leftPreamp = config.effectiveLeftPreampDb.toDouble()
        val rightPreamp = config.effectiveRightPreampDb.toDouble()
        val basePreamp = config.totalPreampDb.toDouble()

        for (i in 0 until numPoints) {
            val t = i.toDouble() / (numPoints - 1).coerceAtLeast(1).toDouble()
            val freq = exp(logMin + t * (logMax - logMin))
            freqs[i] = freq

            var gDb = 0.0
            for (c in globalCoeffs) gDb += magnitudeResponse(c, freq, sampleRate)

            var lDb = gDb + leftPreamp
            for (c in leftCoeffs) lDb += magnitudeResponse(c, freq, sampleRate)

            var rDb = gDb + rightPreamp
            for (c in rightCoeffs) rDb += magnitudeResponse(c, freq, sampleRate)

            globalGains[i] = gDb + basePreamp
            leftGains[i] = lDb
            rightGains[i] = rDb
        }

        return ChannelFrequencyResponse(
            frequencies = freqs,
            globalGainsDb = globalGains,
            leftGainsDb = leftGains,
            rightGainsDb = rightGains,
        )
    }

}
