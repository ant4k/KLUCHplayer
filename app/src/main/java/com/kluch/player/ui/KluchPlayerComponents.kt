package com.kluch.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import java.util.Locale

enum class KluchRoute {
    Home,
    Search,
    Library,
    Settings
}

class KluchNavController(initial: KluchRoute = KluchRoute.Home) {
    val backStack = mutableStateListOf(initial)
    val currentRoute: KluchRoute
        get() = backStack.lastOrNull() ?: KluchRoute.Home

    var showQueueSheet by mutableStateOf(false)
    var showSleepSheet by mutableStateOf(false)
    var showFullPlayer by mutableStateOf(false)

    val hasBackTarget: Boolean
        get() = showQueueSheet || showSleepSheet || showFullPlayer || backStack.size > 1

    fun navigateTo(route: KluchRoute) {
        showQueueSheet = false
        showSleepSheet = false
        if (backStack.lastOrNull() != route) {
            backStack.add(route)
        }
    }

    fun handleBack(): Boolean = when {
        showQueueSheet -> {
            showQueueSheet = false
            true
        }
        showSleepSheet -> {
            showSleepSheet = false
            true
        }
        showFullPlayer -> {
            showFullPlayer = false
            true
        }
        backStack.size > 1 -> {
            backStack.removeAt(backStack.lastIndex)
            true
        }
        else -> false
    }
}

@Composable
fun rememberKluchNavController(): KluchNavController = remember { KluchNavController() }

@Composable
fun KluchBackHandler(nav: KluchNavController) {
    BackHandler(enabled = nav.hasBackTarget) {
        nav.handleBack()
    }
}

@Composable
fun KluchTrackSlider(
    positionMs: Long,
    durationMs: Long,
    onSeekTo: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val safeDuration = durationMs.coerceAtLeast(1L)
    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableStateOf(0f) }

    val targetFraction = (positionMs.coerceIn(0L, safeDuration).toFloat() / safeDuration.toFloat())
        .coerceIn(0f, 1f)

    val animatedFraction by animateFloatAsState(
        targetValue = if (isDragging) dragFraction else targetFraction,
        animationSpec = if (isDragging) snap() else tween(durationMillis = 300, easing = LinearEasing),
        label = "kluch_dot"
    )

    val fraction = if (isDragging) dragFraction else animatedFraction
    val activeColor = MaterialTheme.colorScheme.primary
    val trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)

    Column(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp)
                .pointerInput(safeDuration) {
                    detectTapGestures { offset ->
                        val f = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        dragFraction = f
                        onSeekTo((f * safeDuration).toLong())
                    }
                }
                .pointerInput(safeDuration) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            isDragging = true
                            dragFraction = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        },
                        onDragEnd = {
                            onSeekTo((dragFraction * safeDuration).toLong())
                            isDragging = false
                        },
                        onDragCancel = { isDragging = false },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            dragFraction = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        }
                    )
                },
            contentAlignment = Alignment.CenterStart
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val y = size.height / 2f
                val trackH = 2.5.dp.toPx()
                val activeW = size.width * fraction.coerceIn(0f, 1f)
                val dotRadius = if (isDragging) 7.dp.toPx() else 5.5.dp.toPx()

                drawLine(
                    color = trackColor,
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = trackH,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = activeColor,
                    start = Offset(0f, y),
                    end = Offset(activeW, y),
                    strokeWidth = trackH,
                    cap = StrokeCap.Round
                )
                drawCircle(
                    color = activeColor,
                    radius = dotRadius,
                    center = Offset(
                        x = activeW.coerceIn(dotRadius, (size.width - dotRadius).coerceAtLeast(dotRadius)),
                        y = y
                    )
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = formatTrackTime(if (isDragging) (dragFraction * safeDuration).toLong() else positionMs),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
            )
            Text(
                text = formatTrackTime(durationMs),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
            )
        }
    }
}

private fun formatTrackTime(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L)) / 1000L
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.getDefault(), "%d:%02d", mins, secs)
}
