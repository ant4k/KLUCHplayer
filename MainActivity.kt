package com.kluch.player

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kluch.player.data.KluchThemeId
import com.kluch.player.data.SearchTrackCandidate
import com.kluch.player.player.KluchViewModel
import com.kluch.player.player.SleepTimerMode
import com.kluch.player.ui.KluchBackdrop
import com.kluch.player.ui.KluchBackHandler
import com.kluch.player.ui.KluchNavController
import com.kluch.player.ui.KluchPalette
import com.kluch.player.ui.KluchRoute
import com.kluch.player.ui.KluchTrackSlider
import com.kluch.player.ui.paletteFor
import com.kluch.player.ui.rememberKluchNavController
import kotlinx.coroutines.delay

private val GENRES = listOf("Спокойное", "Поп", "Рок", "Рэп", "Электроника", "Ночь")

class MainActivity : ComponentActivity() {
    private val vm: KluchViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }
        setContent {
            val theme by vm.theme.collectAsState()
            val palette = paletteFor(theme)
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = palette.accent,
                    onPrimary = Color(0xFF141109),
                    background = palette.bgBottom,
                    onBackground = palette.text,
                    surface = palette.card,
                    onSurface = palette.text,
                    onSurfaceVariant = palette.muted
                )
            ) {
                KluchRoot(vm)
            }
        }
    }
}

private fun formatDuration(ms: Long): String {
    if (ms <= 0L) return "--:--"
    val totalSec = ms / 1000L
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return "%d:%02d".format(min, sec)
}

private fun sourceBadgeMeta(source: String, accent: Color): Pair<String, Color> = when (source.uppercase()) {
    "YT" -> "YouTube" to Color(0xFFFF6B6B)
    "SC" -> "SoundCloud" to Color(0xFFFF9F43)
    "CUSTOM" -> "Каталог" to Color(0xFF64DFDF)
    "OFFLINE" -> "Скачано" to Color(0xFF80ED99)
    "LOCAL" -> "Файл" to Color(0xFFB8C0FF)
    else -> source to accent
}

@Composable
private fun KluchRoot(vm: KluchViewModel) {
    val theme by vm.theme.collectAsState()
    val palette = paletteFor(theme)
    val snowEnabled by vm.snowEnabled.collectAsState()
    val currentTrack by vm.currentTrack.collectAsState()
    val notice by vm.playerNotice.collectAsState()
    val nav = rememberKluchNavController()
    var miniHidden by remember { mutableStateOf(false) }

    KluchBackHandler(nav = nav)

    LaunchedEffect(currentTrack?.internalId) {
        if (currentTrack != null) miniHidden = false
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2800L)
            vm.clearPlayerNotice()
        }
    }

    KluchBackdrop(theme = theme, snowEnabled = snowEnabled) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            AnimatedContent(
                targetState = nav.currentRoute,
                transitionSpec = {
                    (fadeIn(tween(240)) + slideInVertically(tween(260)) { it / 18 }) togetherWith
                        (fadeOut(tween(180)) + slideOutVertically(tween(180)) { -it / 24 })
                },
                label = "screen_transition"
            ) { currentRoute ->
                when (currentRoute) {
                    KluchRoute.Home -> HomeScreen(
                        vm = vm,
                        palette = palette,
                        onOpenSearch = { nav.navigateTo(KluchRoute.Search) },
                        onOpenWave = {
                            vm.startWave()
                            nav.showFullPlayer = true
                        },
                        onOpenOffline = { nav.navigateTo(KluchRoute.Library) },
                        onOpenSettings = { nav.navigateTo(KluchRoute.Settings) }
                    )
                    KluchRoute.Library -> OfflineScreen(
                        vm = vm,
                        palette = palette,
                        onBack = { nav.handleBack() }
                    )
                    KluchRoute.Search -> SearchScreen(
                        vm = vm,
                        palette = palette,
                        onBack = { nav.handleBack() }
                    )
                    KluchRoute.Settings -> SettingsScreen(
                        vm = vm,
                        palette = palette,
                        onBack = { nav.handleBack() }
                    )
                }
            }

            AnimatedVisibility(
                visible = nav.showFullPlayer,
                enter = fadeIn(tween(220)) + slideInVertically(tween(280)) { it },
                exit = fadeOut(tween(180)) + slideOutVertically(tween(220)) { it }
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(palette.bgTop, palette.bgBottom)
                            )
                        )
                        .pointerInput(Unit) {
                            detectTapGestures { /* блокируем прокликивание на нижний экран */ }
                        }
                ) {
                    WaveScreen(
                        vm = vm,
                        nav = nav,
                        palette = palette,
                        onBack = { nav.closePlayer() }
                    )
                }
            }

            AnimatedVisibility(
                visible = notice != null,
                enter = fadeIn(tween(180)) + slideInVertically(tween(220)) { -it },
                exit = fadeOut(tween(160)) + slideOutVertically(tween(160)) { -it },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp, start = 18.dp, end = 18.dp)
            ) {
                Surface(
                    color = palette.card.copy(alpha = 0.96f),
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.45f)),
                    shadowElevation = 12.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = palette.accent,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = notice.orEmpty(),
                            color = palette.text,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = !nav.showFullPlayer && currentTrack != null && !miniHidden,
                enter = fadeIn(tween(220)) + slideInVertically(tween(260)) { it },
                exit = fadeOut(tween(180)) + slideOutVertically(tween(200)) { it },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                MiniPlayerDock(
                    vm = vm,
                    palette = palette,
                    onOpenPlayer = { nav.showFullPlayer = true },
                    onDismiss = { miniHidden = true }
                )
            }
        }
    }
}

