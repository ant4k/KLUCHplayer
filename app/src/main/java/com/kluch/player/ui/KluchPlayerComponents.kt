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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.delay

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

    fun closePlayer() {
        showQueueSheet = false
        showSleepSheet = false
        showFullPlayer = false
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

    companion object {
        /** Keeps the open screen across rotation and process restarts. */
        val Saver = listSaver<KluchNavController, String>(
            save = { nav -> listOf(nav.showFullPlayer.toString()) + nav.backStack.map { it.name } },
            restore = { saved ->
                KluchNavController().apply {
                    showFullPlayer = saved.first().toBoolean()
                    backStack.clear()
                    backStack.addAll(saved.drop(1).map { KluchRoute.valueOf(it) })
                }
            }
        )
    }
}

@Composable
fun rememberKluchNavController(): KluchNavController =
    rememberSaveable(saver = KluchNavController.Saver) { KluchNavController() }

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
    modifier: Modifier = Modifier,
    timeColor: Color = Color.White
) {
    val safeDuration = durationMs.coerceAtLeast(1L)
    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableStateOf(0f) }
    var pendingSeekMs by remember { mutableStateOf<Long?>(null) }
    // The gesture blocks live long, so they read the latest values through these.
    val latestDuration by rememberUpdatedState(durationMs)
    val latestSeek by rememberUpdatedState(onSeekTo)

    // Never let an unconfirmed seek freeze the slider (new track, failed seek).
    LaunchedEffect(durationMs) { pendingSeekMs = null }
    LaunchedEffect(pendingSeekMs) {
        if (pendingSeekMs != null) {
            delay(2_000L)
            pendingSeekMs = null
        }
    }

    LaunchedEffect(positionMs) {
        val pending = pendingSeekMs
        if (pending != null && kotlin.math.abs(positionMs - pending) < 2_500L) {
            pendingSeekMs = null
        }
    }

    val effectivePos = if (isDragging) {
        (dragFraction * safeDuration).toLong()
    } else {
        pendingSeekMs ?: positionMs
    }

    val targetFraction = (effectivePos.coerceIn(0L, safeDuration).toFloat() / safeDuration.toFloat())
        .coerceIn(0f, 1f)

    val animatedFraction by animateFloatAsState(
        targetValue = if (isDragging) dragFraction else targetFraction,
        animationSpec = if (isDragging || pendingSeekMs != null) {
            snap()
        } else {
            tween(durationMillis = 240, easing = LinearEasing)
        },
        label = "kluch_dot"
    )

    val fraction = if (isDragging) dragFraction else animatedFraction
    val activeColor = MaterialTheme.colorScheme.primary
    val trackColor = Color.White.copy(alpha = 0.28f)

    Column(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        if (latestDuration <= 0L) return@detectTapGestures
                        val f = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val targetMs = (f * latestDuration).toLong()
                        dragFraction = f
                        pendingSeekMs = targetMs
                        latestSeek(targetMs)
                    }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            isDragging = true
                            dragFraction = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        },
                        onDragEnd = {
                            if (latestDuration > 0L) {
                                val targetMs = (dragFraction * latestDuration).toLong()
                                pendingSeekMs = targetMs
                                latestSeek(targetMs)
                            }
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
                val trackH = 3.dp.toPx()
                val activeW = size.width * fraction.coerceIn(0f, 1f)
                val dotRadius = if (isDragging) 8.dp.toPx() else 6.dp.toPx()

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
                    color = Color.White,
                    radius = dotRadius + 1.5.dp.toPx(),
                    center = Offset(
                        x = activeW.coerceIn(dotRadius, (size.width - dotRadius).coerceAtLeast(dotRadius)),
                        y = y
                    )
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
                text = formatTrackTime(effectivePos),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = timeColor
            )
            Text(
                text = formatTrackTime(durationMs),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = timeColor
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
