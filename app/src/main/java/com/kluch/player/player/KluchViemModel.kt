package com.kluch.player.player

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import com.kluch.player.KluchApp
import com.kluch.player.data.KluchThemeId
import com.kluch.player.data.OnlineSearchRepository
import com.kluch.player.data.SearchTrackCandidate
import com.kluch.player.data.SourceStatusReport
import com.kluch.player.data.TrackEntity
import com.kluch.player.data.WavePreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class SleepTimerMode(val label: String) {
    OFF("Выкл"),
    MIN_15("15 мин"),
    MIN_30("30 мин"),
    MIN_60("60 мин"),
    END_OF_TRACK("В конце трека")
}

class KluchViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as KluchApp
    private val dao = app.database.tracks()
    private val searchRepo = OnlineSearchRepository()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    val prefs = app.prefs

    private data class CachedUrl(val url: String, val cachedAtMs: Long)

    val allTracks: StateFlow<List<TrackEntity>> = dao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _theme = MutableStateFlow(prefs.theme)
    val theme = _theme.asStateFlow()

    private val _snowEnabled = MutableStateFlow(prefs.snowEnabled)
    val snowEnabled = _snowEnabled.asStateFlow()

    private val _nightCalmMode = MutableStateFlow(prefs.nightCalmMode)
    val nightCalmMode = _nightCalmMode.asStateFlow()

    private val _soundcloudEnabled = MutableStateFlow(true)
    val soundcloudEnabled = _soundcloudEnabled.asStateFlow()

    private val _wavePresets = MutableStateFlow(prefs.getWavePresets())
    val wavePresets = _wavePresets.asStateFlow()

    private val _isOnline = MutableStateFlow(checkOnline())
    val isOnline = _isOnline.asStateFlow()

    private val _selectedGenre = MutableStateFlow<String?>(null)
    val selectedGenre = _selectedGenre.asStateFlow()

    private val _currentTrack = MutableStateFlow<TrackEntity?>(null)
    val currentTrack = _currentTrack.asStateFlow()

    private val _upcomingQueue = MutableStateFlow<List<TrackEntity>>(emptyList())
    val upcomingQueue = _upcomingQueue.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying = _isPlaying.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs = _durationMs.asStateFlow()

    private val _searchResults = MutableStateFlow<List<SearchTrackCandidate>>(emptyList())
    val searchResults = _searchResults.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching = _isSearching.asStateFlow()

    private val _sourceStatus = MutableStateFlow(SourceStatusReport())
    val sourceStatus = _sourceStatus.asStateFlow()

    private val _waveReason = MutableStateFlow("Вразброс · YouTube + локалка")
    val waveReason = _waveReason.asStateFlow()

    private val _playerNotice = MutableStateFlow<String?>(null)
    val playerNotice = _playerNotice.asStateFlow()

    private val _sleepTimerMode = MutableStateFlow(SleepTimerMode.OFF)
    val sleepTimerMode = _sleepTimerMode.asStateFlow()

    private val _sleepTimerRemainingMs = MutableStateFlow(0L)
    val sleepTimerRemainingMs = _sleepTimerRemainingMs.asStateFlow()

    @Volatile
    private var controller: MediaController? = null
    private var pendingPlayAction: (() -> Unit)? = null

    @Volatile
    private var ignorePositionUntilMs: Long = 0L

    private var searchJob: Job? = null
    private var waveJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var prefetchJob: Job? = null
    private var sessionStartMs: Long = 0L
    private var retryCountForCurrent = 0
    private val genreSkipStreaks = mutableMapOf<String, Int>()
    private val suppressedGenres = mutableSetOf<String>()
    private val lastPlayedMap = ConcurrentHashMap<Long, Long>()
    private val resolvedUrlCache = ConcurrentHashMap<Long, CachedUrl>()

    private val urlCacheTtlMs = TimeUnit.MINUTES.toMillis(25)

    private data class TasteProfile(
        val topArtists: List<String>,
        val recentLikedOrFinished: List<TrackEntity>
    )

    init {
        connectController()
        viewModelScope.launch {
            while (true) {
                _isOnline.value = checkOnline()
                controller?.let { c ->
                    _isPlaying.value = c.isPlaying
                    if (System.currentTimeMillis() >= ignorePositionUntilMs) {
                        _positionMs.value = c.currentPosition.coerceAtLeast(0L)
                    }
                    _durationMs.value = c.duration.coerceAtLeast(0L)
                }
                delay(1000)
            }
        }
    }

    val isNightCalmWindow: Boolean
        get() {
            if (!_nightCalmMode.value) return false
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            return hour >= 23 || hour < 6
        }

    fun clearPlayerNotice() {
        _playerNotice.value = null
    }

    fun toggleSoundCloud(enabled: Boolean) {
        _soundcloudEnabled.value = enabled
        _playerNotice.value = if (enabled) "SoundCloud включён" else "SoundCloud выключен"
    }

    fun saveCurrentWavePreset(title: String? = null) {
        val cleanTitle = title?.trim().orEmpty().ifBlank {
            listOfNotNull(
                _selectedGenre.value ?: "Эфир",
                if (_nightCalmMode.value) "Ночь" else null,
                if (!_soundcloudEnabled.value) "без SC" else null
            ).joinToString(" · ")
        }
        val preset = WavePreset(
            id = UUID.randomUUID().toString(),
            title = cleanTitle,
            genre = _selectedGenre.value,
            nightCalm = _nightCalmMode.value,
            soundcloudEnabled = _soundcloudEnabled.value
        )
        prefs.saveWavePreset(preset)
        _wavePresets.value = prefs.getWavePresets()
        _playerNotice.value = "Снимок волны сохранён: $cleanTitle"
    }

    fun applyWavePreset(preset: WavePreset) {
        _selectedGenre.value = preset.genre
        toggleNightCalmMode(preset.nightCalm)
        _soundcloudEnabled.value = preset.soundcloudEnabled
        _playerNotice.value = "Режим: ${preset.title}"
        startWave()
    }

    fun setSleepTimer(mode: SleepTimerMode) {
        sleepTimerJob?.cancel()
        _sleepTimerMode.value = mode
        when (mode) {
            SleepTimerMode.OFF -> _sleepTimerRemainingMs.value = 0L
            SleepTimerMode.END_OF_TRACK -> {
                _sleepTimerRemainingMs.value = 0L
                _playerNotice.value = "Таймер сна: остановится в конце трека"
            }
            SleepTimerMode.MIN_15, SleepTimerMode.MIN_30, SleepTimerMode.MIN_60 -> {
                val mins = when (mode) {
                    SleepTimerMode.MIN_15 -> 15L
                    SleepTimerMode.MIN_30 -> 30L
                    else -> 60L
                }
                var left = TimeUnit.MINUTES.toMillis(mins)
                _sleepTimerRemainingMs.value = left
                _playerNotice.value = "Таймер сна: ${mode.label}"
                sleepTimerJob = viewModelScope.launch {
                    while (left > 0L) {
                        delay(1000L)
                        left = (left - 1000L).coerceAtLeast(0L)
                        _sleepTimerRemainingMs.value = left
                    }
                    controller?.pause()
                    _sleepTimerMode.value = SleepTimerMode.OFF
                    _playerNotice.value = "Таймер сна сработал"
                }
            }
        }
    }

    private fun getCachedUrl(trackId: Long): String? {
        val entry = resolvedUrlCache[trackId] ?: return null
        if (System.currentTimeMillis() - entry.cachedAtMs > urlCacheTtlMs) {
            resolvedUrlCache.remove(trackId)
            return null
        }
        return entry.url
    }

    private fun putCachedUrl(trackId: Long, url: String) {
        resolvedUrlCache[trackId] = CachedUrl(url, System.currentTimeMillis())
    }

    private fun runWithController(action: (MediaController) -> Unit) {
        val existing = controller
        if (existing != null) {
            action(existing)
        } else {
            pendingPlayAction = { controller?.let(action) }
            connectController()
        }
    }

    private fun connectController() {
        if (controller != null) return
        val token = SessionToken(app, ComponentName(app, KluchPlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener({
            val mc = runCatching { future.get() }.getOrNull() ?: return@addListener
            mc.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    val prev = _currentTrack.value
                    if (prev != null) {
                        val listened = System.currentTimeMillis() - sessionStartMs
                        commitListenScore(prev, listened)
                    }
                    if (_sleepTimerMode.value == SleepTimerMode.END_OF_TRACK &&
                        reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                    ) {
                        mc.pause()
                        _sleepTimerMode.value = SleepTimerMode.OFF
                        _playerNotice.value = "Таймер сна: трек завершён"
                        return
                    }
                    retryCountForCurrent = 0
                    ignorePositionUntilMs = 0L
                    _positionMs.value = 0L
                    sessionStartMs = System.currentTimeMillis()
                    val nextId = mediaItem?.mediaId?.toLongOrNull()
                    if (nextId != null) {
                        viewModelScope.launch {
                            val next = dao.findById(nextId) ?: return@launch
                            lastPlayedMap[next.internalId] = System.currentTimeMillis()
                            _currentTrack.value = next
                            syncUpcomingQueue()

                            if (next.needsStreamResolve() && next.streamUrl?.startsWith("http") != true) {
                                val fresh = getCachedUrl(next.internalId)
                                    ?: searchRepo.resolveFreshStreamUrl(next.streamUrl, next.pageUrl)
                                if (!fresh.isNullOrBlank()) {
                                    putCachedUrl(next.internalId, fresh)
                                    dao.updateStreamUrl(next.internalId, fresh)
                                    val updated = next.copy(streamUrl = fresh)
                                    if (_currentTrack.value?.internalId == updated.internalId) {
                                        _currentTrack.value = updated
                                        val idx = mc.currentMediaItemIndex.coerceAtLeast(0)
                                        mc.replaceMediaItem(idx, updated.toMediaItem())
                                        mc.prepare()
                                        mc.play()
                                    }
                                }
                            }
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    val current = _currentTrack.value
                    viewModelScope.launch {
                        if (current != null && retryCountForCurrent < 2 && current.localFilePath == null) {
                            retryCountForCurrent += 1
                            resolvedUrlCache.remove(current.internalId)
                            val fresh = searchRepo.resolveFreshStreamUrl(current.streamUrl, current.pageUrl)
                            if (!fresh.isNullOrBlank() && fresh != current.streamUrl) {
                                putCachedUrl(current.internalId, fresh)
                                dao.updateStreamUrl(current.internalId, fresh)
                                val updated = current.copy(streamUrl = fresh)
                                if (_currentTrack.value?.internalId == updated.internalId) {
                                    _currentTrack.value = updated
                                    val idx = mc.currentMediaItemIndex.coerceAtLeast(0)
                                    mc.replaceMediaItem(idx, updated.toMediaItem())
                                    mc.prepare()
                                    mc.play()
                                }
                                return@launch
                            }
                        }
                        _playerNotice.value = "Поток недоступен, переключаю..."
                        nextTrack()
                    }
                }
            })
            controller = mc
            val queued = pendingPlayAction
            pendingPlayAction = null
            queued?.invoke()
        }, MoreExecutors.directExecutor())
    }

    private fun TrackEntity.needsStreamResolve(): Boolean {
        if (localFilePath != null) return false
        val s = streamUrl.orEmpty()
        val p = pageUrl.orEmpty()
        return s.startsWith("yt:") || s.startsWith("sc:") ||
            p.contains("youtube.com", ignoreCase = true) ||
            p.contains("soundcloud.com", ignoreCase = true)
    }

    private fun syncUpcomingQueue() {
        val c = controller ?: return
        val count = c.mediaItemCount
        val currentIdx = c.currentMediaItemIndex
        if (count <= currentIdx + 1) {
            _upcomingQueue.value = emptyList()
            return
        }
        val ids = (currentIdx + 1 until minOf(count, currentIdx + 16)).mapNotNull { i ->
            c.getMediaItemAt(i).mediaId.toLongOrNull()
        }
        viewModelScope.launch {
            val upcoming = ids.mapNotNull { id -> dao.findById(id) }
            _upcomingQueue.value = upcoming
            prefetchNextTrack(upcoming.firstOrNull())
        }
    }

    private fun prefetchNextTrack(next: TrackEntity?) {
        prefetchJob?.cancel()
        if (next == null || !next.needsStreamResolve() || !_isOnline.value) return
        if (getCachedUrl(next.internalId) != null) return
        prefetchJob = viewModelScope.launch(Dispatchers.IO) {
            val fresh = searchRepo.resolveFreshStreamUrl(next.streamUrl, next.pageUrl)
            if (!fresh.isNullOrBlank()) {
                putCachedUrl(next.internalId, fresh)
                dao.updateStreamUrl(next.internalId, fresh)
            }
        }
    }

    private fun commitListenScore(track: TrackEntity, listenedMs: Long) {
        val now = System.currentTimeMillis()
        lastPlayedMap[track.internalId] = now
        val delta = when {
            listenedMs < 15_000L -> 0
            listenedMs <= 60_000L -> 1
            else -> 2
        }
        if (track.source != "LOCAL" && listenedMs < 15_000L) {
            val streak = (genreSkipStreaks[track.genre] ?: 0) + 1
            genreSkipStreaks[track.genre] = streak
            if (streak >= 5) suppressedGenres.add(track.genre)
        } else if (track.source != "LOCAL") {
            genreSkipStreaks[track.genre] = 0
            suppressedGenres.remove(track.genre)
        }
        viewModelScope.launch {
            dao.addListenScore(track.internalId, delta, now)
        }
    }

    fun toggleGenre(genre: String) {
        val next = if (_selectedGenre.value == genre) null else genre
        _selectedGenre.value = next
        if (next != null) suppressedGenres.remove(next)
    }

    private fun hydrateLastPlayed(tracks: List<TrackEntity>) {
        tracks.forEach { t ->
            if (t.lastPlayedMs > 0L) {
                lastPlayedMap.merge(t.internalId, t.lastPlayedMs, ::maxOf)
            }
        }
    }

    private fun buildTasteProfile(activeTracks: List<TrackEntity>): TasteProfile {
        val valid = activeTracks.filter {
            !it.bannedForever &&
                it.artist.isNotBlank() &&
                !it.artist.equals("Неизвестный автор", ignoreCase = true) &&
                !it.artist.equals("YouTube Music", ignoreCase = true) &&
                !it.artist.equals("SoundCloud", ignoreCase = true) &&
                !it.artist.equals("Свой список", ignoreCase = true)
        }

        val artistScores = valid.groupBy { it.artist.trim() }
            .mapValues { (_, tracks) ->
                tracks.sumOf { t -> t.score + (if (t.liked) 5 else 0) }
            }
            .filterValues { it >= 2 }
            .entries
            .sortedByDescending { it.value }
            .map { it.key }
            .take(8)

        val favorites = valid
            .filter { it.liked || it.score >= 2 }
            .sortedByDescending { t: TrackEntity -> lastPlayedMap[t.internalId] ?: t.internalId }
            .take(10)

        return TasteProfile(
            topArtists = artistScores,
            recentLikedOrFinished = favorites
        )
    }

    private fun buildWaveQueries(
        taste: TasteProfile,
        selectedGenre: String?,
        nightCalm: Boolean
    ): List<String> {
        val queries = mutableListOf<String>()
        val artists = taste.topArtists.shuffled()

        if (selectedGenre != null) {
            artists.firstOrNull()?.let { queries.add("$it $selectedGenre") }
            queries.add(selectedGenre)
            return queries.distinct()
        }

        if (nightCalm) {
            artists.firstOrNull()?.let { queries.add("$it chill") }
            queries.add(listOf("ambient", "lofi chill", "night drive music").random())
            return queries.distinct()
        }

        if (artists.isNotEmpty()) {
            queries.add(artists[0])
        }
        if (artists.size >= 2) {
            queries.add("${artists[1]} similar")
        } else {
            taste.recentLikedOrFinished.randomOrNull()?.let { track ->
                queries.add("${track.artist} ${track.title} mix")
            }
        }

        queries.add(listOf("hits", "rock", "electronic", "pop", "indie").random())
        return queries.distinct().take(2)
    }

    private fun diversifyByArtist(sorted: List<TrackEntity>): List<TrackEntity> {
        if (sorted.size <= 2) return sorted
        val pool = sorted.toMutableList()
        val result = mutableListOf<TrackEntity>()
        var lastArtist = ""

        while (pool.isNotEmpty()) {
            val nextIdx = pool.indexOfFirst { !it.artist.equals(lastArtist, ignoreCase = true) }
            val pickIdx = if (nextIdx != -1) nextIdx else 0
            val chosen = pool.removeAt(pickIdx)
            result.add(chosen)
            lastArtist = chosen.artist
        }
        return result
    }

    private fun rankPool(
        pool: List<TrackEntity>,
        taste: TasteProfile,
        now: Long
    ): List<TrackEntity> {
        val topArtistSet = taste.topArtists.map { it.lowercase() }.toSet()
        val twoHoursMs = TimeUnit.HOURS.toMillis(2)
        val ranked = pool.sortedByDescending { t: TrackEntity ->
            var s = t.score + (0..8).random()
            if (t.liked) s += 4
            if (t.artist.lowercase() in topArtistSet) s += 5
            if (t.source != "LOCAL" && t.genre in suppressedGenres) s -= 8
            val lastPlayed = lastPlayedMap[t.internalId] ?: t.lastPlayedMs
            if (lastPlayed > 0L && (now - lastPlayed) < twoHoursMs) s -= 12
            s
        }
        return diversifyByArtist(ranked)
    }

    fun startWave() {
        waveJob?.cancel()
        waveJob = viewModelScope.launch {
            val now = System.currentTimeMillis()
            val online = _isOnline.value
            val nightCalm = isNightCalmWindow
            val active = dao.getAllActive(now)
            hydrateLastPlayed(active)
            val taste = buildTasteProfile(active)
            val queries = buildWaveQueries(taste, _selectedGenre.value, nightCalm)

            _waveReason.value = when {
                !online -> "Офлайн · файлы и скачанное"
                _selectedGenre.value != null && taste.topArtists.isNotEmpty() ->
                    "Жанр: ${_selectedGenre.value} · по вкусу"
                _selectedGenre.value != null -> "Жанр: ${_selectedGenre.value}"
                nightCalm -> "Ночь · по твоим артистам"
                taste.topArtists.isNotEmpty() ->
                    "По вкусу · ${taste.topArtists.take(2).joinToString(", ")}"
                else -> "Вразброс · YouTube + локалка"
            }

            val localPool = if (online) {
                active.distinctBy { it.uri }
            } else {
                active.filter { it.isDownloaded || it.source == "LOCAL" }
            }

            val immediateQueue = rankPool(localPool, taste, now)
            if (immediateQueue.isNotEmpty()) {
                playQueue(immediateQueue, 0)
            } else if (!online) {
                _playerNotice.value = "Нет локальных треков для офлайн-волны"
                return@launch
            }

            if (!online) return@launch

            val onlineSeed = withContext(Dispatchers.IO) {
                val collected = mutableListOf<TrackEntity>()
                var lastStatus = SourceStatusReport()
                for (q in queries) {
                    val batch = withTimeoutOrNull(16_000L) {
                        searchRepo.searchAllWithStatus(
                            query = q,
                            localTracks = emptyList(),
                            skipUnder60 = prefs.skipUnder60Sec,
                            customFeedUrl = prefs.customFeedUrl,
                            soundcloudEnabled = _soundcloudEnabled.value
                        )
                    } ?: continue
                    lastStatus = batch.status
                    collected += batch.tracks.take(8).mapNotNull { candidateToEntity(it) }
                }
                _sourceStatus.value = lastStatus
                collected.distinctBy { it.uri }
            }

            if (onlineSeed.isEmpty()) {
                if (immediateQueue.isEmpty()) {
                    _playerNotice.value = _sourceStatus.value.lastError.ifBlank { "Волна не нашла треки" }
                }
                return@launch
            }

            val merged = rankPool((localPool + onlineSeed).distinctBy { it.uri }, taste, now)
            val current = _currentTrack.value
            if (current == null) {
                playQueue(merged, 0)
            } else {
                val existingIds = buildSet {
                    add(current.internalId)
                    _upcomingQueue.value.forEach { add(it.internalId) }
                }
                val additions = merged.filter { it.internalId !in existingIds }.take(12)
                if (additions.isNotEmpty()) {
                    runWithController { c ->
                        val insertAt = (c.currentMediaItemIndex + 1).coerceAtMost(c.mediaItemCount)
                        additions.forEachIndexed { offset, entity ->
                            c.addMediaItem(insertAt + offset, entity.toMediaItem())
                        }
                        syncUpcomingQueue()
                    }
                }
            }
        }
    }

    fun searchQuery(query: String) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            _isSearching.value = true
            try {
                delay(350)
                val local = dao.getAllActive(System.currentTimeMillis())
                if (_isOnline.value) {
                    val batch = withTimeoutOrNull(22_000L) {
                        searchRepo.searchAllWithStatus(
                            query = query,
                            localTracks = local,
                            skipUnder60 = prefs.skipUnder60Sec,
                            customFeedUrl = prefs.customFeedUrl,
                            soundcloudEnabled = _soundcloudEnabled.value
                        )
                    }
                    if (batch != null) {
                        _searchResults.value = batch.tracks
                        _sourceStatus.value = batch.status
                    } else {
                        _sourceStatus.value = SourceStatusReport(
                            activeSources = listOf("OFFLINE"),
                            lastError = "Таймаут поиска, показаны локальные треки"
                        )
                        _searchResults.value = localOfflineCandidates(local, query)
                    }
                } else {
                    _searchResults.value = localOfflineCandidates(local, query)
                    _sourceStatus.value = SourceStatusReport(activeSources = listOf("OFFLINE"))
                }
            } finally {
                _isSearching.value = false
            }
        }
    }

    private fun localOfflineCandidates(local: List<TrackEntity>, query: String): List<SearchTrackCandidate> =
        searchRepo.deduplicateBest(
            local.filter {
                query.isBlank() || it.title.contains(query, true) || it.artist.contains(query, true)
            }.map {
                SearchTrackCandidate(
                    title = it.title,
                    artist = it.artist,
                    genre = it.genre,
                    durationMs = it.durationMs,
                    source = if (it.isDownloaded) "OFFLINE" else it.source,
                    streamUrl = it.localFilePath?.let { p -> "file://$p" } ?: it.streamUrl ?: it.uri,
                    artworkUrl = it.artworkUrl,
                    bitrateKbps = 320,
                    isFullStream = true,
                    isLocalOrDownloaded = true,
                    localUri = it.localFilePath?.let { p -> "file://$p" } ?: it.uri,
                    scoreBonus = it.score
                )
            }
        )

    fun playSearchCandidate(candidate: SearchTrackCandidate, allCandidates: List<SearchTrackCandidate> = emptyList()) {
        if (!candidate.isFullStream) return
        viewModelScope.launch {
            val entities = withContext(Dispatchers.IO) {
                val list = if (allCandidates.isNotEmpty()) allCandidates else listOf(candidate)
                list.mapNotNull { candidateToEntity(it) }
            }
            if (entities.isEmpty()) return@launch
            val targetUri = candidate.localUri ?: candidate.pageUrl ?: candidate.streamUrl
            val idx = entities.indexOfFirst { it.uri == targetUri }.coerceAtLeast(0)
            playQueue(entities, idx)
        }
    }

    fun enqueueNextCandidate(candidate: SearchTrackCandidate) {
        if (!candidate.isFullStream) return
        viewModelScope.launch {
            val entity = withContext(Dispatchers.IO) { candidateToEntity(candidate) } ?: return@launch
            val c = controller
            if (c == null || c.mediaItemCount == 0) {
                playQueue(listOf(entity), 0)
                return@launch
            }
            val insertIdx = (c.currentMediaItemIndex + 1).coerceAtMost(c.mediaItemCount)
            c.addMediaItem(insertIdx, entity.toMediaItem())
            syncUpcomingQueue()
            _playerNotice.value = "Добавлено в очередь: ${entity.title}"
        }
    }

    fun jumpToQueueIndex(queueIndex: Int) {
        val c = controller ?: return
        val target = (c.currentMediaItemIndex + 1 + queueIndex).coerceAtMost(c.mediaItemCount - 1)
        if (target >= 0) {
            c.seekToDefaultPosition(target)
            c.play()
        }
    }

    private suspend fun candidateToEntity(candidate: SearchTrackCandidate): TrackEntity? {
        val stableUri = candidate.localUri ?: candidate.pageUrl ?: candidate.streamUrl ?: return null
        val existing = dao.findByUri(stableUri)
        if (existing != null) return existing
        val id = dao.insert(
            TrackEntity(
                uri = stableUri,
                title = candidate.title,
                artist = candidate.artist,
                genre = if (candidate.isLocalOrDownloaded) "Без жанра" else candidate.genre,
                durationMs = candidate.durationMs,
                selected = true,
                streamUrl = candidate.streamUrl,
                pageUrl = candidate.pageUrl,
                artworkUrl = candidate.artworkUrl,
                source = candidate.source,
                bitrateKbps = candidate.bitrateKbps
            )
        )
        return dao.findById(id)
    }

    fun downloadCandidate(candidate: SearchTrackCandidate) {
        if (!candidate.isFullStream) return
        viewModelScope.launch {
            val entity = withContext(Dispatchers.IO) { candidateToEntity(candidate) } ?: return@launch
            downloadTrack(entity)
        }
    }

    fun downloadTrack(track: TrackEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            val url = getCachedUrl(track.internalId)
                ?: if (!track.needsStreamResolve() && track.streamUrl?.startsWith("http") == true) {
                    track.streamUrl
                } else {
                    searchRepo.resolveFreshStreamUrl(track.streamUrl, track.pageUrl)
                } ?: return@launch

            val dir = File(app.filesDir, "downloads").apply { mkdirs() }
            val tempFile = File(dir, "track_${track.internalId}.part")
            val outFile = File(dir, "track_${track.internalId}.m4a")
            val ok = runCatching {
                val req = Request.Builder().url(url).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    val contentType = resp.header("Content-Type").orEmpty().lowercase()
                    if (contentType.contains("text/html") || contentType.contains("application/json")) {
                        return@use false
                    }
                    resp.body?.byteStream()?.use { input ->
                        tempFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    true
                }
            }.getOrDefault(false)

            if (ok && tempFile.exists() && tempFile.length() > 4_096L && !looksLikeHtml(tempFile)) {
                if (outFile.exists()) outFile.delete()
                val renamed = tempFile.renameTo(outFile)
                if (renamed && outFile.exists() && outFile.length() > 4_096L) {
                    dao.markDownloaded(track.internalId, true, outFile.absolutePath, outFile.length())
                    if (_currentTrack.value?.internalId == track.internalId) {
                        _currentTrack.value = dao.findById(track.internalId)
                    }
                    _playerNotice.value = "Скачано: ${track.title}"
                    return@launch
                }
            }
            if (tempFile.exists()) tempFile.delete()
            _playerNotice.value = "Не удалось скачать трек"
        }
    }

    private fun looksLikeHtml(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val buf = ByteArray(64)
            val read = input.read(buf)
            if (read <= 0) return true
            val head = String(buf, 0, read, Charsets.UTF_8).trimStart().lowercase()
            head.startsWith("<!doctype") || head.startsWith("<html")
        }
    }.getOrDefault(false)

    fun playOfflineTrack(track: TrackEntity, list: List<TrackEntity>) {
        val idx = list.indexOfFirst { it.internalId == track.internalId }.coerceAtLeast(0)
        playQueue(list, idx)
    }

    private fun TrackEntity.toMediaItem(): MediaItem {
        val playUri = localFilePath?.let { "file://$it" } ?: streamUrl ?: uri
        return MediaItem.Builder()
            .setMediaId(internalId.toString())
            .setUri(playUri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(artist)
                    .build()
            )
            .build()
    }

    private fun playQueue(list: List<TrackEntity>, startIndex: Int) {
        viewModelScope.launch {
            val refreshed = withContext(Dispatchers.IO) {
                list.mapIndexed { idx, t ->
                    val isStart = idx == startIndex
                    if (isStart && t.needsStreamResolve() && t.streamUrl?.startsWith("http") != true) {
                        val fresh = getCachedUrl(t.internalId)
                            ?: searchRepo.resolveFreshStreamUrl(t.streamUrl, t.pageUrl)
                        if (!fresh.isNullOrBlank()) {
                            putCachedUrl(t.internalId, fresh)
                            dao.updateStreamUrl(t.internalId, fresh)
                            t.copy(streamUrl = fresh)
                        } else t
                    } else t
                }
            }
            val startTrack = refreshed[startIndex]
            if (startTrack.needsStreamResolve() && startTrack.streamUrl?.startsWith("http") != true) {
                _playerNotice.value = "Не удалось получить аудиопоток"
                return@launch
            }
            val items = refreshed.map { it.toMediaItem() }
            retryCountForCurrent = 0
            ignorePositionUntilMs = 0L
            _positionMs.value = 0L
            sessionStartMs = System.currentTimeMillis()
            lastPlayedMap[startTrack.internalId] = sessionStartMs
            _currentTrack.value = startTrack
            runWithController { c ->
                c.setMediaItems(items, startIndex, 0L)
                c.prepare()
                c.play()
                syncUpcomingQueue()
            }
        }
    }

    fun togglePlayPause() {
        runWithController { if (it.isPlaying) it.pause() else it.play() }
    }

    fun nextTrack() {
        val c = controller
        if (c != null && c.hasNextMediaItem()) {
            c.seekToNextMediaItem()
        } else {
            startWave()
        }
    }

    fun prevTrack() {
        controller?.let { if (it.hasPreviousMediaItem()) it.seekToPreviousMediaItem() }
    }

    fun seekTo(ms: Long) {
        val safeMs = ms.coerceAtLeast(0L)
        _positionMs.value = safeMs
        ignorePositionUntilMs = System.currentTimeMillis() + 900L
        runWithController { it.seekTo(safeMs) }
    }

    fun toggleLike() {
        val t = _currentTrack.value ?: return
        viewModelScope.launch {
            val next = !t.liked
            val delta = if (next && !t.likeBonusGiven) 3 else 0
            dao.updateLike(t.internalId, next, delta, next || t.likeBonusGiven)
            _currentTrack.value = dao.findById(t.internalId)
        }
    }

    fun hideCurrentForever() {
        val t = _currentTrack.value ?: return
        viewModelScope.launch {
            dao.banForever(t.internalId)
            nextTrack()
        }
    }

    fun restoreHiddenTracks() {
        viewModelScope.launch {
            dao.restoreAllHidden()
            _playerNotice.value = "Скрытые треки восстановлены"
        }
    }

    fun selectTheme(value: KluchThemeId) {
        prefs.theme = value
        _theme.value = value
    }

    fun toggleSnow(enabled: Boolean) {
        prefs.snowEnabled = enabled
        _snowEnabled.value = enabled
    }

    fun toggleNightCalmMode(enabled: Boolean) {
        prefs.nightCalmMode = enabled
        _nightCalmMode.value = enabled
    }

    fun scanFolder(treeUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                app.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val root = DocumentFile.fromTreeUri(app, treeUri) ?: return@launch
            val retriever = MediaMetadataRetriever()
            root.listFiles().filter {
                it.isFile && (
                    it.type?.startsWith("audio/") == true ||
                        it.name?.endsWith(".mp3", true) == true ||
                        it.name?.endsWith(".m4a", true) == true
                    )
            }.forEach { file ->
                val uriStr = file.uri.toString()
                val durationMs = runCatching {
                    retriever.setDataSource(app, file.uri)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                }.getOrDefault(0L)
                if (prefs.skipUnder60Sec && durationMs in 1..59_999L) return@forEach
                val title = runCatching {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: (file.name ?: "Без названия").substringBeforeLast('.')
                val artist = runCatching {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Неизвестный автор"
                if (dao.findByUri(uriStr) == null) {
                    dao.insert(
                        TrackEntity(
                            uri = uriStr,
                            title = title,
                            artist = artist,
                            genre = "Без жанра",
                            durationMs = durationMs,
                            selected = true,
                            source = "LOCAL"
                        )
                    )
                }
            }
            runCatching { retriever.release() }
        }
    }

    private fun checkOnline(): Boolean {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