@Composable
private fun GlassCard(
    palette: KluchPalette,
    modifier: Modifier = Modifier,
    radius: Int = 22,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(radius.dp)
    Surface(
        color = palette.card.copy(alpha = 0.88f),
        shape = shape,
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
        modifier = modifier.then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
    ) {
        content()
    }
}

@Composable
private fun SourcePill(label: String, tint: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(tint.copy(alpha = 0.16f))
            .border(1.dp, tint.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(
            text = label,
            color = tint,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}

@Composable
private fun MiniPlayerDock(
    vm: KluchViewModel,
    palette: KluchPalette,
    onOpenPlayer: () -> Unit,
    onDismiss: () -> Unit
) {
    val track by vm.currentTrack.collectAsState()
    val playing by vm.isPlaying.collectAsState()
    val pos by vm.positionMs.collectAsState()
    val dur by vm.durationMs.collectAsState()
    val t = track ?: return
    var dragAccum by remember { mutableFloatStateOf(0f) }
    val (badgeLabel, badgeTint) = sourceBadgeMeta(t.source, palette.accent)

    Surface(
        color = palette.card.copy(alpha = 0.96f),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.28f)),
        shadowElevation = 16.dp,
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(t.internalId) {
                detectVerticalDragGestures(
                    onDragStart = { dragAccum = 0f },
                    onVerticalDrag = { _, dragAmount -> dragAccum += dragAmount },
                    onDragEnd = { if (dragAccum > 60f) onDismiss() }
                )
            }
            .clickable(onClick = onOpenPlayer)
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            Brush.linearGradient(
                                listOf(palette.accent.copy(alpha = 0.35f), palette.bgBottom.copy(alpha = 0.9f))
                            )
                        )
                        .border(1.dp, palette.accent.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                ) {
                    Icon(Icons.Rounded.Key, contentDescription = null, tint = palette.accent, modifier = Modifier.size(22.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            t.title,
                            color = palette.text,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        SourcePill(badgeLabel, badgeTint)
                    }
                    Text(
                        "${t.artist} · ${formatDuration(pos)} / ${formatDuration(if (dur > 0) dur else t.durationMs)}",
                        color = palette.text.copy(alpha = 0.78f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = { vm.togglePlayPause() }) {
                    Icon(
                        if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = "Пауза/Пуск",
                        tint = palette.accent,
                        modifier = Modifier.size(26.dp)
                    )
                }
                IconButton(onClick = { vm.nextTrack() }) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = "Следующий", tint = palette.text)
                }
            }
            val progress = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
            LinearProgressIndicator(
                progress = { progress },
                color = palette.accent,
                trackColor = Color.White.copy(alpha = 0.10f),
                strokeCap = StrokeCap.Round,
                modifier = Modifier.fillMaxWidth().height(3.dp)
            )
        }
    }
}

