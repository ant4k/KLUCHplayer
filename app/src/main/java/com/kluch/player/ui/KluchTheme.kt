package com.kluch.player.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.kluch.player.data.KluchThemeId

data class KluchPalette(
    val bgTop: Color,
    val bgBottom: Color,
    val card: Color,
    val text: Color,
    val muted: Color,
    val accent: Color
)

fun paletteFor(theme: KluchThemeId): KluchPalette = when (theme) {
    KluchThemeId.CLASSIC -> KluchPalette(Color(0xFF101824), Color(0xFF080C12), Color(0xFF1A2230), Color(0xFFF5F7FB), Color(0xFF98A4B8), Color(0xFFF2C94C))
    KluchThemeId.NIGHT -> KluchPalette(Color(0xFF090E1C), Color(0xFF03050A), Color(0xFF131826), Color(0xFFF3F6FF), Color(0xFF9AA5BD), Color(0xFF9EC0FF))
    KluchThemeId.SUNSET -> KluchPalette(Color(0xFF382018), Color(0xFF180D09), Color(0xFF2E1B14), Color(0xFFFFF2E6), Color(0xFFCFA790), Color(0xFFF29A57))
    KluchThemeId.WINTER -> KluchPalette(Color(0xFF16293D), Color(0xFF0A141F), Color(0xFF1C3045), Color(0xFFF2F8FF), Color(0xFFA7C0D8), Color(0xFF8CC8FF))
}

@Composable
fun KluchBackdrop(theme: KluchThemeId, content: @Composable BoxScope.() -> Unit) {
    val palette = paletteFor(theme)
    Box(modifier = Modifier.fillMaxSize()) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawRect(Brush.verticalGradient(listOf(palette.bgTop, palette.bgBottom)))
        }
        content()
    }
}
