/*
 * Copyright (C) 2026 Shivanshu (code4nigel) <https://github.com/code4nigel/ChordPlay>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.music.bitchord.data.playalong

import com.music.bitchord.data.model.Song
import kotlinx.coroutines.flow.StateFlow

/**
 * A single contiguous time span within a [ChordTimeline] representing one active chord.
 */
data class ChordSegment(
    val id: String,
    val chord: ChordSymbol,
    val startMs: Long,
    val endMs: Long,
    val confidence: Float? = null,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(1L)

    fun progressAt(positionMs: Long): Float {
        if (endMs <= startMs) return 0f
        return ((positionMs - startMs).toFloat() / (endMs - startMs).toFloat()).coerceIn(0f, 1f)
    }
}

/**
 * Time-ordered progression of chords synchronized to a specific track's real playback position.
 *
 * When [isPreview] is true, the UI MUST display an honest preview badge and never present
 * the sample progression as audio-detected chords (see ADR-0002).
 */
data class ChordTimeline(
    val trackId: String,
    val keyLabel: String?,
    val bpm: Int?,
    val segments: List<ChordSegment>,
    val isPreview: Boolean,
) {
    /**
     * Binary search for the active [ChordSegment] index at [positionMs], or `-1` when empty.
     *
     * - Before the first segment's [ChordSegment.startMs], returns `0` so the opening chord is ready.
     * - On exact transition timestamps (`positionMs == next.startMs`), returns the entering segment.
     * - At or after the final segment's [ChordSegment.endMs], clamps to the last segment index.
     */
    fun activeIndexAt(positionMs: Long): Int {
        if (segments.isEmpty()) return -1
        if (positionMs <= segments.first().startMs) return 0
        if (positionMs >= segments.last().endMs) return segments.lastIndex

        var low = 0
        var high = segments.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            val seg = segments[mid]
            when {
                positionMs < seg.startMs -> high = mid - 1
                positionMs >= seg.endMs -> low = mid + 1
                else -> return mid
            }
        }
        return low.coerceIn(0, segments.lastIndex)
    }

    fun activeSegmentAt(positionMs: Long): ChordSegment? {
        val index = activeIndexAt(positionMs)
        return segments.getOrNull(index)
    }

    /** Returns up to [count] upcoming segments immediately following [activeIndex]. */
    fun upcomingAfter(activeIndex: Int, count: Int = 2): List<ChordSegment> {
        if (segments.isEmpty() || count <= 0) return emptyList()
        val start = (activeIndex + 1).coerceAtLeast(0)
        if (start > segments.lastIndex) return emptyList()
        return segments.subList(start, minOf(segments.size, start + count))
    }

    /** Distinct short chord preview ribbon (e.g. `Am · F · C · G`) for collapsed cards and sheets. */
    fun previewRibbon(maxCount: Int = 4, preferFlats: Boolean = false): List<ChordSymbol> {
        if (segments.isEmpty() || maxCount <= 0) return emptyList()
        val unique = ArrayList<ChordSymbol>(maxCount)
        for (segment in segments) {
            if (unique.lastOrNull() != segment.chord && segment.chord !in unique) {
                unique.add(segment.chord)
                if (unique.size >= maxCount) break
            }
        }
        return unique
    }
}

/** Why a source cannot be analyzed for Play Along chords. */
enum class UnsupportedSourceReason {
    LIVE_RADIO,
    SPOKEN_WORD,
    SHARED_URL,
}

/** Structured failure categories for Play Along chord analysis so UI renders localized copy. */
enum class ChordAnalysisFailureReason {
    DURATION_EXCEEDED,
    OFFLINE_OR_NETWORK,
    STREAM_TOO_LARGE,
    TIMED_OUT,
    NO_CHORDS_DETECTED,
    GENERIC,
    /** Discguise: the on-demand neural chord model (or the ONNX runtime carrying it) is not on the device yet. */
    MODEL_NOT_DOWNLOADED,
}

/**
 * Honest lifecycle states for Play Along chord analysis (no invented percentage progress).
 */
sealed interface ChordAnalysisState {
    data object Idle : ChordAnalysisState
    data class Preparing(val sourceName: String? = null) : ChordAnalysisState
    data class Analyzing(val sourceName: String? = null) : ChordAnalysisState
    data class Ready(val timeline: ChordTimeline) : ChordAnalysisState
    data class UnsupportedSource(
        val reason: UnsupportedSourceReason,
        val detail: String? = null,
    ) : ChordAnalysisState
    data class UnsupportedFormat(
        val fileName: String? = null,
        val mimeType: String? = null,
    ) : ChordAnalysisState
    data class Failed(
        val message: String? = null,
        val reason: ChordAnalysisFailureReason? = null,
    ) : ChordAnalysisState
}

/**
 * Pluggable source of [ChordTimeline]s for Play Along (ChordPlay ADR-0002).
 *
 * Discguise binds the on-device ONNX source ([AndroidChordTimelineSource] in the app
 * module) behind this exact contract. ChordPlay's preview source, which fabricates a
 * sample progression, is deliberately not ported: Discguise shows no invented chords.
 */
interface ChordTimelineSource {
    fun stateFor(trackId: String): StateFlow<ChordAnalysisState>
    fun requestAnalysis(song: Song, durationMs: Long)
    fun retry(song: Song, durationMs: Long)
    fun setDebugStateOverride(trackId: String, state: ChordAnalysisState?)
    fun clearDebugStateOverride(trackId: String) = setDebugStateOverride(trackId, null)
}
