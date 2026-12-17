package com.music.bitchord.ui.components

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.settings.AppSettings
import java.util.Locale
import kotlin.math.abs

/** The step the bar's own offset moves by, in milliseconds. */
private const val OFFSET_STEP_MS = 100

/**
 * Everything about how the floating lyrics bar looks, when its words come
 * and where it sits, in one sheet, with the bar itself drawn at the top as
 * the choices are made: size, background, the next line, the edge round the
 * letters, timing, and position. Ported from Griffin's floating-lyrics
 * window, minus its translation choices — Discguise's bar shows no
 * translation (see FloatingLyrics).
 */
@Composable
fun FloatingLyricsSheetContent() {
    val context = LocalContext.current
    val size by AppSettings.floatingLyricsSize.collectAsStateWithLifecycle()
    val opacity by AppSettings.floatingLyricsOpacity.collectAsStateWithLifecycle()
    val nextLine by AppSettings.floatingLyricsNextLine.collectAsStateWithLifecycle()
    val edge by AppSettings.floatingLyricsEdge.collectAsStateWithLifecycle()
    val offset by AppSettings.floatingLyricsOffsetMs.collectAsStateWithLifecycle()
    val playerOffset by AppSettings.lyricsOffsetMs.collectAsStateWithLifecycle()
    val pinned by AppSettings.floatingLyricsPinned.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        FloatingPreview(
            size = size,
            opacity = opacity,
            nextLine = nextLine,
            edge = edge,
            line = stringResource(R.string.floating_preview_line),
            next = stringResource(R.string.floating_preview_next),
        )
        Text(
            stringResource(R.string.floating_preview_footer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp),
        )

        SheetSectionHeader(stringResource(R.string.floating_lyrics_size))
        listOf(AppSettings.FLOATING_SMALL, AppSettings.FLOATING_MEDIUM, AppSettings.FLOATING_LARGE).forEach { value ->
            SheetChoiceRow(
                label = stringResource(
                    when (value) {
                        AppSettings.FLOATING_SMALL -> R.string.floating_lyrics_size_small
                        AppSettings.FLOATING_LARGE -> R.string.floating_lyrics_size_large
                        else -> R.string.floating_lyrics_size_medium
                    },
                ),
                checked = value == size,
            ) { AppSettings.setFloatingLyricsSize(value) }
        }

        SheetSectionHeader(stringResource(R.string.floating_lyrics_opacity))
        val opacities = listOf(40, 60, 85, 100)
        opacities.forEach { value ->
            SheetChoiceRow(
                label = "$value%",
                checked = value == (opacities.minByOrNull { o -> abs(o - opacity) } ?: 85),
            ) { AppSettings.setFloatingLyricsOpacity(value) }
        }
        Text(
            stringResource(R.string.floating_lyrics_opacity_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp),
        )

        SheetSwitchRow(
            label = stringResource(R.string.floating_next_line),
            detail = stringResource(R.string.floating_next_line_detail),
            checked = nextLine,
            onChange = AppSettings::setFloatingLyricsNextLine,
        )

        SheetSectionHeader(stringResource(R.string.floating_edge))
        listOf(AppSettings.FLOATING_EDGE_NONE, AppSettings.FLOATING_EDGE_SHADOW, AppSettings.FLOATING_EDGE_OUTLINE).forEach { value ->
            SheetChoiceRow(
                label = stringResource(
                    when (value) {
                        AppSettings.FLOATING_EDGE_SHADOW -> R.string.floating_edge_shadow
                        AppSettings.FLOATING_EDGE_OUTLINE -> R.string.floating_edge_outline
                        else -> R.string.floating_edge_none
                    },
                ),
                checked = value == edge,
            ) { AppSettings.setFloatingLyricsEdge(value) }
        }
        Text(
            stringResource(R.string.floating_edge_footer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp),
        )

        SheetSectionHeader(stringResource(R.string.floating_timing))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.floating_offset),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    stringResource(R.string.floating_offset_detail, formatSeconds(playerOffset)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(
                onClick = { AppSettings.setFloatingLyricsOffsetMs(offset - OFFSET_STEP_MS) },
                enabled = offset > -AppSettings.FLOATING_OFFSET_LIMIT_MS,
            ) { Icon(Icons.Rounded.Remove, null) }
            Text(
                formatSeconds(offset),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            IconButton(
                onClick = { AppSettings.setFloatingLyricsOffsetMs(offset + OFFSET_STEP_MS) },
                enabled = offset < AppSettings.FLOATING_OFFSET_LIMIT_MS,
            ) { Icon(Icons.Rounded.Add, null) }
        }

        SheetSectionHeader(stringResource(R.string.floating_position))
        SheetSwitchRow(
            label = stringResource(R.string.floating_pin),
            detail = stringResource(R.string.floating_pin_detail),
            checked = pinned,
            onChange = AppSettings::setFloatingLyricsPinned,
        )
        TextButton(
            onClick = {
                com.music.bitchord.lockscreen.FloatingLyrics.resetPosition(context)
                Toast.makeText(context, R.string.floating_reset_position_done, Toast.LENGTH_SHORT).show()
            },
            modifier = Modifier.padding(horizontal = 10.dp),
        ) {
            Text(stringResource(R.string.floating_reset_position))
        }
    }
}