@Composable
private fun HomeScreen(
    vm: KluchViewModel,
    palette: KluchPalette,
    onOpenSearch: () -> Unit,
    onOpenWave: () -> Unit,
    onOpenOffline: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val selectedGenre by vm.selectedGenre.collectAsState()
    val isOnline by vm.isOnline.collectAsState()
    val waveReason by vm.waveReason.collectAsState()
    val presets by vm.wavePresets.collectAsState()
    val tracks by vm.allTracks.collectAsState()
    val offlineCount = remember(tracks) { tracks.count { (it.isDownloaded || it.source == "LOCAL") && !it.bannedForever } }

    val infinite = rememberInfiniteTransition(label = "wave_aura")
    val auraScale by infinite.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(tween(2400, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "aura_scale"
    )
    val auraAlpha by infinite.animateFloat(
        initialValue = 0.18f,
        targetValue = 0.42f,
        animationSpec = infiniteRepeatable(tween(2400, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "aura_alpha"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 14.dp)
            .padding(bottom = 86.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(palette.accent.copy(alpha = 0.16f))
                        .border(1.dp, palette.accent.copy(alpha = 0.4f), RoundedCornerShape(11.dp))
                ) {
                    Icon(Icons.Rounded.Key, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                }
                Column {
                    Text("KLUCH", color = palette.accent, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 1.5.sp)
                    Text(
                        if (isOnline) "YouTube · SoundCloud · M3U" else "Нет сети · офлайн-режим",
                        color = if (isOnline) palette.text.copy(alpha = 0.78f) else Color(0xFFFFB3B2),
                        fontSize = 10.sp
                    )
                }
            }
            GlassCard(palette = palette, radius = 999, onClick = onOpenSearch) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(Icons.Rounded.Search, contentDescription = "Поиск", tint = palette.accent, modifier = Modifier.size(18.dp))
                    Text("Поиск", color = palette.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        Spacer(Modifier.weight(1f))

        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(268.dp)) {
            Box(
                modifier = Modifier
                    .size(258.dp)
                    .scale(auraScale)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            listOf(palette.accent.copy(alpha = auraAlpha), Color.Transparent)
                        )
                    )
            )
            Box(
                modifier = Modifier
                    .size(226.dp)
                    .clip(CircleShape)
                    .border(1.5.dp, palette.accent.copy(alpha = 0.35f), CircleShape)
            )
            Surface(
                onClick = onOpenWave,
                shape = CircleShape,
                color = palette.accent,
                shadowElevation = 24.dp,
                modifier = Modifier.size(204.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.background(
                        Brush.radialGradient(listOf(Color(0xFFFFF0B8), palette.accent))
                    )
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Rounded.GraphicEq, contentDescription = null, tint = Color(0xFF141109), modifier = Modifier.size(28.dp))
                        Spacer(Modifier.height(4.dp))
                        Text("ВОЛНА", color = Color(0xFF141109), fontSize = 25.sp, fontWeight = FontWeight.Black, letterSpacing = 1.sp)
                        Text(
                            selectedGenre ?: "По вкусу",
                            color = Color(0xCC141109),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        Text(
            text = waveReason,
            color = palette.text.copy(alpha = 0.82f),
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        Spacer(Modifier.height(14.dp))
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(horizontal = 4.dp)
        ) {
            items(GENRES) { g ->
                val active = selectedGenre == g
                FilterChip(
                    selected = active,
                    onClick = { vm.toggleGenre(g) },
                    label = { Text(g, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal) },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = palette.card.copy(alpha = 0.82f),
                        labelColor = palette.text,
                        selectedContainerColor = palette.accent,
                        selectedLabelColor = Color(0xFF141109)
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = active,
                        borderColor = Color.White.copy(alpha = 0.14f),
                        selectedBorderColor = palette.accent
                    )
                )
            }
        }

        if (presets.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 4.dp)
            ) {
                items(presets) { preset ->
                    GlassCard(
                        palette = palette,
                        radius = 999,
                        onClick = {
                            vm.applyWavePreset(preset)
                            onOpenWave()
                        }
                    ) {
                        Text(
                            text = preset.title,
                            color = palette.text,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        Spacer(Modifier.weight(1f))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            GlassCard(palette = palette, radius = 18, modifier = Modifier.weight(1f), onClick = onOpenOffline) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, tint = palette.accent)
                    Column {
                        Text("Офлайн", color = palette.text, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Text("$offlineCount треков", color = palette.text.copy(alpha = 0.72f), fontSize = 11.sp)
                    }
                }
            }
            GlassCard(palette = palette, radius = 18, modifier = Modifier.weight(1f), onClick = onOpenSettings) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Rounded.Settings, contentDescription = null, tint = palette.accent)
                    Column {
                        Text("Настройки", color = palette.text, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Text("Темы и источники", color = palette.text.copy(alpha = 0.72f), fontSize = 11.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun WaveScreen(
    vm: KluchViewModel,
    nav: KluchNavController,
    palette: KluchPalette,
    onBack: () -> Unit
) {
    val track by vm.currentTrack.collectAsState()
    val playing by vm.isPlaying.collectAsState()
    val pos by vm.positionMs.collectAsState()
    val dur by vm.durationMs.collectAsState()
    val genre by vm.selectedGenre.collectAsState()
    val reason by vm.waveReason.collectAsState()
    val queue by vm.upcomingQueue.collectAsState()
    val timerMode by vm.sleepTimerMode.collectAsState()
    val timerLeft by vm.sleepTimerRemainingMs.collectAsState()

    val infinite = rememberInfiniteTransition(label = "disc_spin")
    val spinDeg by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(24000, easing = LinearEasing), RepeatMode.Restart),
        label = "spin_deg"
    )
    val artScale by animateFloatAsState(if (playing) 1f else 0.94f, tween(350), label = "art_scale")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onBack) { Text("Назад", color = palette.text.copy(alpha = 0.85f), fontWeight = FontWeight.SemiBold) }
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                Text("МОЯ ВОЛНА", color = palette.accent, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp, letterSpacing = 1.2.sp)
                Text(reason, color = palette.text.copy(alpha = 0.78f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row {
                IconButton(onClick = { vm.saveCurrentWavePreset() }) {
                    Icon(Icons.Rounded.BookmarkAdd, contentDescription = "Сохранить снимок", tint = palette.accent)
                }
                IconButton(onClick = { nav.showQueueSheet = !nav.showQueueSheet }) {
                    Icon(
                        Icons.Rounded.PlaylistPlay,
                        contentDescription = "Очередь",
                        tint = if (nav.showQueueSheet) palette.accent else palette.text
                    )
                }
            }
        }

        if (nav.showQueueSheet) {
            Text("Далее в очереди (${queue.size})", color = palette.accent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
            Spacer(Modifier.height(10.dp))
            LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(queue) { index, item ->
                    val (badge, tint) = sourceBadgeMeta(item.source, palette.accent)
                    GlassCard(
                        palette = palette,
                        radius = 16,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            vm.jumpToQueueIndex(index)
                            nav.showQueueSheet = false
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp).fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("${index + 1}. ${item.title}", color = palette.text, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(item.artist, color = palette.text.copy(alpha = 0.75f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Spacer(Modifier.width(8.dp))
                            SourcePill(badge, tint)
                        }
                    }
                }
            }
        } else {
            Spacer(Modifier.height(12.dp))
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(228.dp)
                    .graphicsLayer { scaleX = artScale; scaleY = artScale }
            ) {
                Box(
                    modifier = Modifier
                        .size(214.dp)
                        .clip(RoundedCornerShape(36.dp))
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    palette.accent.copy(alpha = 0.28f),
                                    palette.card.copy(alpha = 0.96f),
                                    palette.bgBottom
                                )
                            )
                        )
                        .border(1.5.dp, palette.accent.copy(alpha = 0.35f), RoundedCornerShape(36.dp))
                )
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(112.dp)
                        .rotate(if (playing) spinDeg else 0f)
                        .clip(CircleShape)
                        .background(palette.accent.copy(alpha = 0.14f))
                        .border(1.dp, palette.accent.copy(alpha = 0.5f), CircleShape)
                ) {
                    Icon(Icons.Rounded.Key, contentDescription = null, tint = palette.accent, modifier = Modifier.size(54.dp))
                }
            }

            Spacer(Modifier.height(16.dp))
            track?.let { t ->
                val (badge, tint) = sourceBadgeMeta(t.source, palette.accent)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SourcePill(badge, tint)
                    if (t.score > 0) {
                        Text("Рейтинг +${t.score}", color = palette.text.copy(alpha = 0.78f), fontSize = 11.sp)
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
            Text(
                track?.title ?: "Запускаю волну...",
                color = palette.text,
                fontSize = 23.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                track?.artist ?: "KLUCH",
                color = palette.text.copy(alpha = 0.80f),
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(Modifier.height(10.dp))
            val total = if (dur > 0) dur else (track?.durationMs ?: 0L)
            KluchTrackSlider(
                positionMs = pos,
                durationMs = total,
                onSeekTo = vm::seekTo
            )

            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { vm.prevTrack() }, modifier = Modifier.size(56.dp)) {
                    Icon(Icons.Rounded.SkipPrevious, contentDescription = "Назад", tint = palette.text, modifier = Modifier.size(40.dp))
                }
                Surface(
                    onClick = { vm.togglePlayPause() },
                    shape = CircleShape,
                    color = palette.accent,
                    shadowElevation = 18.dp,
                    modifier = Modifier.size(78.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = "Пауза/Пуск",
                            tint = Color(0xFF141109),
                            modifier = Modifier.size(38.dp)
                        )
                    }
                }
                IconButton(onClick = { vm.nextTrack() }, modifier = Modifier.size(56.dp)) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = "Следующий", tint = palette.text, modifier = Modifier.size(40.dp))
                }
            }

            Spacer(Modifier.height(10.dp))
            GlassCard(palette = palette, radius = 18, modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { track?.let(vm::downloadTrack) }) {
                        Icon(
                            if (track?.isDownloaded == true) Icons.Rounded.Check else Icons.Rounded.Download,
                            contentDescription = null,
                            tint = palette.accent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(if (track?.isDownloaded == true) "Скачано" else "Скачать", color = palette.text, fontSize = 13.sp)
                    }
                    TextButton(onClick = { vm.hideCurrentForever() }) {
                        Icon(Icons.Rounded.VisibilityOff, contentDescription = null, tint = palette.text.copy(alpha = 0.8f), modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Скрыть", color = palette.text.copy(alpha = 0.85f), fontSize = 13.sp)
                    }
                    IconButton(onClick = { vm.toggleLike() }) {
                        Icon(
                            if (track?.liked == true) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            contentDescription = "Лайк",
                            tint = if (track?.liked == true) Color(0xFFFF6B6B) else palette.accent
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.clickable { nav.showSleepSheet = !nav.showSleepSheet }
            ) {
                Icon(Icons.Rounded.Bedtime, contentDescription = null, tint = palette.accent, modifier = Modifier.size(15.dp))
                Text(
                    if (timerMode == SleepTimerMode.OFF) "Таймер сна"
                    else if (timerMode == SleepTimerMode.END_OF_TRACK) "Сон: в конце трека"
                    else "Сон: ${formatDuration(timerLeft)}",
                    color = palette.text.copy(alpha = 0.88f),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            if (nav.showSleepSheet) {
                Spacer(Modifier.height(4.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(SleepTimerMode.entries) { mode ->
                        FilterChip(
                            selected = timerMode == mode,
                            onClick = { vm.setSleepTimer(mode) },
                            label = { Text(mode.label, fontSize = 11.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = palette.card.copy(alpha = 0.86f),
                                labelColor = palette.text,
                                selectedContainerColor = palette.accent,
                                selectedLabelColor = Color(0xFF141109)
                            )
                        )
                    }
                }
            }

            Spacer(Modifier.weight(1f))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(GENRES) { g ->
                    FilterChip(
                        selected = genre == g,
                        onClick = {
                            vm.toggleGenre(g)
                            vm.startWave()
                        },
                        label = { Text(g) },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = palette.card.copy(alpha = 0.86f),
                            labelColor = palette.text,
                            selectedContainerColor = palette.accent,
                            selectedLabelColor = Color(0xFF141109)
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun OfflineScreen(vm: KluchViewModel, palette: KluchPalette, onBack: () -> Unit) {
    val tracks by vm.allTracks.collectAsState()
    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.scanFolder(uri)
    }
    val offlineList = tracks.filter { (it.isDownloaded || it.source == "LOCAL") && !it.bannedForever }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp).padding(bottom = 86.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Назад", color = palette.text.copy(alpha = 0.82f)) }
            Text("Офлайн-библиотека", color = palette.text, fontWeight = FontWeight.ExtraBold, fontSize = 17.sp)
            TextButton(onClick = { folderLauncher.launch(null) }) { Text("Папка", color = palette.accent, fontWeight = FontWeight.Bold) }
        }
        Spacer(Modifier.height(10.dp))
        if (offlineList.isEmpty()) {
            GlassCard(palette = palette, radius = 20, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Rounded.CloudOff, contentDescription = null, tint = palette.text.copy(alpha = 0.7f), modifier = Modifier.size(36.dp))
                    Spacer(Modifier.height(8.dp))
                    Text("Пока пусто", color = palette.text, fontWeight = FontWeight.Bold)
                    Text("Нажми «Папка», чтобы добавить локальные треки, или скачай их из поиска.", color = palette.text.copy(alpha = 0.75f), fontSize = 12.sp, textAlign = TextAlign.Center)
                }
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(offlineList) { t ->
                    val (badge, tint) = sourceBadgeMeta(if (t.isDownloaded) "OFFLINE" else "LOCAL", palette.accent)
                    GlassCard(palette = palette, radius = 16, modifier = Modifier.fillMaxWidth(), onClick = { vm.playOfflineTrack(t, offlineList) }) {
                        Row(modifier = Modifier.padding(14.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(t.title, color = palette.text, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${t.artist} · ${formatDuration(t.durationMs)}", color = palette.text.copy(alpha = 0.75f), fontSize = 12.sp, maxLines = 1)
                            }
                            SourcePill(badge, tint)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchScreen(vm: KluchViewModel, palette: KluchPalette, onBack: () -> Unit) {
    val results by vm.searchResults.collectAsState()
    val searching by vm.isSearching.collectAsState()
    val status by vm.sourceStatus.collectAsState()
    val localTracks by vm.allTracks.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    var tab by rememberSaveable { mutableStateOf("Треки") }

    LaunchedEffect(Unit) { vm.searchQuery(query) }
    val offlineMatches = localTracks.filter {
        (it.isDownloaded || it.source == "LOCAL") && !it.bannedForever &&
            (query.isBlank() || it.title.contains(query, true) || it.artist.contains(query, true))
    }

    Column(modifier = Modifier.fillMaxSize().imePadding().padding(horizontal = 20.dp, vertical = 12.dp).padding(bottom = 86.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Назад", color = palette.text.copy(alpha = 0.82f)) }
            Text("Поиск", color = palette.text, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
        }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it; vm.searchQuery(it) },
            placeholder = { Text("Песня, артист или ремикс...") },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, tint = palette.accent) },
            shape = RoundedCornerShape(18.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = palette.accent,
                unfocusedBorderColor = Color.White.copy(alpha = 0.14f),
                focusedTextColor = palette.text,
                unfocusedTextColor = palette.text
            ),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            status.activeSources.forEach { src ->
                val (label, tint) = sourceBadgeMeta(src, palette.accent)
                SourcePill(label, tint)
            }
            if (status.lastError.isNotBlank()) {
                Text(status.lastError, color = Color(0xFFFFB3B2), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Треки", "Офлайн").forEach { item ->
                FilterChip(
                    selected = tab == item,
                    onClick = { tab = item },
                    label = { Text(item) },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = palette.card.copy(alpha = 0.86f),
                        labelColor = palette.text,
                        selectedContainerColor = palette.accent,
                        selectedLabelColor = Color(0xFF141109)
                    )
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        if (searching && tab != "Офлайн") {
            LinearProgressIndicator(color = palette.accent, trackColor = Color.Transparent, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
        }
        if (tab == "Офлайн") {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(offlineMatches) { t ->
                    GlassCard(palette = palette, radius = 16, modifier = Modifier.fillMaxWidth(), onClick = { vm.playOfflineTrack(t, offlineMatches) }) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(t.title, color = palette.text, fontWeight = FontWeight.Bold)
                            Text(t.artist, color = palette.text.copy(alpha = 0.75f), fontSize = 12.sp)
                        }
                    }
                }
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(results) { item: SearchTrackCandidate ->
                    val (badge, tint) = sourceBadgeMeta(item.source, palette.accent)
                    GlassCard(palette = palette, radius = 16, modifier = Modifier.fillMaxWidth(), onClick = { vm.playSearchCandidate(item, results) }) {
                        Row(
                            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp).fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.title, color = palette.text, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Spacer(Modifier.height(3.dp))
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    SourcePill(badge, tint)
                                    Text("${item.artist} · ${formatDuration(item.durationMs)}", color = palette.text.copy(alpha = 0.75f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            IconButton(onClick = { vm.enqueueNextCandidate(item) }) {
                                Icon(Icons.Rounded.PlaylistPlay, contentDescription = "Играть дальше", tint = palette.text)
                            }
                            if (!item.isLocalOrDownloaded) {
                                IconButton(onClick = { vm.downloadCandidate(item) }) {
                                    Icon(Icons.Rounded.Download, contentDescription = "Скачать", tint = palette.accent)
                                }
                            } else {
                                Icon(Icons.Rounded.Check, contentDescription = null, tint = palette.accent, modifier = Modifier.padding(horizontal = 12.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsScreen(vm: KluchViewModel, palette: KluchPalette, onBack: () -> Unit) {
    val theme by vm.theme.collectAsState()
    val snow by vm.snowEnabled.collectAsState()
    val nightCalm by vm.nightCalmMode.collectAsState()
    val soundcloudOn by vm.soundcloudEnabled.collectAsState()
    var skipUnder60 by remember { mutableStateOf(vm.prefs.skipUnder60Sec) }
    var mobileGb by remember { mutableStateOf(vm.prefs.mobileBufferGb.toString()) }
    var wifiGb by remember { mutableStateOf(vm.prefs.wifiBufferGb.toString()) }
    var feedUrl by remember { mutableStateOf(vm.prefs.customFeedUrl) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .padding(bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Назад", color = palette.text.copy(alpha = 0.82f)) }
            Text("Настройки", color = palette.text, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
        }

        GlassCard(palette = palette, radius = 20, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Оформление", color = palette.accent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(KluchThemeId.entries) { item ->
                        FilterChip(
                            selected = theme == item,
                            onClick = { vm.selectTheme(item) },
                            label = { Text(item.title) },
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = palette.card.copy(alpha = 0.86f),
                                labelColor = palette.text,
                                selectedContainerColor = palette.accent,
                                selectedLabelColor = Color(0xFF141109)
                            )
                        )
                    }
                }
                SwitchRow("Снег на фоне", snow, palette) { vm.toggleSnow(it) }
                SwitchRow("Ночной спокойный режим (23:00–06:00)", nightCalm, palette) { vm.toggleNightCalmMode(it) }
            }
        }

        GlassCard(palette = palette, radius = 20, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Источники и эфир", color = palette.accent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                SwitchRow("SoundCloud (через yt-dlp)", soundcloudOn, palette) { vm.toggleSoundCloud(it) }
                SwitchRow("Пропускать короче 60 сек", skipUnder60, palette) {
                    skipUnder60 = it
                    vm.prefs.skipUnder60Sec = it
                }
                OutlinedTextField(
                    value = feedUrl,
                    onValueChange = { feedUrl = it; vm.prefs.customFeedUrl = it },
                    label = { Text("Свой JSON/M3U каталог (Raw-ссылка)") },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        GlassCard(palette = palette, radius = 20, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Кэш и библиотека", color = palette.accent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = mobileGb,
                        onValueChange = { mobileGb = it; it.toIntOrNull()?.let { n -> vm.prefs.mobileBufferGb = n } },
                        label = { Text("Моб. (ГБ)") },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = wifiGb,
                        onValueChange = { wifiGb = it; it.toIntOrNull()?.let { n -> vm.prefs.wifiBufferGb = n } },
                        label = { Text("Wi-Fi (ГБ)") },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    )
                }
                Button(
                    onClick = { vm.restoreHiddenTracks() },
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent.copy(alpha = 0.18f), contentColor = palette.accent),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Вернуть скрытые треки", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(title: String, checked: Boolean, palette: KluchPalette, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = palette.text, fontSize = 14.sp, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF141109),
                checkedTrackColor = palette.accent
            )
        )
    }
}
