package com.music.bitchord.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.AudioFx
import com.music.bitchord.data.settings.SongAudioFx
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import com.music.bitchord.ui.screens.SegmentedControl
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Audio Effects: the window the player's ⋯ menu opens, from Dial — there it
 * also grows out of a hold on the Play button; here the menu row is the way
 * in, and the card is one of the app's alerts ([AlertScaffold], the popup
 * tier), drawn over the player by its host in the player's own sheet, as
 * [SongInfoAlert] is. What a visit means — the draft, the preview, the one
 * commit point — is [AudioFxSession]'s, as it was in Dial.
 *
 * - lock: always apply to this song (its own effects, kept per song).
 * - chain: keep between songs (the effects carry on to the next ones).
 */
object AudioEffects {
    var session by mutableStateOf<AudioFxSession?>(null)
        private set

    fun open() {
        if (session != null) return
        // The song playing as the window opens: whose lock it shows and saves.
        val songId = SongAudioFx.playingId
        session = AudioFxSession(
            before = AppSettings.audioFx(),
            chainBefore = AppSettings.playbackFxChain.value,
            lockBefore = SongAudioFx.of(songId) != null,
            preview = AppSettings::previewAudioFx,
            keep = { fx, chain, lock -> AppSettings.saveAudioFx(fx, chain, lock, songId) },
        )
    }

    /** Closes, keeping the draft when [saved], else putting back what was there. The first close wins. */
    fun close(saved: Boolean) {
        val now = session ?: return
        session = null
        if (saved) now.save() else now.dismiss()
    }
}

/**
 * [AudioEffects]' card, over the player: hosted in the player's sheet next
 * to [SongInfoAlert], whose window that is — the sheet is a window of its
 * own, and an alert drawn outside it would sit under the player.
 */
@Composable
fun AudioEffectsHost(hazeState: HazeState) {
    val session = AudioEffects.session ?: return
    AlertScaffold(
        hazeState = hazeState,
        onDismiss = { AudioEffects.close(saved = false) },
        width = 420.dp,
        fitScreen = true,
    ) {
        AudioEffectsBody(session)
    }
}