@Composable
private fun SheetSectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 22.dp, end = 22.dp, top = 18.dp, bottom = 6.dp),
    )
}

@Composable
private fun SheetChoiceRow(label: String, checked: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f),
        )
        if (checked) {
            Icon(
                Icons.Rounded.Check, null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
private fun SheetSwitchRow(label: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onChange(!checked) }
            .padding(horizontal = 22.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                label,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IosSwitch(checked = checked, onCheckedChange = onChange)
    }
}

/** "+0.3s", "0.0s", "−0.5s". */
private fun formatSeconds(ms: Int): String {
    val seconds = String.format(Locale.US, "%.1f", abs(ms) / 1000.0)
    val sign = when {
        ms > 0 -> "+"
        ms < 0 -> "−"
        else -> ""
    }
    return sign + seconds + "s"
}

/**
 * The floating bar as it will look, drawn in Compose over a light and a dark
 * band so the edge setting can be judged against both: what the overlay
 * itself draws with Android views, at the same sizes and colours.
 */
@Composable
private fun FloatingPreview(
    size: String,
    opacity: Int,
    nextLine: Boolean,
    edge: String,
    line: String,
    next: String,
) {
    val scale = when (size) {
        AppSettings.FLOATING_SMALL -> 0.82f
        AppSettings.FLOATING_LARGE -> 1.25f
        else -> 1f
    }
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 22.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(10.dp))
            // Half light, half dark behind it, as the screens it floats over are.
            .background(
                Brush.horizontalGradient(
                    0f to Color(0xFFF2F2F7),
                    0.5f to Color(0xFFF2F2F7),
                    0.5f to Color(0xFF3A3A3C),
                    1f to Color(0xFF3A3A3C),
                ),
            )
            .padding(vertical = 22.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .widthIn(max = 320.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xFF121212).copy(alpha = opacity.coerceIn(10, 100) / 100f))
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            EdgedText(line, (16 * scale).sp, Color.White, FontWeight.Bold, edge, maxLines = 2)
            if (nextLine) EdgedText(next, (12 * scale).sp, Color.White.copy(alpha = 0.55f), FontWeight.Normal, edge, maxLines = 1)
        }
    }
}

/** Text with the bar's edge: a soft shadow, or the same words stroked in black underneath. */
@Composable
private fun EdgedText(text: String, size: TextUnit, color: Color, weight: FontWeight, edge: String, maxLines: Int) {
    val base = TextStyle(fontSize = size, fontWeight = weight, textAlign = TextAlign.Center)
    Box(contentAlignment = Alignment.Center) {
        if (edge == AppSettings.FLOATING_EDGE_OUTLINE) {
            Text(
                text = text,
                style = base.copy(drawStyle = Stroke(width = 5f)),
                color = Color.Black.copy(alpha = 0.9f),
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = text,
            style = if (edge == AppSettings.FLOATING_EDGE_SHADOW) {
                base.copy(shadow = Shadow(color = Color.Black.copy(alpha = 0.85f), offset = Offset(0f, 3f), blurRadius = 8f))
            } else {
                base
            },
            color = color,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** "Medium · 85% · Outline" — the detail row's subtitle in Settings. */
@Composable
fun FloatingSettingsSubtitle() {
    val size by AppSettings.floatingLyricsSize.collectAsStateWithLifecycle()
    val opacity by AppSettings.floatingLyricsOpacity.collectAsStateWithLifecycle()
    val edge by AppSettings.floatingLyricsEdge.collectAsStateWithLifecycle()
    val offset by AppSettings.floatingLyricsOffsetMs.collectAsStateWithLifecycle()
    val pinned by AppSettings.floatingLyricsPinned.collectAsStateWithLifecycle()
    val parts = listOfNotNull(
        stringResource(
            when (size) {
                AppSettings.FLOATING_SMALL -> R.string.floating_lyrics_size_small
                AppSettings.FLOATING_LARGE -> R.string.floating_lyrics_size_large
                else -> R.string.floating_lyrics_size_medium
            },
        ),
        "$opacity%",
        when (edge) {
            AppSettings.FLOATING_EDGE_SHADOW -> stringResource(R.string.floating_edge_shadow)
            AppSettings.FLOATING_EDGE_OUTLINE -> stringResource(R.string.floating_edge_outline)
            else -> null
        },
        formatSeconds(offset).takeIf { offset != 0 },
        stringResource(R.string.floating_pin).takeIf { pinned },
    )
    Text(
        text = parts.joinToString(" · "),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 3,
    )
}
