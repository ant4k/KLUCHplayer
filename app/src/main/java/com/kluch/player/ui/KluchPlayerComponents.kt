package com.kluch.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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

@OptIn(ExperimentalMaterial3Api::class)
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
    var pendingSeekMs by remember { mutableStateOf<Long?>(null) }

    val effectivePositionMs = pendingSeekMs?.let { target ->
        if (kotlin.math.abs(positionMs - target) < 2_500L) {
            pendingSeekMs = null
            positionMs
        } else {
            target
        }
    } ?: positionMs

    val targetFraction = (effectivePositionMs.coerceIn(0L, safeDuration).toFloat() / safeDuration.toFloat())
        .coerceIn(0f, 1f)

    val animatedFraction by animateFloatAsState(
        targetValue = if (isDragging) dragFraction else targetFraction,
        animationSpec = if (isDragging) snap() else tween(durationMillis = 350, easing = LinearEasing),
        label = "kluch_track_dot"
    )

    val interactionSource = remember { MutableInteractionSource() }

    Column(modifier = modifier.fillMaxWidth()) {
        Slider(
            value = if (isDragging) dragFraction else animatedFraction,
            onValueChange = { fraction ->
                isDragging = true
                dragFraction = fraction.coerceIn(0f, 1f)
            },
            onValueChangeFinished = {
                val targetMs = (dragFraction * safeDuration).toLong()
                pendingSeekMs = targetMs
                onSeekTo(targetMs)
                isDragging = false
            },
            interactionSource = interactionSource,
            track = { sliderState ->
                val activeFraction = sliderState.value.coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(18.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f))
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(activeFraction)
                            .height(2.5.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
            },
            thumb = {
                Box(
                    modifier = Modifier
                        .size(if (isDragging) 14.dp else 10.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
            }
        )

        val shownPosition = when {
            isDragging -> (dragFraction * safeDuration).toLong()
            else -> effectivePositionMs
        }

                Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = formatTrackTime(shownPosition),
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
