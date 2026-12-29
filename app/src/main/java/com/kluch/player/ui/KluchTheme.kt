package com.kluch.player.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.kluch.player.data.KluchThemeId
import kotlin.random.Random

data class KluchPalette(
    val bgTop: Color,
    val bgBottom: Color,
    val card: Color,
    val text: Color,
    val muted: Color,
    val accent: Color
)

private class Flake(
    var x: Float,
    var y: Float,
    val radius: Float,
    val speedYPerSec: Float,
    val driftXPerSec: Float,
    val alpha: Float
)

fun paletteFor(theme: KluchThemeId): KluchPalette = when (theme) {
    KluchThemeId.CLASSIC -> KluchPalette(
        Color(0xFF23133D),
        Color(0xFF090612),
        Color(0xFF1D1330),
        Color(0xFFFFFFFF),
        Color(0xFFD6CBEB),
        Color(0xFFFFD166)
    )
    KluchThemeId.NIGHT -> KluchPalette(
        Color(0xFF071E36),
        Color(0xFF02050B),
        Color(0xFF0C1A2B),
        Color(0xFFFFFFFF),
        Color(0xFFB7D3EB),
        Color(0xFF64DFDF)
    )
    KluchThemeId.SUNSET -> KluchPalette(
        Color(0xFF5A182B),
        Color(0xFF14060B),
        Color(0xFF2D101B),
        Color(0xFFFFFFFF),
        Color(0xFFF2C8D4),
        Color(0xFFFF9E00)
    )
    KluchThemeId.WINTER -> KluchPalette(
        Color(0xFF12355B),
        Color(0xFF050C17),
        Color(0xFF122742),
        Color(0xFFFFFFFF),
        Color(0xFFC9E3F8),
        Color(0xFF90E0EF)
    )
}

fun kluchCardBorder(palette: KluchPalette): BorderStroke =
    BorderStroke(1.dp, palette.accent.copy(alpha = 0.36f))

val KluchCardShape = RoundedCornerShape(20.dp)

@Composable
fun KluchBackdrop(
    theme: KluchThemeId,
    snowEnabled: Boolean = false,
    driftIntensity: Float = 1f,
    trackSwitchResetTrigger: Int = 0,
    likeFlashTrigger: Int = 0,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = paletteFor(theme)
    val flakes = remember {
        val rng = Random(2026)
        List(64) {
            Flake(
                x = rng.nextFloat(),
                y = rng.nextFloat(),
                radius = rng.nextFloat() * 3.1f + 1.4f,
                speedYPerSec = rng.nextFloat() * 0.16f + 0.06f,
                driftXPerSec = (rng.nextFloat() - 0.5f) * 0.07f,
                alpha = rng.nextFloat() * 0.55f + 0.25f
            )
        }
    }
    val bins = 64
    val driftProfile = remember { FloatArray(bins) { 0.015f } }
    val smoothProfile = remember { FloatArray(bins) { 0.015f } }
    val frameTick = remember { mutableLongStateOf(0L) }

    LaunchedEffect(trackSwitchResetTrigger) {
        if (trackSwitchResetTrigger > 0) {
            for (i in 0 until bins) {
                driftProfile[i] = (driftProfile[i] * 0.45f).coerceAtLeast(0.01f)
            }
            frameTick.longValue = System.nanoTime()
        }
    }

    val likeFlash = remember { Animatable(0f) }
    LaunchedEffect(likeFlashTrigger) {
        if (likeFlashTrigger > 0) {
            likeFlash.snapTo(0.28f)
            likeFlash.animateTo(0f, animationSpec = tween(durationMillis = 520))
        }
    }

    LaunchedEffect(snowEnabled, driftIntensity) {
        val clampedIntensity = driftIntensity.coerceIn(0f, 1f)
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now ->
                if (lastNanos != 0L) {
                    val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    if (snowEnabled) {
                        flakes.forEach { f ->
                            f.y += f.speedYPerSec * dt
                            f.x += f.driftXPerSec * dt
                            if (f.x < 0f) f.x = 1f
                            if (f.x > 1f) f.x = 0f

                            val idx = (f.x * bins).toInt().coerceIn(0, bins - 1)
                            val surfaceY = 1f - (driftProfile[idx] * clampedIntensity).coerceIn(0f, 0.28f)
                            if (f.y >= surfaceY) {
                                val deposit = (f.radius * 0.0022f).coerceAtLeast(0.0025f)
                                driftProfile[idx] = (driftProfile[idx] + deposit).coerceAtMost(0.28f)
                                val left = (idx - 1).coerceAtLeast(0)
                                val right = (idx + 1).coerceAtMost(bins - 1)
                                driftProfile[left] = (driftProfile[left] + deposit * 0.45f).coerceAtMost(0.28f)
                                driftProfile[right] = (driftProfile[right] + deposit * 0.45f).coerceAtMost(0.28f)
                                f.y = -0.05f
                                f.x = Random.nextFloat()
                            }
                        }
                    }

                    val blend = (dt * 4.5f).coerceIn(0f, 1f)
                    for (i in 0 until bins) {
                        val prev = driftProfile[(i - 1).coerceAtLeast(0)]
                        val curr = driftProfile[i]
                        val next = driftProfile[(i + 1).coerceAtMost(bins - 1)]
                        val avg = (prev * 0.25f + curr * 0.5f + next * 0.25f) * clampedIntensity
                        smoothProfile[i] += (avg - smoothProfile[i]) * blend
                    }
                    frameTick.longValue = now
                }
                lastNanos = now
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawRect(Brush.verticalGradient(listOf(palette.bgTop, palette.bgBottom)))
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(palette.accent.copy(alpha = 0.18f), Color.Transparent),
                    center = Offset(size.width * 0.85f, size.height * 0.16f),
                    radius = size.width * 0.72f
                )
            )
        }

        if (snowEnabled || driftIntensity > 0.001f) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { clip = true }
            ) {
                val _tick = frameTick.longValue
                val w = size.width
                val h = size.height

                if (snowEnabled) {
                    flakes.forEach { f ->
                        drawCircle(
                            color = Color.White.copy(alpha = f.alpha),
                            radius = f.radius,
                            center = Offset(f.x * w, f.y * h)
                        )
                    }
                }

                val maxH = smoothProfile.maxOrNull() ?: 0f
                if (maxH > 0.001f && driftIntensity > 0.001f) {
                    val path = Path().apply {
                        moveTo(0f, h)
                        for (i in 0 until bins) {
                            val x = (i.toFloat() / (bins - 1).coerceAtLeast(1)) * w
                            val y = h - smoothProfile[i] * h
                            if (i == 0) {
                                lineTo(x, y)
                            } else {
                                val prevX = ((i - 1).toFloat() / (bins - 1).coerceAtLeast(1)) * w
                                val prevY = h - smoothProfile[i - 1] * h
                                val midX = (prevX + x) * 0.5f
                                val midY = (prevY + y) * 0.5f
                                quadraticTo(prevX, prevY, midX, midY)
                            }
                        }
                        lineTo(w, h - smoothProfile[bins - 1] * h)
                        lineTo(w, h)
                        close()
                    }
                    drawPath(
                        path = path,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.55f),
                                Color.White.copy(alpha = 0.92f)
                            ),
                            startY = h - maxH * h,
                            endY = h
                        )
                    )
                }
            }
        }

        content()

        if (likeFlash.value > 0.01f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(palette.accent.copy(alpha = likeFlash.value * 0.30f))
            )
        }
    }
}
