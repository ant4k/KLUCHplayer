package com.kluch.player

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kluch.player.data.KluchThemeId
import com.kluch.player.player.KluchViewModel
import com.kluch.player.player.SleepTimerMode
import com.kluch.player.ui.KluchBackdrop
import com.kluch.player.ui.paletteFor

enum class Screen { HOME, WAVE, OFFLINE, SEARCH, SETTINGS }

private val GENRES = listOf("Спокойное", "Поп", "Рок", "Рэп", "Электроника", "Ночь")

class MainActivity : ComponentActivity() {
    private val vm: KluchViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }
        setContent { KluchRoot(vm) }
    }
}

private fun formatDuration(ms: Long): String {
    if (ms <= 0L) return "--:--"
    val totalSec = ms / 1000L
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return "%d:%02d".format(min, sec)
}

@Composable
private fun KluchRoot(vm: KluchViewModel) {
    val theme by vm.theme.collectAsState()
    val snowEnabled by vm.snowEnabled.collectAsState()
    val currentTrack by vm.currentTrack.collectAsState()
    val notice by vm.playerNotice.collectAsState()
    var screen by remember { mutableStateOf(Screen.HOME) }
    var miniHidden by remember { mutableStateOf(false) }

    LaunchedEffect(currentTrack?.internalId) {
        if (currentTrack != null) miniHidden = false
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            kotlinx.coroutines.delay(2600L)
            vm.clearPlayerNotice()
        }
    }

    KluchBackdrop(theme = theme, snowEnabled = snowEnabled) {
        Box(modifier = Modifier.fillMaxSize().navigationBarsPadding()) {
            when (screen) {
                Screen.HOME -> HomeScreen(
                    vm = vm,
                    onOpenSearch = { screen = Screen.SEARCH },
                    onOpenWave = { vm.startWave(); screen = Screen.WAVE },
                    onOpenOffline = { screen = Screen.OFFLINE },
                    onOpenSettings = { screen = Screen.SETTINGS }
                )
                Screen.WAVE -> WaveScreen(vm = vm, onBack = { screen = Screen.HOME })
                Screen.OFFLINE -> OfflineScreen(vm = vm, onBack = { screen = Screen.HOME })
                Screen.SEARCH -> SearchScreen(vm = vm, onBack = { screen = Screen.HOME })
                Screen.SETTINGS -> SettingsScreen(vm = vm, onBack = { screen = Screen.HOME })
            }

            if (notice != null) {
                Surface(
                    color = paletteFor(theme).card.copy(alpha = 0.96f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 56.dp, start = 16.dp, end = 16.dp)
                ) {
                    Text(
                        text = notice.orEmpty(),
                        color = paletteFor(theme).accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }

            if (screen != Screen.WAVE && currentTrack != null && !miniHidden) {
                MiniPlayerDock(
                    vm = vm,
                    onOpenPlayer = { screen = Screen.WAVE },
                    onDismiss = { miniHidden = true },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                )
            }
        }
    }
}

@Composable
private fun MiniPlayerDock(
    vm: KluchViewModel,
    onOpenPlayer: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = paletteFor(vm.theme.collectAsState().value)
    val track by vm.currentTrack.collectAsState()
    val playing by vm.isPlaying.collectAsState()
    val pos by vm.positionMs.collectAsState()
    val dur by vm.durationMs.collectAsState()
    val t = track ?: return
    var dragAccum by remember { mutableFloatStateOf(0f) }

    Surface(
        color = palette.card.copy(alpha = 0.97f),
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(t.internalId) {
                detectVerticalDragGestures(
                    onDragStart = { dragAccum = 0f },
                    onVerticalDrag = { _, dragAmount -> dragAccum += dragAmount },
                    onDragEnd = {
                        if (dragAccum > 60f) onDismiss()
                    }
                )
            }
            .clickable(onClick = onOpenPlayer)
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        t.title,
                        color = palette.text,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "${t.artist} · ${formatDuration(pos)} / ${formatDuration(if (dur > 0) dur else t.durationMs)}",
                        color = palette.muted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = { vm.togglePlayPause() }) {
                    Icon(
                        if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = "Пауза/Пуск",
                        tint = palette.accent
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
                trackColor = palette.bgBottom,
                modifier = Modifier.fillMaxWidth().height(3.dp)
            )
        }
    }
}