@Composable
private fun AudioEffectsBody(session: AudioFxSession) {
    val fx = session.draft
    val reduceMotion = AppSettings.reduceAnimation.collectAsStateWithLifecycle().value
    val bitPerfect = AppSettings.bitPerfectMode.collectAsStateWithLifecycle().value !=
        com.music.bitchord.data.settings.BitPerfectMode.OFF
    val ink = MaterialTheme.colorScheme.onSurface
    val accent = MaterialTheme.colorScheme.primary
    val lineFill = MaterialTheme.colorScheme.surfaceVariant
    val saveInk = MaterialTheme.colorScheme.onPrimary
    val haptics = rememberHaptics()
    var saving by remember { mutableStateOf(false) }
    // Save: the check, a beat, then the card goes through the popup's own exit.
    val saveAndClose = animatedExit { AudioEffects.close(saved = true) }
    LaunchedEffect(saving) {
        if (!saving) return@LaunchedEffect
        delay(if (reduceMotion) 120 else 380)
        saveAndClose()
    }
    Column(Modifier.padding(top = 20.dp, bottom = 16.dp)) {
        AudioEffectsHeader(session.lock, session.chain, ink, accent, reduceMotion, session::toggleLock, session::toggleChain)
        if (bitPerfect) {
            Text(
                stringResource(R.string.fx_not_on_output),
                color = ink.copy(alpha = 0.7f),
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
            )
        }
        Column(
            Modifier
                .heightIn(max = 380.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StaggeredLine(0, reduceMotion) {
                FxLine(lineFill) {
                    FxSliderRow(
                        title = stringResource(R.string.fx_speed),
                        value = AudioFx.speedText(fx.speed),
                        position = fx.speed,
                        range = AudioFx.MIN_SPEED..AudioFx.MAX_SPEED,
                        steps = ((AudioFx.MAX_SPEED - AudioFx.MIN_SPEED) / AudioFx.SPEED_STEP).roundToInt() - 1,
                        neutral = 1f,
                        ink = ink,
                        active = accent,
                    ) { session.change(fx.copy(speed = AudioFx.snapSpeed(it))) }
                    Spacer(Modifier.height(10.dp))
                    SegmentedControl(
                        options = listOf(stringResource(R.string.fx_normal), stringResource(R.string.fx_pitch_shifted)),
                        selectedIndex = if (fx.pitchShift) 1 else 0,
                        onSelect = { session.change(fx.copy(pitchShift = it == 1)) },
                    )
                }
            }
            StaggeredLine(1, reduceMotion) {
                FxLine(lineFill) {
                    FxSliderRow(
                        title = stringResource(R.string.fx_reverb),
                        value = percentText(fx.reverb),
                        position = fx.reverb.toFloat(),
                        range = 0f..100f,
                        steps = 100 / AudioFx.REVERB_STEP - 1,
                        neutral = 0f,
                        ink = ink,
                        active = accent,
                    ) { session.change(fx.copy(reverb = AudioFx.snapStep(it, AudioFx.REVERB_STEP))) }
                }
            }
            StaggeredLine(2, reduceMotion) {
                FxLine(lineFill) {
                    FxSliderRow(
                        title = stringResource(R.string.fx_muffle),
                        value = if (fx.muffle == 0) stringResource(R.string.off) else muffleText(fx.muffle),
                        position = fx.muffle.toFloat(),
                        range = 0f..100f,
                        steps = 100 / AudioFx.MUFFLE_STEP - 1,
                        neutral = 0f,
                        ink = ink,
                        active = accent,
                    ) { session.change(fx.copy(muffle = AudioFx.snapStep(it, AudioFx.MUFFLE_STEP))) }
                }
            }
            StaggeredLine(3, reduceMotion) {
                FxLine(lineFill) {
                    FxSliderRow(
                        title = stringResource(R.string.fx_circle),
                        value = if (fx.circle == 0) stringResource(R.string.off) else circleText(fx.circle),
                        position = fx.circle.toFloat(),
                        range = 0f..100f,
                        steps = 100 / AudioFx.CIRCLE_STEP - 1,
                        neutral = 0f,
                        ink = ink,
                        active = accent,
                    ) { session.change(fx.copy(circle = AudioFx.snapStep(it, AudioFx.CIRCLE_STEP))) }
                }
            }
        }
        StaggeredLine(4, reduceMotion) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PressBounce(onClick = { session.reset() }, enabled = !fx.isNormal) { pressedScale ->
                    Text(
                        stringResource(R.string.fx_reset),
                        color = ink.copy(alpha = if (fx.isNormal) 0.4f else 1f),
                        fontWeight = FontWeight.Medium,
                        fontSize = 15.sp,
                        modifier = Modifier
                            .graphicsLayer { scaleX = pressedScale(); scaleY = pressedScale() }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                PressBounce(
                    onClick = {
                        if (!saving) {
                            haptics.play(Haptic.Select)
                            saving = true
                        }
                    },
                    enabled = !saving,
                ) { pressedScale ->
                    Box(
                        Modifier
                            .graphicsLayer { scaleX = pressedScale(); scaleY = pressedScale() }
                            .clip(CircleShape)
                            .background(accent)
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        AnimatedContent(
                            targetState = saving,
                            transitionSpec = {
                                (fadeIn(tween(160)) + scaleIn(initialScale = 0.6f)) togetherWith (fadeOut(tween(120)) + scaleOut(targetScale = 0.6f))
                            },
                            label = "fxSave",
                        ) { done ->
                            if (done) {
                                Icon(Icons.Rounded.Check, contentDescription = null, tint = saveInk, modifier = Modifier.padding(vertical = 12.dp).size(24.dp))
                            } else {
                                Text(
                                    stringResource(R.string.save),
                                    color = saveInk,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 16.sp,
                                    modifier = Modifier.padding(vertical = 13.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** What the two switches mean together, as the line under the title says it. */
internal fun fxStateLine(lock: Boolean, chain: Boolean): Int = when {
    lock && chain -> R.string.fx_always_song_and_next
    lock -> R.string.fx_always_song
    chain -> R.string.fx_lock_on
    else -> R.string.fx_lock_off
}

/**
 * The title, the line saying what the switches mean together, and the two
 * switches at the top right: the chain (keep between songs) left of the lock
 * (always apply to this song).
 */
@Composable
private fun AudioEffectsHeader(
    locked: Boolean,
    chained: Boolean,
    ink: Color,
    /** The window's accent, as its sliders and Save have it. */
    accent: Color,
    reduceMotion: Boolean,
    onToggleLock: () -> Unit,
    onToggleChain: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.audio_effects), color = ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            AnimatedContent(
                targetState = fxStateLine(locked, chained),
                transitionSpec = {
                    if (reduceMotion) {
                        fadeIn(tween(120)) togetherWith fadeOut(tween(90))
                    } else {
                        (slideInVertically { it / 2 } + fadeIn()) togetherWith (slideOutVertically { -it / 2 } + fadeOut())
                    }
                },
                label = "fxStateLine",
            ) { line ->
                Text(stringResource(line), color = ink.copy(alpha = 0.7f), fontSize = 13.sp)
            }
        }
        FxSwitch(
            on = chained,
            onIcon = Icons.Rounded.Link,
            offIcon = Icons.Rounded.LinkOff,
            description = stringResource(R.string.fx_chain_desc),
            onTint = readableAccent(accent, ink),
            ink = ink,
            label = "fxChain",
            onToggle = onToggleChain,
        )
        Spacer(Modifier.width(4.dp))
        FxSwitch(
            on = locked,
            onIcon = Icons.Rounded.Lock,
            offIcon = Icons.Rounded.LockOpen,
            description = stringResource(R.string.fx_lock_desc),
            onTint = ink,
            ink = ink,
            label = "fxLock",
            onToggle = onToggleLock,
        )
    }
}

/** The accent where it reads against the window's ink's ground; the ink where it would not. */
private fun readableAccent(accent: Color, ink: Color): Color {
    val solid = accent.copy(alpha = 1f)
    // Ink is light on a dark window and dark on a light one: the accent has to stand off the window as the ink does.
    val inkLight = ink.luminance() > 0.5f
    val accentLight = solid.luminance() > 0.25f
    return if (inkLight == accentLight) solid else ink
}

/** One of the header's round switches: its icon morphing between [offIcon] and [onIcon] with a bounce and a haptic. */
@Composable
private fun FxSwitch(
    on: Boolean,
    onIcon: androidx.compose.ui.graphics.vector.ImageVector,
    offIcon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onTint: Color,
    ink: Color,
    label: String,
    onToggle: () -> Unit,
) {
    val haptics = rememberHaptics()
    PressBounce(
        onClick = {
            haptics.play(if (on) Haptic.ToggleOff else Haptic.ToggleOn)
            onToggle()
        },
        enabled = true,
    ) { pressedScale ->
        Box(
            Modifier
                .size(48.dp)
                .graphicsLayer { scaleX = pressedScale(); scaleY = pressedScale() }
                .clip(CircleShape)
                .background(ink.copy(alpha = if (on) 0.16f else 0.06f))
                .semantics {
                    contentDescription = description
                    toggleableState = androidx.compose.ui.state.ToggleableState(on)
                },
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = on,
                transitionSpec = {
                    (fadeIn(tween(140)) + scaleIn(initialScale = 0.5f, animationSpec = spring(dampingRatio = 0.5f))) togetherWith
                        (fadeOut(tween(90)) + scaleOut(targetScale = 0.5f))
                },
                label = label,
            ) { isOn ->
                Icon(if (isOn) onIcon else offIcon, contentDescription = null, tint = if (isOn) onTint else ink, modifier = Modifier.size(22.dp))
            }
        }
    }
}

/** One effect's line, in its own container, a grouped block in the card. */
@Composable
private fun FxLine(fill: Color?, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .then(if (fill != null) Modifier.clip(RoundedCornerShape(20.dp)).background(fill) else Modifier)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) { content() }
}

/** A line coming in a beat after the one above it as the window opens. */
@Composable
private fun StaggeredLine(index: Int, reduceMotion: Boolean, content: @Composable () -> Unit) {
    val shown = remember { Animatable(if (reduceMotion) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (reduceMotion) return@LaunchedEffect
        delay(60L + 45L * index)
        shown.animateTo(1f, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow))
    }
    Box(
        Modifier.graphicsLayer {
            alpha = shown.value.coerceIn(0f, 1f)
            translationY = (1f - shown.value) * 18.dp.toPx()
        },
    ) { content() }
}

/** A label and its value (sliding as it changes), over a stepped slider with a tick per step. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FxSliderRow(
    title: String,
    value: String,
    position: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    neutral: Float,
    ink: Color,
    active: Color,
    onChange: (Float) -> Unit,
) {
    val haptics = rememberHaptics()
    var last by remember { mutableStateOf(position) }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
        Text(title, color = ink, fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        AnimatedContent(
            targetState = value,
            transitionSpec = {
                (slideInVertically { it / 2 } + fadeIn(tween(140))) togetherWith (slideOutVertically { -it / 2 } + fadeOut(tween(100)))
            },
            label = "fxValue",
        ) { shown ->
            Text(shown, color = ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
    }
    val emit: (Float) -> Unit = { v ->
        if (v != last) {
            haptics.play(if (kotlin.math.abs(v - neutral) < 0.001f) Haptic.Tap else Haptic.Tick)
            last = v
        }
        onChange(v)
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val thumbScale by animateFloatAsState(if (pressed) 1.25f else 1f, spring(dampingRatio = 0.5f), label = "fxThumb")
    Slider(
        value = position,
        onValueChange = emit,
        valueRange = range,
        steps = steps,
        interactionSource = interaction,
        colors = SliderDefaults.colors(
            activeTrackColor = active,
            inactiveTrackColor = ink.copy(alpha = 0.18f),
            activeTickColor = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.55f),
            inactiveTickColor = ink.copy(alpha = 0.35f),
        ),
        thumb = {
            Box(
                Modifier
                    .size(22.dp)
                    .graphicsLayer { scaleX = thumbScale; scaleY = thumbScale }
                    .clip(CircleShape)
                    .background(active),
            )
        },
        modifier = Modifier.fillMaxWidth().height(36.dp),
    )
}

/** Press feedback for the window's own buttons: a squeeze under the finger and a spring back. */
@Composable
private fun PressBounce(onClick: () -> Unit, enabled: Boolean, content: @Composable (() -> Float) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.92f else 1f, spring(dampingRatio = 0.45f, stiffness = Spring.StiffnessMedium), label = "fxPress")
    Box(
        Modifier.clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
    ) { content { scale } }
}

private fun percentText(value: Int): String = "$value%"

/** Muffle as the cutoff it leaves: "Off", "6.3 kHz", "400 Hz". */
internal fun muffleText(value: Int): String {
    val hz = com.music.bitchord.playback.audio.FxFilterProcessor.cutoffFor(value / 100f)
    return if (hz >= 1000f) "${(hz / 100f).roundToInt() / 10f} kHz" else "${hz.roundToInt()} Hz"
}

/** 8D as one round's time: "12 s" at the slowest. */
internal fun circleText(value: Int): String {
    val rate = com.music.bitchord.playback.audio.FxFilterProcessor.panRateHz(value / 100f)
    return "${(1f / rate).roundToInt()} s"
}
