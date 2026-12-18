package com.music.bitchord.data.playalong

import com.music.bitchord.data.model.Song
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PlayAlongTheoryTest {

    @Test
    fun timelineActiveIndexHandlesBoundariesAndTransitions() {
        val timeline = ChordTimeline(
            trackId = "track_1",
            keyLabel = "A minor",
            bpm = 100,
            segments = listOf(
                ChordSegment("s0", ChordSymbol(PitchClass.A, ChordQuality.MINOR), startMs = 1_000L, endMs = 5_000L),
                ChordSegment("s1", ChordSymbol(PitchClass.F, ChordQuality.MAJOR), startMs = 5_000L, endMs = 9_000L),
                ChordSegment("s2", ChordSymbol(PitchClass.C, ChordQuality.MAJOR), startMs = 9_000L, endMs = 13_000L),
                ChordSegment("s3", ChordSymbol(PitchClass.G, ChordQuality.MAJOR), startMs = 13_000L, endMs = 17_000L),
            ),
            isPreview = true,
        )

        assertEquals(0, timeline.activeIndexAt(0L))
        assertEquals(0, timeline.activeIndexAt(1_000L))
        assertEquals(0, timeline.activeIndexAt(4_999L))
        assertEquals(1, timeline.activeIndexAt(5_000L))
        assertEquals(2, timeline.activeIndexAt(9_000L))
        assertEquals(3, timeline.activeIndexAt(16_999L))
        assertEquals(3, timeline.activeIndexAt(17_000L))
        assertEquals(3, timeline.activeIndexAt(25_000L))

        val upcoming = timeline.upcomingAfter(activeIndex = 1, count = 2)
        assertEquals(listOf("s2", "s3"), upcoming.map { it.id })
        assertEquals(emptyList(), timeline.upcomingAfter(activeIndex = 3, count = 2))
    }

    @Test
    fun transposeAndCapoMathAreMusicallyExact() {
        val bMinor = ChordSymbol(PitchClass.B, ChordQuality.MINOR)
        val capo2 = bMinor.resolveForGuitar(transposeSemitones = 0, capoFret = 2, tuning = GuitarTuning.STANDARD)
        assertEquals("Am", capo2.playedShape.displayName())
        assertEquals("Bm", capo2.soundingChord.displayName())
        assertTrue(capo2.differsFromSounding)

        val gMajor = ChordSymbol(PitchClass.G, ChordQuality.MAJOR)
        val ebStandard = gMajor.resolveForGuitar(transposeSemitones = 0, capoFret = 0, tuning = GuitarTuning.HALF_STEP_DOWN)
        assertEquals("G#", ebStandard.playedShape.displayName(preferFlats = false))
        assertEquals("Ab", ebStandard.playedShape.displayName(preferFlats = true))
        assertEquals("G", ebStandard.soundingChord.displayName())

        val ebWithCapo1 = gMajor.resolveForGuitar(transposeSemitones = 0, capoFret = 1, tuning = GuitarTuning.HALF_STEP_DOWN)
        assertEquals("G", ebWithCapo1.playedShape.displayName())
        assertEquals("G", ebWithCapo1.soundingChord.displayName())

        // Wrap around all 12 semitones
        for (pc in PitchClass.entries) {
            assertEquals(pc, pc.transpose(12))
            assertEquals(pc, pc.transpose(-12))
            assertEquals(pc, pc.transpose(5).transpose(-5))
        }
    }

    @Test
    fun emptyTimelineNegativeSeekAndSegmentProgressAreHandledCleanly() {
        val emptyTimeline = ChordTimeline(
            trackId = "empty",
            keyLabel = null,
            bpm = null,
            segments = emptyList(),
            isPreview = true,
        )
        assertEquals(-1, emptyTimeline.activeIndexAt(0L))
        assertEquals(emptyList(), emptyTimeline.upcomingAfter(0, count = 2))

        val segment = ChordSegment(
            id = "s0",
            chord = ChordSymbol(PitchClass.E, ChordQuality.MINOR),
            startMs = 4_000L,
            endMs = 8_000L,
        )
        assertEquals(0f, segment.progressAt(1_000L))
        assertEquals(0f, segment.progressAt(4_000L))
        assertEquals(0.5f, segment.progressAt(6_000L))
        assertEquals(1f, segment.progressAt(8_000L))
        assertEquals(1f, segment.progressAt(12_000L))

        val timeline = ChordTimeline(
            trackId = "track_seek",
            keyLabel = "E minor",
            bpm = 120,
            segments = listOf(
                segment,
                ChordSegment("s1", ChordSymbol(PitchClass.G, ChordQuality.MAJOR), 8_000L, 12_000L),
            ),
            isPreview = true,
        )
        assertEquals(0, timeline.activeIndexAt(-500L))
        assertEquals(1, timeline.activeIndexAt(8_000L))
        // Seek backwards strictly follows new playback position
        assertEquals(0, timeline.activeIndexAt(4_200L))
    }

    @Test
    fun transposeCapoRangesAndDropDAdjustmentsAreValid() {
        // Explicit -6..+6 transpose wrap-around preserves chord quality & bass
        val cSharpMinor = ChordSymbol(PitchClass.C_SHARP, ChordQuality.MINOR, bass = PitchClass.G_SHARP)
        val plus6 = cSharpMinor.resolveForGuitar(transposeSemitones = 6, capoFret = 0, tuning = GuitarTuning.STANDARD)
        assertEquals("Gm/D", plus6.soundingChord.displayName())
        assertEquals(PitchClass.D, plus6.soundingChord.bass)
        val minus6 = cSharpMinor.resolveForGuitar(transposeSemitones = -6, capoFret = 0, tuning = GuitarTuning.STANDARD)
        assertEquals(plus6.soundingChord, minus6.soundingChord)

        // Capo 7 shifts sounding C down to played F while sounding chord stays C
        val cMajor = ChordSymbol(PitchClass.C, ChordQuality.MAJOR)
        val capo7 = cMajor.resolveForGuitar(transposeSemitones = 0, capoFret = ChordSymbol.MAX_CAPO_FRET, tuning = GuitarTuning.STANDARD)
        assertEquals("F", capo7.playedShape.displayName())
        assertEquals("C", capo7.soundingChord.displayName())

    }
}
