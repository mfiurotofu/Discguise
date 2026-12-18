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
package com.music.bitchord.ui.components

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.playalong.ChordAnalysisFailureReason
import com.music.bitchord.data.playalong.ChordAnalysisState
import com.music.bitchord.data.playalong.ChordTimeline
import com.music.bitchord.data.playalong.GuitarTuning
import com.music.bitchord.data.playalong.UnsupportedSourceReason
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.PlaybackPosition
import com.music.bitchord.playback.playalong.AndroidChordTimelineSource
import com.music.bitchord.playback.playalong.ChordModelManager
import com.music.bitchord.playback.playalong.ChordModelState
import com.music.bitchord.playback.smart.AutomixEngine
import com.music.bitchord.ui.player.PlayAlongSessionState
import com.music.bitchord.ui.player.PlayAlongTimeline
import com.music.bitchord.ui.player.formatSignedSemitones
import com.music.bitchord.ui.player.rememberPlayAlongSessionState
import dev.chrisbanes.haze.HazeState

/**
 * Play Along, from ChordPlay: the window the player's ⋯ menu opens, in the
 * same seat as [AudioEffectsHost] — an alert over the player, in the player's
 * own sheet. It shows the playing track's detected chord progression as a
 * strip synced to the real playhead, with the current chord large, the next
 * ones after it, and the session's transpose / capo steppers.
 *
 * The chords come from the on-device neural stage ([AndroidChordTimelineSource]):
 * the BTC model is a download, not baggage, so the window also carries the
 * model's management — the listener's opt-in switch, the download with its
 * real progress, and deletion. Nothing is analyzed until the listener asks.
 */
object PlayAlong {
    var song by mutableStateOf<Song?>(null)
        private set

    private var sourceRef: AndroidChordTimelineSource? = null

    fun source(context: Context): AndroidChordTimelineSource =
        sourceRef ?: AndroidChordTimelineSource(context.applicationContext).also { sourceRef = it }

    fun open(context: Context, song: Song) {
        source(context)
        this.song = song
    }

    fun close() {
        song = null
    }
}

@Composable
fun PlayAlongHost(
    hazeState: HazeState,
    position: PlaybackPosition,
    durationMs: Long,
    onSeek: (Long) -> Unit,
) {
    val song = PlayAlong.song ?: return
    AlertScaffold(
        hazeState = hazeState,
        onDismiss = { PlayAlong.close() },
        width = 420.dp,
        fitScreen = true,
    ) {
        PlayAlongBody(song, position, durationMs, onSeek)
    }
}

