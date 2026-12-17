package com.music.bitchord.ui.player

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.unit.dp
import kotlin.math.max

/**
 * The seek bar as the playing track's own shape: [bars] peak amplitudes
 * across the whole track, the played part in [activeColor], the rest in
 * [inactiveColor]. Measured in the background and cached (see
 * WaveformExtractor on the Android side); a track with no measurement
 * keeps [ThinSlider], so this only ever draws over real evidence.
 *
 * The gesture loop is [ThinSlider]'s — one detector for taps and drags,
 * the same generous invisible touch target — and the position arrives as
 * [value] from the scrubber, which is the only place the playhead is read:
 * this bar never looks at the player itself.
 */
@Composable
fun WaveformSeekBar(
    value: Float,
    bars: FloatArray,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onValueChangeFinished: (() -> Unit)? = null,
    activeColor: Color = Color.White.copy(alpha = 0.92f),
    inactiveColor: Color = Color.White.copy(alpha = 0.26f),
    /**
     * Colour-dodges the bar into what is behind it, as the player's glyphs
     * are — see [vibrantChrome]. The colours are then the dodge's ink.
     */
    vibrant: Boolean = false,
    /** How much plain white the dodge is laid over — more of it reads whiter and less tinted. */
    vibrantFloor: Float = VIBRANT_CHROME_FLOOR,
) {
    var dragging by remember { mutableStateOf(false) }
    val height by animateDpAsState(
        targetValue = if (dragging) 40.dp else 32.dp,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "waveformHeight",
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            // The same touch target as the plain bar: the drawn shape plus 22dp.
            .height(height + 22.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    dragging = true
                    onValueChange((down.position.x / size.width).coerceIn(0f, 1f))

                    while (true) {
                        val event = awaitPointerEvent()
                        val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!pointer.pressed) {
                            pointer.consume()
                            break
                        }
                        if (pointer.positionChanged()) {
                            onValueChange((pointer.position.x / size.width).coerceIn(0f, 1f))
                            pointer.consume()
                        }
                    }

                    dragging = false
                    onValueChangeFinished?.invoke()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(height)
                .vibrantChrome(vibrant, vibrantFloor),
        ) {
            if (bars.isEmpty()) return@Canvas
            val played = value.coerceIn(0f, 1f)
            val barWidth = size.width / bars.size
            val stroke = max(barWidth * 0.55f, 1f)
            val middle = size.height / 2f
            val minHalf = 1.dp.toPx()
            for (index in bars.indices) {
                val x = (index + 0.5f) * barWidth
                val half = max(middle * bars[index].coerceIn(0f, 1f), minHalf)
                val color = if ((index + 0.5f) / bars.size <= played) activeColor else inactiveColor
                drawLine(
                    color = color,
                    start = Offset(x, middle - half),
                    end = Offset(x, middle + half),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}