@Composable
private fun HomeScreen(
    vm: KluchViewModel,
    onOpenSearch: () -> Unit,
    onOpenWave: () -> Unit,
    onOpenOffline: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val palette = paletteFor(vm.theme.collectAsState().value)
    val selectedGenre by vm.selectedGenre.collectAsState()
    val isOnline by vm.isOnline.collectAsState()

    Box(modifier = Modifier.fillMaxSize().padding(20.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("KLUCH", color = palette.accent, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!isOnline) {
                    Text("Офлайн", color = Color(0xFFFFB3B2), fontSize = 12.sp, modifier = Modifier.padding(end = 8.dp))
                }
                IconButton(onClick = onOpenSearch) {
                    Icon(Icons.Rounded.Search, contentDescription = "Поиск", tint = palette.text)
                }
            }
        }

        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                onClick = onOpenWave,
                shape = CircleShape,
                color = palette.accent,
                modifier = Modifier.size(204.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.background(Brush.radialGradient(listOf(Color(0xFFFFE693), palette.accent)))
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("ВОЛНА", color = Color(0xFF141109), fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
                        Text(
                            selectedGenre ?: "Вразброс",
                            color = Color(0xCC141109),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
            Text("Тап — включить жанр, второй тап — выключить", color = palette.muted, fontSize = 12.sp)
            Spacer(Modifier.height(10.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(GENRES) { g ->
                    FilterChip(
                        selected = selectedGenre == g,
                        onClick = { vm.toggleGenre(g) },
                        label = { Text(g) }
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().align(Alignment.BottomCenter).padding(bottom = 72.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            TextButton(onClick = onOpenOffline) {
                Text("Офлайн", color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
            TextButton(onClick = onOpenSettings) {
                Text("Настройки", color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun WaveScreen(vm: KluchViewModel, onBack: () -> Unit) {
    val palette = paletteFor(vm.theme.collectAsState().value)
    val track by vm.currentTrack.collectAsState()
    val playing by vm.isPlaying.collectAsState()
    val pos by vm.positionMs.collectAsState()
    val dur by vm.durationMs.collectAsState()
    val genre by vm.selectedGenre.collectAsState()
    val reason by vm.waveReason.collectAsState()
    val queue by vm.upcomingQueue.collectAsState()
    val timerMode by vm.sleepTimerMode.collectAsState()
    val timerLeft by vm.sleepTimerRemainingMs.collectAsState()
    var showQueue by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize().padding(20.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Назад", color = palette.muted) }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("МОЯ ВОЛНА", color = palette.accent, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                Text(reason, color = palette.muted, fontSize = 11.sp)
            }
            IconButton(onClick = { showQueue = !showQueue }) {
                Icon(Icons.Rounded.PlaylistPlay, contentDescription = "Очередь", tint = if (showQueue) palette.accent else palette.text)
            }
        }

        if (showQueue) {
            Text("Далее в очереди (${queue.size})", color = palette.accent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                itemsIndexed(queue) { index, item ->
                    Surface(
                        color = palette.card,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().clickable {
                            vm.jumpToQueueIndex(index)
                            showQueue = false
                        }
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text("${index + 1}. ${item.title}", color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${item.artist} · ${item.source}", color = palette.muted, fontSize = 11.sp)
                        }
                    }
                }
            }
            return
        }

        Spacer(Modifier.height(14.dp))
        Surface(color = palette.card, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth().height(175.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Key, null, tint = palette.accent, modifier = Modifier.size(72.dp))
            }
        }

        Spacer(Modifier.height(18.dp))
        Text(track?.title ?: "Нажми «Вперёд»", color = palette.text, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 2)
        Text("${track?.artist ?: "KLUCH"} · ${track?.source ?: ""}", color = palette.muted, fontSize = 14.sp)

        Spacer(Modifier.height(8.dp))
        val total = if (dur > 0) dur else (track?.durationMs ?: 0L)
        Slider(
            value = if (total > 0) (pos.toFloat() / total).coerceIn(0f, 1f) else 0f,
            onValueChange = { if (total > 0) vm.seekTo((it * total).toLong()) }
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatDuration(pos), color = palette.muted, fontSize = 12.sp)
            Text(formatDuration(total), color = palette.muted, fontSize = 12.sp)
        }

        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { vm.prevTrack() }) { Icon(Icons.Rounded.SkipPrevious, null, tint = palette.text, modifier = Modifier.size(38.dp)) }
            Button(
                onClick = { vm.togglePlayPause() },
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent),
                shape = CircleShape,
                modifier = Modifier.size(72.dp)
            ) {
                Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null, tint = Color.Black, modifier = Modifier.size(34.dp))
            }
            IconButton(onClick = { vm.nextTrack() }) { Icon(Icons.Rounded.SkipNext, null, tint = palette.text, modifier = Modifier.size(38.dp)) }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { track?.let(vm::downloadTrack) }) {
                Icon(if (track?.isDownloaded == true) Icons.Rounded.Check else Icons.Rounded.Download, null, tint = palette.accent)
                Text(if (track?.isDownloaded == true) " Скачано" else " Скачать", color = palette.text)
            }
            TextButton(onClick = { vm.hideCurrentForever() }) { Text("Не включать", color = palette.muted) }
            IconButton(onClick = { vm.toggleLike() }) {
                Icon(if (track?.liked == true) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, null, tint = palette.accent)
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Rounded.Bedtime, contentDescription = null, tint = palette.muted, modifier = Modifier.size(16.dp))
            Text(
                if (timerMode == SleepTimerMode.OFF) "Таймер сна:"
                else if (timerMode == SleepTimerMode.END_OF_TRACK) "Сон: в конце трека"
                else "Сон: ${formatDuration(timerLeft)}",
                color = palette.muted,
                fontSize = 12.sp
            )
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(SleepTimerMode.entries) { mode ->
                FilterChip(
                    selected = timerMode == mode,
                    onClick = { vm.setSleepTimer(mode) },
                    label = { Text(mode.label, fontSize = 11.sp) }
                )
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
                    label = { Text(g) }
                )
            }
        }
    }
}

@Composable
private fun OfflineScreen(vm: KluchViewModel, onBack: () -> Unit) {
    val palette = paletteFor(vm.theme.collectAsState().value)
    val tracks by vm.allTracks.collectAsState()
    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.scanFolder(uri)
    }
    val offlineList = tracks.filter { (it.isDownloaded || it.source == "LOCAL") && !it.bannedForever }

    Column(modifier = Modifier.fillMaxSize().padding(20.dp).padding(bottom = 78.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Назад", color = palette.muted) }
            Text("Офлайн (без жанров)", color = palette.text, fontWeight = FontWeight.Bold)
            TextButton(onClick = { folderLauncher.launch(null) }) { Text("Папка", color = palette.accent) }
        }
        Spacer(Modifier.height(12.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(offlineList) { t ->
                Surface(
                    color = palette.card,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth().clickable { vm.playOfflineTrack(t, offlineList) }
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(t.title, color = palette.text)
                        Text(
                            "${t.artist} · ${if (t.isDownloaded) "Скачано" else "Локальный файл"} · ${formatDuration(t.durationMs)}",
                            color = palette.muted,
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchScreen(vm: KluchViewModel, onBack: () -> Unit) {
    val palette = paletteFor(vm.theme.collectAsState().value)
    val results by vm.searchResults.collectAsState()
    val searching by vm.isSearching.collectAsState()
    val status by vm.sourceStatus.collectAsState()
    val localTracks by vm.allTracks.collectAsState()
    var query by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf("Треки") }

    LaunchedEffect(Unit) { vm.searchQuery("") }
    val offlineMatches = localTracks.filter {
        (it.isDownloaded || it.source == "LOCAL") && !it.bannedForever &&
            (query.isBlank() || it.title.contains(query, true) || it.artist.contains(query, true))
    }

    Column(modifier = Modifier.fillMaxSize().imePadding().padding(20.dp).padding(bottom = 78.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Назад", color = palette.muted) }
            Text("Поиск (hitmo / sefon / mp3party)", color = palette.text, fontWeight = FontWeight.Bold)
        }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it; vm.searchQuery(it) },
            placeholder = { Text("Песня или автор...") },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(6.dp))
        val statusText = buildList {
            if (status.activeSources.isNotEmpty()) add("Ответили: ${status.activeSources.joinToString()}")
            if (status.cooldownSources.isNotEmpty()) add("Пауза/антибот: ${status.cooldownSources.joinToString()}")
            if (status.disabledSources.isNotEmpty()) add("Выкл: ${status.disabledSources.joinToString()}")
        }.joinToString(" · ")
        if (statusText.isNotBlank()) {
            Text(statusText, color = palette.muted, fontSize = 11.sp)
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Треки", "Офлайн").forEach { item ->
                FilterChip(selected = tab == item, onClick = { tab = item }, label = { Text(item) })
            }
        }
        Spacer(Modifier.height(8.dp))
        if (searching && tab != "Офлайн") {
            CircularProgressIndicator(color = palette.accent, modifier = Modifier.align(Alignment.CenterHorizontally))
        }
        if (tab == "Офлайн") {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(offlineMatches) { t ->
                    Surface(color = palette.card, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth().clickable { vm.playOfflineTrack(t, offlineMatches) }) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(t.title, color = palette.text)
                            Text(t.artist, color = palette.muted, fontSize = 12.sp)
                        }
                    }
                }
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(results) { item ->
                    Surface(
                        color = palette.card,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().clickable { vm.playSearchCandidate(item, results) }
                    ) {
                        Row(modifier = Modifier.padding(12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.title, color = palette.text, fontWeight = FontWeight.Medium)
                                Text("${item.artist} · ${item.source} · ${formatDuration(item.durationMs)}", color = palette.muted, fontSize = 12.sp)
                            }
                            IconButton(onClick = { vm.enqueueNextCandidate(item) }) {
                                Icon(Icons.Rounded.PlaylistPlay, contentDescription = "Играть дальше", tint = palette.text)
                            }
                            if (!item.isLocalOrDownloaded) {
                                IconButton(onClick = { vm.downloadCandidate(item) }) {
                                    Icon(Icons.Rounded.Download, contentDescription = "Скачать", tint = palette.accent)
                                }
                            } else {
                                Icon(Icons.Rounded.Check, contentDescription = null, tint = palette.accent)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsScreen(vm: KluchViewModel, onBack: () -> Unit) {
    val theme by vm.theme.collectAsState()
    val palette = paletteFor(theme)
    val snow by vm.snowEnabled.collectAsState()
    val nightCalm by vm.nightCalmMode.collectAsState()
    val status by vm.sourceStatus.collectAsState()
    var skipUnder60 by remember { mutableStateOf(vm.prefs.skipUnder60Sec) }
    var mobileGb by remember { mutableStateOf(vm.prefs.mobileBufferGb.toString()) }
    var wifiGb by remember { mutableStateOf(vm.prefs.wifiBufferGb.toString()) }
    var feedUrl by remember { mutableStateOf(vm.prefs.customFeedUrl) }
    var mirrorsUrl by remember { mutableStateOf(vm.prefs.mirrorsConfigUrl) }
    var hitmoOn by remember { mutableStateOf(vm.prefs.hitmoEnabled) }
    var sefonOn by remember { mutableStateOf(vm.prefs.sefonEnabled) }
    var mp3partyOn by remember { mutableStateOf(vm.prefs.mp3partyEnabled) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp).padding(bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Назад", color = palette.muted) }
            Text("Настройки", color = palette.text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }

        Text("Тема", color = palette.muted)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(KluchThemeId.entries) { item ->
                FilterChip(selected = theme == item, onClick = { vm.selectTheme(item) }, label = { Text(item.title) })
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Снег на фоне", color = palette.text)
            Switch(checked = snow, onCheckedChange = { vm.toggleSnow(it) })
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Ночной спокойный режим (23:00–06:00)", color = palette.text, modifier = Modifier.weight(1f))
            Switch(checked = nightCalm, onCheckedChange = { vm.toggleNightCalmMode(it) })
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Пропускать короче 60 сек", color = palette.text, modifier = Modifier.weight(1f))
            Switch(
                checked = skipUnder60,
                onCheckedChange = { skipUnder60 = it; vm.prefs.skipUnder60Sec = it }
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = mobileGb,
                onValueChange = { mobileGb = it; it.toIntOrNull()?.let { n -> vm.prefs.mobileBufferGb = n } },
                label = { Text("Буфер моб. (ГБ)") },
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = wifiGb,
                onValueChange = { wifiGb = it; it.toIntOrNull()?.let { n -> vm.prefs.wifiBufferGb = n } },
                label = { Text("Буфер Wi-Fi (ГБ)") },
                modifier = Modifier.weight(1f)
            )
        }

        Text("Источники и авто-зеркала", color = palette.accent, fontWeight = FontWeight.Bold)
        if (status.cooldownSources.isNotEmpty()) {
            Text("В кулдауне/антиботе: ${status.cooldownSources.joinToString()}", color = Color(0xFFFFB3B2), fontSize = 12.sp)
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("music.hitmo.net", color = palette.text)
            Switch(checked = hitmoOn, onCheckedChange = { hitmoOn = it; vm.prefs.hitmoEnabled = it })
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("sefon.pro", color = palette.text)
            Switch(checked = sefonOn, onCheckedChange = { sefonOn = it; vm.prefs.sefonEnabled = it })
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("mp3party.net", color = palette.text)
            Switch(checked = mp3partyOn, onCheckedChange = { mp3partyOn = it; vm.prefs.mp3partyEnabled = it })
        }
                Button(onClick = { vm.resetSourceCooldowns() }) {
            Text("Сбросить кулдаун сайтов")
        }


        OutlinedTextField(
            value = mirrorsUrl,
            onValueChange = { mirrorsUrl = it; vm.prefs.mirrorsConfigUrl = it },
            label = { Text("JSON-конфиг зеркал (если сменились домены)") },
            modifier = Modifier.fillMaxWidth()
        )
        Button(onClick = { vm.refreshMirrorsNow() }) {
            Icon(Icons.Rounded.Refresh, contentDescription = null)
            Text(" Обновить зеркала сейчас")
        }
        OutlinedTextField(
            value = feedUrl,
            onValueChange = { feedUrl = it; vm.prefs.customFeedUrl = it },
            label = { Text("Свой JSON/M3U каталог (необязательно)") },
            modifier = Modifier.fillMaxWidth()
        )

        Button(onClick = { vm.restoreHiddenTracks() }) {
            Text("Вернуть скрытые треки")
        }
    }
}
