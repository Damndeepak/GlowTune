package com.music.bitchord.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LongState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

/** A gentle, clock-driven pulse; no per-word Animatable or remeasure. */
internal object ConversationMotion {
    const val PULSE_MS = 320L
    private const val MIN_INTERVAL_MS = 360L

    fun beats(lineStart: Long, wordStarts: List<Long>): LongArray {
        val beats = mutableListOf(lineStart)
        for (index in 3 until wordStarts.size step 3) {
            val time = wordStarts[index]
            if (time >= beats.last() + MIN_INTERVAL_MS) beats += time
        }
        return beats.toLongArray()
    }

    /** The pulse and its velocity settle at both ends, even with rapid lyrics. */
    fun pulse(beats: LongArray, position: Long): Float {
        val result = beats.binarySearch(position)
        val index = if (result >= 0) result else -result - 2
        if (index < 0) return 0f
        val elapsed = position - beats[index]
        if (elapsed !in 0L..PULSE_MS) return 0f
        val t = elapsed.toDouble() / PULSE_MS
        val wave = sin(PI * t)
        return (wave * wave).toFloat()
    }

    /** A small fraction of rows carry a decorative route, never actual location data. */
    fun mapVariant(index: Int): Int = when (index % 8) {
        3 -> 1
        7 -> 2
        else -> 0
    }
}

/** Edge-only bloom. Brushes are cached; no bitmap, blur, shader or background copy. */
@Composable
internal fun ConversationEdgeGlow(
    clock: LongState,
    moving: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(modifier.drawWithCache {
        val edge = 11.dp.toPx().coerceAtMost(size.width / 4f)
        val cyan = Color(0xFF24D8FA)
        val violet = Color(0xFF9D7BFF)
        // One compact glow per side; a soft radial fade follows the playhead.
        val radius = 90.dp.toPx().coerceAtMost(size.height / 2f)
        val left = Brush.radialGradient(
            listOf(cyan.copy(alpha = .82f), cyan.copy(alpha = .16f), Color.Transparent),
            center = Offset(0f, radius), radius = radius.coerceAtLeast(1f),
        )
        val right = Brush.radialGradient(
            listOf(violet.copy(alpha = .75f), violet.copy(alpha = .12f), Color.Transparent),
            center = Offset(radius, radius), radius = radius.coerceAtLeast(1f),
        )
        val height = size.height
        onDrawBehind {
            if (height <= 0f || edge <= 0f || radius <= 0f) return@onDrawBehind
            val progress = if (moving) (clock.longValue % 8000L) / 8000f else .25f
            val travel = ((1.0 - kotlin.math.cos(progress * PI * 2)) * .5).toFloat()
            val y = radius + (height - 2 * radius).coerceAtLeast(0f) * travel
            // Compress the cached circles into narrow elliptical highlights;
            // both axes fade to zero and the glow never washes out the middle.
            translate(top = y - radius) {
                scale(scaleX = edge / radius, scaleY = 1f, pivot = Offset.Zero) {
                    drawRect(left, size = Size(radius, radius * 2))
                }
            }
            translate(left = size.width - edge, top = height - y - radius) {
                scale(scaleX = edge / radius, scaleY = 1f, pivot = Offset.Zero) {
                    drawRect(right, size = Size(radius, radius * 2))
                }
            }
        }
    })
}

/** Two tiny, cached vector motifs echo the SpicyGlow map cards. Decorative only. */
@Composable
internal fun ConversationMapAccent(variant: Int, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxWidth().height(32.dp).drawWithCache {
            val w = size.width
            val h = size.height
            val route = Path().apply {
                moveTo(w * .08f, h * .68f)
                lineTo(w * .27f, h * .68f)
                lineTo(w * .45f, h * .31f)
                lineTo(w * .66f, h * .31f)
                lineTo(w * .84f, h * .60f)
            }
            val center = Offset(w * .66f, h * .47f)
            val tint = Color(0xFF6DDBF3)
            onDrawBehind {
                drawRect(Color(0xFF102C42))
                val grid = Color.White.copy(alpha = .10f)
                repeat(7) { i ->
                    val x = w * (i + 1) / 8f
                    drawLine(grid, Offset(x, 0f), Offset(x, h), strokeWidth = 1.dp.toPx())
                }
                repeat(2) { i ->
                    val y = h * (i + 1) / 3f
                    drawLine(grid, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx())
                }
                if (variant == 1) {
                    repeat(3) { i ->
                        drawCircle(tint.copy(alpha = .26f - i * .06f), 4.dp.toPx() + i * 4.dp.toPx(), center, style = Stroke(1.dp.toPx()))
                    }
                    drawCircle(tint, 3.dp.toPx(), center)
                } else {
                    drawPath(route, tint, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                    drawCircle(Color.White, 3.dp.toPx(), Offset(w * .84f, h * .60f))
                }
            }
        },
    )
}