@Composable
private fun PlayAlongBody(
    song: Song,
    position: PlaybackPosition,
    durationMs: Long,
    onSeek: (Long) -> Unit,
) {
    val context = LocalContext.current
    val source = remember { PlayAlong.source(context) }
    val state by source.stateFor(song.videoId).collectAsStateWithLifecycle()
    val session = rememberPlayAlongSessionState(song.videoId)
    val reduceAnimation by AppSettings.reduceAnimation.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        Text(
            text = stringResource(R.string.play_along),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "${song.title} — ${song.artist}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
        Spacer(Modifier.height(16.dp))

        when (val s = state) {
            ChordAnalysisState.Idle -> {
                Button(
                    onClick = { source.requestAnalysis(song, durationMs) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.play_along_analyze)) }
            }

            is ChordAnalysisState.Preparing -> {
                WorkingRow(stringResource(R.string.play_along_preparing))
            }

            is ChordAnalysisState.Analyzing -> {
                WorkingRow(stringResource(R.string.play_along_analyzing))
            }

            is ChordAnalysisState.Ready -> {
                PlayAlongNow(
                    timeline = s.timeline,
                    session = session,
                    position = position,
                    reduceAnimation = reduceAnimation,
                    onSeek = onSeek,
                )
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { source.retry(song, durationMs) }) {
                    Text(stringResource(R.string.play_along_reanalyze))
                }
            }

            is ChordAnalysisState.UnsupportedSource -> {
                Text(
                    text = stringResource(
                        when (s.reason) {
                            UnsupportedSourceReason.LIVE_RADIO -> R.string.play_along_unsupported_live
                            UnsupportedSourceReason.SPOKEN_WORD -> R.string.play_along_unsupported_spoken
                            UnsupportedSourceReason.SHARED_URL -> R.string.play_along_unsupported_shared
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            is ChordAnalysisState.UnsupportedFormat -> {
                Text(
                    text = stringResource(R.string.play_along_unsupported_format),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            is ChordAnalysisState.Failed -> {
                Text(
                    text = when (s.reason) {
                        ChordAnalysisFailureReason.MODEL_NOT_DOWNLOADED ->
                            stringResource(R.string.play_along_model_needed)

                        ChordAnalysisFailureReason.NO_CHORDS_DETECTED ->
                            stringResource(R.string.play_along_no_chords)

                        ChordAnalysisFailureReason.DURATION_EXCEEDED ->
                            stringResource(R.string.play_along_too_long)

                        else -> s.message ?: stringResource(R.string.play_along_failed)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (s.reason != ChordAnalysisFailureReason.MODEL_NOT_DOWNLOADED) {
                    TextButton(onClick = { source.retry(song, durationMs) }) {
                        Text(stringResource(R.string.retry))
                    }
                }
            }
        }

        Spacer(Modifier.height(20.dp))
        PlayAlongModelSection()
    }
}

@Composable
private fun WorkingRow(label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        Spacer(Modifier.size(12.dp))
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * The live part of the window. The playhead is read here and only here —
 * [PlaybackPosition] is a leaf read by design, and this card is the leaf.
 */
@Composable
private fun PlayAlongNow(
    timeline: ChordTimeline,
    session: PlayAlongSessionState,
    position: PlaybackPosition,
    reduceAnimation: Boolean,
    onSeek: (Long) -> Unit,
) {
    val positionMs = position.positionMs
    val active = timeline.activeSegmentAt(positionMs)
    val activeIndex = timeline.activeIndexAt(positionMs)
    val upcoming = timeline.upcomingAfter(activeIndex, count = 2)
    val display = active?.let { session.resolveChord(it.chord, GuitarTuning.STANDARD) }

    Row(verticalAlignment = Alignment.Bottom) {
        Text(
            text = display?.playedShape?.displayName() ?: "—",
            style = MaterialTheme.typography.displaySmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
        if (upcoming.isNotEmpty()) {
            Spacer(Modifier.size(14.dp))
            Text(
                text = upcoming.joinToString("  ·  ") {
                    session.resolveChord(it.chord, GuitarTuning.STANDARD).playedShape.displayName()
                },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }
    }

    val meta = buildList {
        timeline.keyLabel?.let { add("${stringResource(R.string.play_along_key)} $it") }
        timeline.bpm?.let { add("$it ${stringResource(R.string.play_along_bpm)}") }
    }
    if (meta.isNotEmpty()) {
        Text(
            text = meta.joinToString("   "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Spacer(Modifier.height(12.dp))

    PlayAlongTimeline(
        timeline = timeline,
        session = session,
        tuning = GuitarTuning.STANDARD,
        position = position,
        accent = MaterialTheme.colorScheme.primary,
        highlight = MaterialTheme.colorScheme.tertiary,
        reduceAnimation = reduceAnimation,
        onSeek = onSeek,
    )

    Spacer(Modifier.height(12.dp))
    StepperRow(
        label = stringResource(R.string.play_along_transpose),
        value = formatSignedSemitones(session.transposeSemitones),
        onStep = { session.stepTranspose(it) },
    )
    StepperRow(
        label = stringResource(R.string.play_along_capo),
        value = session.capoFret.toString(),
        onStep = { session.stepCapo(it) },
    )
}

@Composable
private fun StepperRow(label: String, value: String, onStep: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { onStep(-1) }) {
                Icon(Icons.Rounded.Remove, contentDescription = null)
            }
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
            )
            IconButton(onClick = { onStep(1) }) {
                Icon(Icons.Rounded.Add, contentDescription = null)
            }
        }
    }
}

/** The neural stage's management: opt-in switch, the model's state, and the engine note. */
@Composable
private fun PlayAlongModelSection() {
    val context = LocalContext.current
    val neural by AppSettings.playAlongNeuralModelEnabled.collectAsStateWithLifecycle()
    val modelState by ChordModelManager.state.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { ChordModelManager.refreshState(context) }

    Text(
        text = stringResource(R.string.play_along_neural),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = stringResource(R.string.play_along_neural_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = neural,
            onCheckedChange = { AppSettings.setPlayAlongNeuralModelEnabled(it) },
        )
    }
    Spacer(Modifier.height(8.dp))

    when (val m = modelState) {
        ChordModelState.NotDownloaded -> {
            Button(onClick = { ChordModelManager.ensureDownloadedAsync(context) }) {
                Text(stringResource(R.string.play_along_model_download))
            }
        }

        is ChordModelState.Downloading -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    progress = { m.progress },
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.size(12.dp))
                Text(
                    text = stringResource(R.string.play_along_model_downloading),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        ChordModelState.Verifying -> {
            WorkingRow(stringResource(R.string.play_along_model_verifying))
        }

        is ChordModelState.Ready -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.play_along_model_ready),
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = { ChordModelManager.deleteModel(context) }) {
                    Text(stringResource(R.string.play_along_model_delete))
                }
            }
        }

        is ChordModelState.Error -> {
            Text(
                text = stringResource(R.string.play_along_model_error),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            TextButton(onClick = { ChordModelManager.ensureDownloadedAsync(context) }) {
                Text(stringResource(R.string.retry))
            }
        }
    }

    if (!AutomixEngine.isReady) {
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.play_along_engine_missing),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = { AutomixEngine.requestOn() }) {
            Text(stringResource(R.string.play_along_engine_get))
        }
    }
}
