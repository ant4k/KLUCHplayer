package com.kluch.player.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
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
    KluchThemeId.CLASSIC -> KluchPalette(Color(0xFF101824), Color(0xFF080C12), Color(0xFF1A2230), Color(0xFFF5F7FB), Color(0xFF98A4B8), Color(0xFFF2C94C))
    KluchThemeId.NIGHT -> KluchPalette(Color(0xFF090E1C), Color(0xFF03050A), Color(0xFF131826), Color(0xFFF3F6FF), Color(0xFF9AA5BD), Color(0xFF9EC0FF))
    KluchThemeId.SUNSET -> KluchPalette(Color(0xFF382018), Color(0xFF180D09), Color(0xFF2E1B14), Color(0xFFFFF2E6), Color(0xFFCFA790), Color(0xFFF29A57))
    KluchThemeId.WINTER -> KluchPalette(Color(0xFF16293D), Color(0xFF0A141F), Color(0xFF1C3045), Color(0xFFF2F8FF), Color(0xFFA7C0D8), Color(0xFF8CC8FF))
}

@Composable
fun KluchBackdrop(
    theme: KluchThemeId,
    snowEnabled: Boolean = false,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = paletteFor(theme)
    val flakes = remember {
        List(42) {
            Flake(
                x = Random.nextFloat(),
                y = Random.nextFloat(),
                radius = Random.nextFloat() * 3.0f + 1.4f,
                speedYPerSec = Random.nextFloat() * 0.14f + 0.06f,
                driftXPerSec = (Random.nextFloat() - 0.5f) * 0.05f,
                alpha = Random.nextFloat() * 0.5f + 0.22f
            )
        }
    }
    val frameTick = remember { mutableLongStateOf(0L) }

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
        }
        if (snowEnabled) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { clip = true }
            ) {
                val _tick = frameTick.longValue
                flakes.forEach { f ->
                    drawCircle(
                        color = Color.White.copy(alpha = f.alpha),
                        radius = f.radius,
                        center = Offset(f.x * size.width, f.y * size.height)
                    )
                }
            }
        }
        content()
    }
}
