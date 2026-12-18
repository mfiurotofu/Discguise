package com.music.bitchord.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.ParametricEqBand
import com.music.bitchord.data.settings.ParametricEqChannelTarget
import com.music.bitchord.data.settings.ParametricEqConfig
import com.music.bitchord.data.settings.ParametricEqFilterType
import com.music.bitchord.playback.equalizer.BiquadUtils
import com.music.bitchord.ui.components.GlassAlertDialog
import com.music.bitchord.ui.components.IosSwitch
import com.music.bitchord.ui.components.PillTextField
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import com.music.bitchord.ui.icons.SfIcons
import java.util.Locale
import java.util.UUID
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Tinque's parametric EQ, as a section of the equaliser screen.
 *
 * A separate stage from the tone pad and faders above it: those drive the
 * float chain's equaliser, this one is a bank of RBJ biquads in the sink
 * chain behind the convolution stage, with band lists of its own for the
 * left and right channels. Its switch, settings and presets are its own —
 * turning the graphic equaliser off does not touch it, and the other way
 * round.
 */
@Composable
fun ParametricEqSection() {
    val config by AppSettings.parametricEqConfig.collectAsStateWithLifecycle()
    val presets by AppSettings.parametricEqPresets.collectAsStateWithLifecycle()
    val haptics = rememberHaptics()
    var target by remember { mutableStateOf(ParametricEqChannelTarget.GLOBAL) }
    var showSaveDialog by remember { mutableStateOf(false) }
    var presetName by remember { mutableStateOf("") }

    SettingsGroup(
        header = stringResource(R.string.peq_title),
        footer = stringResource(R.string.peq_footer),
    ) {
        SettingsRow(
            icon = SfIcons.Tune,
            title = stringResource(R.string.peq_title),
            subtitle = stringResource(R.string.peq_subtitle),
            trailing = {
                IosSwitch(
                    checked = config.enabled,
                    onCheckedChange = {
                        haptics.play(if (it) Haptic.ToggleOn else Haptic.ToggleOff)
                        AppSettings.setParametricEqEnabled(it)
                    },
                )
            },
            onClick = {
                haptics.play(if (!config.enabled) Haptic.ToggleOn else Haptic.ToggleOff)
                AppSettings.setParametricEqEnabled(!config.enabled)
            },
        )
    }

    if (config.enabled) {
        SettingsGroup(header = stringResource(R.string.peq_response)) {
            PeqResponseCurve(config)
            Row(
                modifier = Modifier.padding(horizontal = GROUP_INSET, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LegendDot(MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.peq_left),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(16.dp))
                LegendDot(MaterialTheme.colorScheme.tertiary)
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.peq_right),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SettingsGroup(header = stringResource(R.string.peq_channels)) {
            SettingsRow(
                title = stringResource(R.string.peq_swap_channels),
                trailing = {
                    IosSwitch(
                        checked = config.swapChannels,
                        onCheckedChange = { AppSettings.setParametricEqSwap(it, config.swapBeforeEq) },
                    )
                },
                onClick = { AppSettings.setParametricEqSwap(!config.swapChannels, config.swapBeforeEq) },
            )
            if (config.swapChannels) {
                SegmentedControl(
                    options = listOf(
                        stringResource(R.string.peq_swap_before),
                        stringResource(R.string.peq_swap_after),
                    ),
                    selectedIndex = if (config.swapBeforeEq) 0 else 1,
                    onSelect = { AppSettings.setParametricEqSwap(true, it == 0) },
                    modifier = Modifier.padding(horizontal = GROUP_INSET, vertical = 8.dp),
                )
            }
            RowDivider()
            SliderRow(
                title = stringResource(R.string.peq_preamp_global),
                value = formatDb(config.totalPreampDb),
                sliderValue = config.totalPreampDb,
                onSliderValue = {
                    AppSettings.setParametricEqPreamps(
                        it - config.lrPreampDb,
                        config.leftGainDb,
                        config.rightGainDb,
                    )
                },
                valueRange = -30f..20f,
                steps = 0,
            )
            SliderRow(
                title = stringResource(R.string.peq_preamp_left),
                value = formatDb(config.leftGainDb),
                sliderValue = config.leftGainDb,
                onSliderValue = {
                    AppSettings.setParametricEqPreamps(config.globalPreampDb, it, config.rightGainDb)
                },
                valueRange = -30f..20f,
                steps = 0,
            )
            SliderRow(
                title = stringResource(R.string.peq_preamp_right),
                value = formatDb(config.rightGainDb),
                sliderValue = config.rightGainDb,
                onSliderValue = {
                    AppSettings.setParametricEqPreamps(config.globalPreampDb, config.leftGainDb, it)
                },
                valueRange = -30f..20f,
                steps = 0,
            )
        }

        val bands = when (target) {
            ParametricEqChannelTarget.GLOBAL -> config.globalBands
            ParametricEqChannelTarget.LEFT -> config.leftBands
            ParametricEqChannelTarget.RIGHT -> config.rightBands
        }
        SettingsGroup(header = stringResource(R.string.peq_filters)) {
            SegmentedControl(
                options = ParametricEqChannelTarget.entries.map { it.shortLabel },
                selectedIndex = ParametricEqChannelTarget.entries.indexOf(target),
                onSelect = { target = ParametricEqChannelTarget.entries[it] },
                modifier = Modifier.padding(horizontal = GROUP_INSET, vertical = 8.dp),
            )
            if (bands.isEmpty()) {
                SettingsRow(
                    title = stringResource(R.string.peq_no_bands),
                    enabled = false,
                )
            }
            bands.forEachIndexed { index, band ->
                RowDivider()
                PeqBandEditor(
                    index = index,
                    band = band,
                    onChange = { AppSettings.setParametricEqBand(target, index, it) },
                    onRemove = {
                        AppSettings.setParametricEqChannelBands(target, bands.filterIndexed { i, _ -> i != index })
                    },
                )
            }
            RowDivider()
            SettingsRow(
                icon = Icons.Rounded.Add,
                title = stringResource(R.string.peq_add_band),
                onClick = {
                    val fresh = ParametricEqBand.DEFAULT_BAND.copy(id = UUID.randomUUID().toString())
                    AppSettings.setParametricEqChannelBands(target, bands + fresh)
                },
            )
        }

        SettingsGroup(header = stringResource(R.string.peq_presets)) {
            if (presets.isEmpty()) {
                SettingsRow(
                    title = stringResource(R.string.peq_presets_empty),
                    enabled = false,
                )
            }
            presets.forEachIndexed { index, preset ->
                if (index > 0) RowDivider()
                val active = config.activePresetId == preset.id
                SettingsRow(
                    title = preset.name,
                    subtitle = stringResource(
                        R.string.peq_preset_counts,
                        preset.globalBands.size,
                        preset.leftBands.size,
                        preset.rightBands.size,
                    ) + if (active) " · " + stringResource(R.string.peq_active) else "",
                    onClick = { AppSettings.selectParametricEqPreset(preset.id) },
                    trailing = {
                        IconButton(onClick = { AppSettings.deleteParametricEqPreset(preset.id) }) {
                            Icon(
                                imageVector = Icons.Rounded.Delete,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                )
            }
            if (presets.isNotEmpty()) RowDivider()
            SettingsRow(
                title = stringResource(R.string.peq_save_preset),
                onClick = {
                    presetName = ""
                    showSaveDialog = true
                },
            )
            RowDivider()
            DestructiveRow(label = stringResource(R.string.peq_reset)) {
                AppSettings.resetParametricEq()
            }
        }
    }

    if (showSaveDialog) {
        GlassAlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text(stringResource(R.string.peq_save_preset)) },
            text = {
                PillTextField(
                    value = presetName,
                    onValueChange = { presetName = it },
                    placeholder = stringResource(R.string.peq_preset_name),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {}),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = presetName.isNotBlank(),
                    onClick = {
                        AppSettings.saveParametricEqPreset(presetName.trim())
                        showSaveDialog = false
                    },
                ) {
                    Text(stringResource(R.string.peq_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun LegendDot(color: Color) {
    Canvas(Modifier.size(10.dp)) {
        drawCircle(color = color, radius = size.minDimension / 2f)
    }
}

/** The two channels' total curves — shared bands and preamps included, as the processor runs them. */
@Composable
private fun PeqResponseCurve(config: ParametricEqConfig) {
    val response = remember(config) { BiquadUtils.computeChannelResponses(config, numPoints = 128) }
    val leftColor = MaterialTheme.colorScheme.primary
    val rightColor = MaterialTheme.colorScheme.tertiary
    val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f)
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = GROUP_INSET, vertical = 10.dp)
            .height(110.dp),
    ) {
        val maxDb = 24.0
        val midY = size.height / 2f
        val scaleY = (size.height / 2f) / maxDb.toFloat()
        drawLine(gridColor, Offset(0f, midY), Offset(size.width, midY), strokeWidth = 1f)
        fun curve(gains: DoubleArray): Path {
            val path = Path()
            gains.forEachIndexed { i, gain ->
                val x = if (gains.size > 1) size.width * i / (gains.size - 1) else 0f
                val y = midY - gain.coerceIn(-maxDb, maxDb).toFloat() * scaleY
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            return path
        }
        drawPath(curve(response.rightGainsDb), rightColor, style = Stroke(width = 2f))
        drawPath(curve(response.leftGainsDb), leftColor, style = Stroke(width = 2f))
    }
}

@Composable
private fun PeqBandEditor(
    index: Int,
    band: ParametricEqBand,
    onChange: (ParametricEqBand) -> Unit,
    onRemove: () -> Unit,
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = ROW_INSET, end = 8.dp, top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "#${index + 1} · ${band.filterType.displayLabel} · ${formatFrequency(band.frequencyHz)} · ${formatDb(band.gainDb)}",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f),
            )
            IosSwitch(
                checked = band.enabled,
                onCheckedChange = { onChange(band.copy(enabled = it)) },
            )
            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Rounded.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        SegmentedControl(
            options = ParametricEqFilterType.entries.map { it.displayLabel },
            selectedIndex = ParametricEqFilterType.entries.indexOf(band.filterType),
            onSelect = { onChange(band.copy(filterType = ParametricEqFilterType.entries[it])) },
            modifier = Modifier.padding(horizontal = GROUP_INSET, vertical = 6.dp),
        )
        SliderRow(
            title = stringResource(R.string.peq_band_frequency),
            value = formatFrequency(band.frequencyHz),
            sliderValue = logFraction(
                band.frequencyHz.toDouble(),
                ParametricEqBand.MIN_FREQUENCY_HZ.toDouble(),
                ParametricEqBand.MAX_FREQUENCY_HZ.toDouble(),
            ),
            onSliderValue = {
                val hz = logValue(
                    it.toDouble(),
                    ParametricEqBand.MIN_FREQUENCY_HZ.toDouble(),
                    ParametricEqBand.MAX_FREQUENCY_HZ.toDouble(),
                )
                onChange(band.copy(frequencyHz = hz.toFloat()))
            },
            valueRange = 0f..1f,
            steps = 0,
        )
        SliderRow(
            title = stringResource(R.string.peq_band_gain),
            value = formatDb(band.gainDb),
            sliderValue = band.gainDb,
            onSliderValue = { onChange(band.copy(gainDb = (it * 10f).roundToInt() / 10f)) },
            valueRange = ParametricEqBand.MIN_GAIN_DB..ParametricEqBand.MAX_GAIN_DB,
            steps = 0,
        )
        SliderRow(
            title = stringResource(R.string.peq_band_q),
            value = String.format(Locale.US, "%.2f", band.q),
            sliderValue = logFraction(
                band.q.toDouble(),
                ParametricEqBand.MIN_Q.toDouble(),
                ParametricEqBand.MAX_Q.toDouble(),
            ),
            onSliderValue = {
                val q = logValue(
                    it.toDouble(),
                    ParametricEqBand.MIN_Q.toDouble(),
                    ParametricEqBand.MAX_Q.toDouble(),
                )
                onChange(band.copy(q = q.toFloat()))
            },
            valueRange = 0f..1f,
            steps = 0,
        )
    }
}

private fun logFraction(value: Double, min: Double, max: Double): Float =
    ((ln(value) - ln(min)) / (ln(max) - ln(min))).toFloat().coerceIn(0f, 1f)

private fun logValue(fraction: Double, min: Double, max: Double): Double =
    exp(ln(min) + fraction.coerceIn(0.0, 1.0) * (ln(max) - ln(min)))

private fun formatDb(value: Float): String = when {
    value > 0f -> String.format(Locale.US, "+%.1f dB", value)
    value < 0f -> String.format(Locale.US, "%.1f dB", value)
    else -> "0.0 dB"
}

private fun formatFrequency(hz: Float): String = when {
    hz >= 1_000f -> {
        val khz = hz / 1_000f
        if (khz == khz.roundToInt().toFloat()) {
            String.format(Locale.US, "%d kHz", khz.roundToInt())
        } else {
            String.format(Locale.US, "%.2f kHz", khz)
        }
    }
    else -> String.format(Locale.US, "%d Hz", hz.roundToInt())
}
