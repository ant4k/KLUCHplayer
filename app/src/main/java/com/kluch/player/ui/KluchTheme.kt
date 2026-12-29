package com.kluch.player.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.kluch.player.data.KluchThemeId
import kotlinx.coroutines.delay
import kotlin.math.sin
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

private data class WipedSpot(
    val xRatio: Float,
    val yRatio: Float,
    val radiusRatio: Float,
    val createdAtMs: Long
)

fun paletteFor(theme: KluchThemeId): KluchPalette = when (theme) {
    KluchThemeId.CLASSIC -> KluchPalette(
        bgTop = Color(0xFF23133D),
        bgBottom = Color(0xFF090612),
        card = Color(0xFF1D1330),
        text = Color(0xFFFFFFFF),
        muted = Color(0xFFD6CBEB),
        accent = Color(0xFFFFD166)
    )
    KluchThemeId.NIGHT -> KluchPalette(
        bgTop = Color(0xFF071E36),
        bgBottom = Color(0xFF02050B),
        card = Color(0xFF0C1A2B),
        text = Color(0xFFFFFFFF),
        muted = Color(0xFFB7D3EB),
        accent = Color(0xFF64DFDF)
    )
    KluchThemeId.SUNSET -> KluchPalette(
        bgTop = Color(0xFF5A182B),
        bgBottom = Color(0xFF14060B),
        card = Color(0xFF2D101B),
        text = Color(0xFFFFFFFF),
        muted = Color(0xFFF2C8D4),
        accent = Color(0xFFFF9E00)
    )
    KluchThemeId.WINTER -> KluchPalette(
        bgTop = Color(0xFF12355B),
        bgBottom = Color(0xFF050C17),
        card = Color(0xFF122742),
        text = Color(0xFFFFFFFF),
        muted = Color(0xFFC9E3F8),
        accent = Color(0xFF90E0EF)
    )
}

fun kluchCardBorder(palette: KluchPalette): BorderStroke =
    BorderStroke(1.dp, palette.accent.copy(alpha = 0.36f))

val KluchCardShape = RoundedCornerShape(20.dp)

@Composable
fun KluchBackdrop(
    theme: KluchThemeId,
    snowEnabled: Boolean = false,
    fogEnabled: Boolean = true,
    trackSwitchResetTrigger: Int = 0,
    likeFlashTrigger: Int = 0,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = paletteFor(theme)
    val flakes = remember {
        val rng = Random(2026)
        List(56) {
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
    val frameTick = remember { mutableLongStateOf(0L) }
    var driftLevel by remember { mutableFloatStateOf(0.10f) }
    var fogLevel by remember { mutableFloatStateOf(0.04f) }
    val wipedSpots = remember { mutableStateListOf<WipedSpot>() }

    LaunchedEffect(trackSwitchResetTrigger) {
        if (trackSwitchResetTrigger > 0) {
            driftLevel = (driftLevel * 0.55f).coerceAtLeast(0.04f)
        }
    }

    val likeFlash = remember { Animatable(0f) }
    LaunchedEffect(likeFlashTrigger) {
        if (likeFlashTrigger > 0) {
            likeFlash.snapTo(0.28f)
            likeFlash.animateTo(0f, animationSpec = tween(durationMillis = 520))
        }
    }

    LaunchedEffect(snowEnabled, fogEnabled) {
        while (true) {
            delay(2_500L)
            driftLevel = if (snowEnabled) {
                (driftLevel + 0.025f).coerceAtMost(0.90f)
            } else {
                (driftLevel - 0.07f).coerceAtLeast(0f)
            }
            fogLevel = if (fogEnabled) {
                (fogLevel + 0.025f).coerceAtMost(0.62f)
            } else {
                (fogLevel - 0.12f).coerceAtLeast(0f)
            }
            val now = System.currentTimeMillis()
            wipedSpots.removeAll { now - it.createdAtMs > 18_000L }
        }
    }

    LaunchedEffect(snowEnabled) {
        if (!snowEnabled) return@LaunchedEffect
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now ->
                if (lastNanos != 0L) {
                    val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    flakes.forEach { f ->
                        f.y += f.speedYPerSec * dt
                        f.x += f.driftXPerSec * dt
                        if (f.y > 1.05f) {
                            f.y = -0.05f
                            f.x = Random.nextFloat()
                        }
                        if (f.x < 0f) f.x = 1f
                        if (f.x > 1f) f.x = 0f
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

        if (snowEnabled || driftLevel > 0.01f) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { clip = true }
            ) {
                val tickSec = (frameTick.longValue / 1_000_000_000f)
                if (snowEnabled) {
                    flakes.forEach { f ->
                        drawCircle(
                            color = Color.White.copy(alpha = f.alpha),
                            radius = f.radius,
                            center = Offset(f.x * size.width, f.y * size.height)
                        )
                    }
                }
                if (driftLevel > 0.01f) {
                    val h = size.height
                    val w = size.width
                    val baseH = h * (0.035f + driftLevel * 0.12f)
                    val wave = sin(tickSec * 1.4f) * 0.08f
                    val path = Path().apply {
                        moveTo(0f, h)
                        lineTo(0f, h - baseH * 0.72f)
                        quadraticTo(
                            w * 0.25f,
                            h - baseH * (1.12f + wave),
                            w * 0.52f,
                            h - baseH * 0.78f
                        )
                        quadraticTo(
                            w * 0.78f,
                            h - baseH * (1.22f - wave),
                            w,
                            h - baseH * 0.68f
                        )
                        lineTo(w, h)
                        close()
                    }
                    drawPath(
                        path = path,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.48f),
                                Color.White.copy(alpha = 0.86f)
                            ),
                            startY = h - baseH * 1.25f,
                            endY = h
                        )
                    )
                }
            }
        }

        content()

        if (fogEnabled && fogLevel > 0.08f) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = 1f }
                    .pointerInput(fogEnabled) {
                        detectDragGestures { change, _ ->
                            change.consume()
                            val w = size.width.coerceAtLeast(1).toFloat()
                            val h = size.height.coerceAtLeast(1).toFloat()
                            wipedSpots.add(
                                WipedSpot(
                                    xRatio = (change.position.x / w).coerceIn(0f, 1f),
                                    yRatio = (change.position.y / h).coerceIn(0f, 1f),
                                    radiusRatio = 0.16f,
                                    createdAtMs = System.currentTimeMillis()
                                )
                            )
                            if (wipedSpots.size > 48) {
                                wipedSpots.removeAt(0)
                            }
                        }
                    }
            ) {
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color.Transparent,
                            Color.White.copy(alpha = fogLevel * 0.26f),
                            Color.White.copy(alpha = fogLevel * 0.62f)
                        ),
                        center = Offset(size.width * 0.5f, size.height * 0.45f),
                        radius = maxOf(size.width, size.height) * 0.72f
                    )
                )
                wipedSpots.forEach { spot ->
                    val cx = spot.xRatio * size.width
                    val cy = spot.yRatio * size.height
                    val r = size.width * spot.radiusRatio
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(Color.Black, Color.Transparent),
                            center = Offset(cx, cy),
                            radius = r
                        ),
                        radius = r,
                        center = Offset(cx, cy),
                        blendMode = BlendMode.DstOut
                    )
                }
            }
        }

        if (likeFlash.value > 0.01f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(palette.accent.copy(alpha = likeFlash.value * 0.30f))
            )
        }
    }
}
