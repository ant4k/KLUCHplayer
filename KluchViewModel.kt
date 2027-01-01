package com.kluch.player.player

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.kluch.player.KluchApp
import com.kluch.player.data.KluchThemeId
import com.kluch.player.data.SearchTrackCandidate
import com.kluch.player.data.SourceStatusReport
import com.kluch.player.data.TrackEntity
import com.kluch.player.data.WaveRecommender
import com.kluch.player.data.WavePreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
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
import java.util.Collections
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
    private val searchRepo = app.searchRepo
    private val recommender = WaveRecommender(searchRepo)
    private var waveActive = false
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    val prefs = app.prefs

    val allTracks: StateFlow<List<TrackEntity>> = dao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _theme = MutableStateFlow(prefs.theme)
    val theme = _theme.asStateFlow()

    private val _snowEnabled = MutableStateFlow(prefs.snowEnabled)
    val snowEnabled = _snowEnabled.asStateFlow()

    private val _nightCalmMode = MutableStateFlow(prefs.nightCalmMode)
    val nightCalmMode = _nightCalmMode.asStateFlow()

    private val _soundcloudEnabled = MutableStateFlow(prefs.soundcloudEnabled)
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

    private var controller: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val pendingActions = mutableListOf<(MediaController) -> Unit>()
    private var ignorePositionUntilMs: Long = 0L

    private var searchJob: Job? = null
    private var waveJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var queueJob: Job? = null
    private var trackJob: Job? = null
    private var playJob: Job? = null
    private var searchGeneration = 0

    // Listening session of the current track.
    private var activeId: Long? = null
    private var sessionTrack: TrackEntity? = null
    private var listenedMs = 0L
    private var playingSinceMs = 0L

    private val genreSkipStreaks = mutableMapOf<String, Int>()
    private val suppressedGenres = mutableSetOf<String>()
    private val lastPlayedMap = ConcurrentHashMap<Long, Long>()
    private val downloading: MutableSet<Long> = Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())

    private data class TasteProfile(
        val topArtists: List<String>,
        val recentLikedOrFinished: List<TrackEntity>
    )

    init {
        connectController()
        viewModelScope.launch {
            var tick = 0
            while (isActive) {
                if (tick++ % 4 == 0) _isOnline.value = checkOnline()
                controller?.let { refreshPlayerState(it) }
                delay(500)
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
        prefs.soundcloudEnabled = enabled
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

    private fun runWithController(action: (MediaController) -> Unit) {
        val existing = controller
        if (existing != null) {
            action(existing)
        } else {
            pendingActions.add(action)
            connectController()
        }
    }

    private fun connectController() {
        if (controllerFuture != null) return
        val token = SessionToken(app, ComponentName(app, KluchPlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        controllerFuture = future
        future.addListener({
            val mc = runCatching { future.get() }.getOrNull()
            if (mc == null) {
                controllerFuture = null
                pendingActions.clear()
                return@addListener
            }
            mc.addListener(playerListener)
            controller = mc
            // The service may already be playing (the screen was recreated).
            if (activeId == null && mc.currentMediaItem != null) {
                onCurrentItemChanged(mc.currentMediaItem?.mediaId)
                syncUpcomingQueue()
                refreshPlayerState(mc)
            }
            val queued = pendingActions.toList()
            pendingActions.clear()
            queued.forEach { it(mc) }
        }, ContextCompat.getMainExecutor(app))
    }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (_sleepTimerMode.value == SleepTimerMode.END_OF_TRACK &&
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
            ) {
                controller?.pause()
                _sleepTimerMode.value = SleepTimerMode.OFF
                _playerNotice.value = "Таймер сна: трек завершён"
            }
            onCurrentItemChanged(mediaItem?.mediaId)
            syncUpcomingQueue()
            extendWave()
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            syncUpcomingQueue()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val now = System.currentTimeMillis()
            if (isPlaying) {
                playingSinceMs = now
            } else if (playingSinceMs > 0L) {
                listenedMs += now - playingSinceMs
                playingSinceMs = 0L
            }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            refreshPlayerState(player)
        }

        // The service does the recovery; the screen only reports it.
        override fun onPlayerError(error: PlaybackException) {
            _playerNotice.value = "Поток не открылся, пробую другой источник…"
        }
    }

    private fun refreshPlayerState(player: Player) {
        _isPlaying.value = player.playWhenReady &&
            (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)
        if (System.currentTimeMillis() >= ignorePositionUntilMs) {
            _positionMs.value = player.currentPosition.coerceAtLeast(0L)
        }
        _durationMs.value = player.duration.coerceAtLeast(0L)
    }

    private fun finishSession() {
        val track = sessionTrack
        val now = System.currentTimeMillis()
        if (playingSinceMs > 0L) {
            listenedMs += now - playingSinceMs
            playingSinceMs = now
        }
        if (track != null) commitListenScore(track, listenedMs)
        sessionTrack = null
        listenedMs = 0L
    }

    private fun switchTo(track: TrackEntity) {
        trackJob?.cancel()
        finishSession()
        activeId = track.internalId
        sessionTrack = track
        lastPlayedMap[track.internalId] = System.currentTimeMillis()
        _currentTrack.value = track
        ignorePositionUntilMs = 0L
        _positionMs.value = 0L
        _durationMs.value = 0L
    }

    private fun onCurrentItemChanged(mediaId: String?) {
        val id = mediaId?.toLongOrNull() ?: return
        if (id == activeId) return
        trackJob?.cancel()
        finishSession()
        activeId = id
        ignorePositionUntilMs = 0L
        _positionMs.value = 0L
        trackJob = viewModelScope.launch {
            val track = dao.findById(id) ?: return@launch
            sessionTrack = track
            lastPlayedMap[id] = System.currentTimeMillis()
            _currentTrack.value = track
        }
    }

    private fun TrackEntity.localFile(): File? = localFilePath?.let { File(it) }?.takeIf { it.exists() }

    private fun TrackEntity.needsStreamResolve(): Boolean {
        if (localFile() != null) return false
        val s = streamUrl.orEmpty()
        val p = pageUrl.orEmpty()
        return s.startsWith("yt:") || s.startsWith("sc:") || s.startsWith("q:") ||
            p.contains("youtube.com", ignoreCase = true) ||
            p.contains("youtu.be", ignoreCase = true) ||
            p.contains("soundcloud.com", ignoreCase = true)
    }

    private fun syncUpcomingQueue() {
        val c = controller ?: return
        val count = c.mediaItemCount
        val currentIdx = c.currentMediaItemIndex
        queueJob?.cancel()
        if (count <= currentIdx + 1) {
            _upcomingQueue.value = emptyList()
            return
        }
        val ids = (currentIdx + 1 until minOf(count, currentIdx + 16)).mapNotNull { i ->
            c.getMediaItemAt(i).mediaId.toLongOrNull()
        }
        queueJob = viewModelScope.launch {
            _upcomingQueue.value = ids.mapNotNull { id -> dao.findById(id) }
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
        // "Без жанра" is every online track, so it must not be suppressed as a genre.
        val hasGenre = track.source != "LOCAL" && track.genre != "Без жанра"
        if (hasGenre && listenedMs < 15_000L) {
            val streak = (genreSkipStreaks[track.genre] ?: 0) + 1
            genreSkipStreaks[track.genre] = streak
            if (streak >= 5) suppressedGenres.add(track.genre)
        } else if (hasGenre) {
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
        // Score once per track: a random value inside a sort selector can crash the sort.
        val ranked = pool.map { t: TrackEntity ->
            var s = t.score + (0..8).random()
            if (t.liked) s += 4
            if (t.artist.lowercase() in topArtistSet) s += 5
            if (t.source != "LOCAL" && t.genre in suppressedGenres) s -= 8
            val lastPlayed = lastPlayedMap[t.internalId] ?: t.lastPlayedMs
            if (lastPlayed > 0L && (now - lastPlayed) < twoHoursMs) s -= 12
            t to s
        }.sortedByDescending { it.second }.map { it.first }
        return diversifyByArtist(ranked)
    }

    fun startWave() {
        waveJob?.cancel()
        playJob?.cancel()
        waveActive = true
        waveJob = viewModelScope.launch {
            val now = System.currentTimeMillis()
            val online = _isOnline.value
            val active = dao.getAllActive(now)
            hydrateLastPlayed(active)
            val taste = buildTasteProfile(active)
            val genre = _selectedGenre.value ?: if (isNightCalmWindow) "Ночь" else null

            _waveReason.value = when {
                !online -> "Офлайн · файлы и скачанное"
                genre != null -> "Популярное · $genre"
                taste.recentLikedOrFinished.isNotEmpty() -> "По твоему вкусу и хиты"
                else -> "Популярное сейчас"
            }

            if (!online) {
                val local = rankPool(active.filter { it.isDownloaded || it.source == "LOCAL" }, taste, now)
                if (local.isEmpty()) _playerNotice.value = "Нет локальных треков для офлайн-волны"
                else playQueue(local.take(100), 0)
                return@launch
            }

            // A favourite starts at once while recommendations load.
            val opener = if (genre == null) taste.recentLikedOrFinished.shuffled().take(1) else emptyList()
            if (opener.isNotEmpty()) playQueue(opener, 0)

            var tracks = recommended(taste, genre, opener)
            if (tracks.isEmpty()) tracks = rankPool(active, taste, now).take(50)
            when {
                tracks.isEmpty() -> _playerNotice.value = "Волна не нашла треки"
                opener.isEmpty() -> playQueue(tracks, 0)
                else -> appendToQueue(tracks)
            }
        }
    }

    private suspend fun recommended(
        taste: TasteProfile,
        genre: String?,
        exclude: List<TrackEntity>
    ): List<TrackEntity> {
        val found = withTimeoutOrNull(20_000L) {
            recommender.recommend(taste.recentLikedOrFinished, taste.topArtists, genre)
        }.orEmpty()
        val now = System.currentTimeMillis()
        val recent = now - TimeUnit.HOURS.toMillis(2)
        val skip = exclude.map { it.internalId }.toSet()
        return toEntities(found.take(25)).distinctBy { it.internalId }.filter {
            !it.bannedForever && it.hiddenUntilMs <= now && it.internalId !in skip &&
                (lastPlayedMap[it.internalId] ?: it.lastPlayedMs) < recent
        }
    }

    private fun appendToQueue(tracks: List<TrackEntity>) {
        runWithController { c ->
            val queued = (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId }.toSet()
            c.addMediaItems(
                c.mediaItemCount,
                tracks.filter { it.internalId.toString() !in queued }.map { it.toMediaItem() }
            )
        }
    }

    /** Keeps the wave endless: adds more when three or fewer tracks remain. */
    private fun extendWave() {
        val c = controller ?: return
        if (!waveActive || !_isOnline.value || waveJob?.isActive == true) return
        if (c.mediaItemCount - c.currentMediaItemIndex > 3) return
        waveJob = viewModelScope.launch {
            val taste = buildTasteProfile(dao.getAllActive(System.currentTimeMillis()))
            appendToQueue(recommended(taste, _selectedGenre.value, emptyList()))
        }
    }

    fun searchQuery(query: String) {
        searchJob?.cancel()
        val generation = ++searchGeneration
        val q = query.trim()
        // Earlier results that still match stay on screen while the new search runs.
        val carry = if (q.isEmpty()) emptyList() else _searchResults.value.filter {
            it.title.contains(q, true) || it.artist.contains(q, true)
        }
        searchJob = viewModelScope.launch {
            _isSearching.value = true
            try {
                val local = dao.getAllActive(System.currentTimeMillis())
                val localNow = localOfflineCandidates(local, q)
                _searchResults.value = searchRepo.deduplicateBest(localNow + carry)

                if (q.isEmpty() || !_isOnline.value) {
                    _sourceStatus.value = SourceStatusReport(
                        activeSources = if (_isOnline.value) emptyList() else listOf("OFFLINE")
                    )
                    return@launch
                }
                _sourceStatus.value = SourceStatusReport()
                delay(200)

                val batch = withTimeoutOrNull(22_000L) {
                    searchRepo.searchAllWithStatus(
                        query = q,
                        localTracks = local,
                        skipUnder60 = prefs.skipUnder60Sec,
                        customFeedUrl = prefs.customFeedUrl,
                        soundcloudEnabled = _soundcloudEnabled.value,
                        onPartial = { partial ->
                            if (generation == searchGeneration) {
                                val hasOnline = partial.status.activeSources.any { it != "LOCAL" }
                                _searchResults.value = if (hasOnline) {
                                    partial.tracks
                                } else {
                                    searchRepo.deduplicateBest(partial.tracks + carry)
                                }
                                _sourceStatus.value = partial.status
                            }
                        }
                    )
                }
                if (batch != null) {
                    _searchResults.value = batch.tracks
                    _sourceStatus.value = batch.status
                } else {
                    _sourceStatus.value = _sourceStatus.value.copy(lastError = "Таймаут поиска, показано найденное")
                }
            } finally {
                // A cancelled search must not hide the progress bar of the newer one.
                if (generation == searchGeneration) _isSearching.value = false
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
        waveActive = false
        waveJob?.cancel()
        playJob?.cancel()
        playJob = viewModelScope.launch {
            val list = allCandidates.ifEmpty { listOf(candidate) }
            val pairs = withContext(Dispatchers.IO) {
                list.mapNotNull { item -> candidateToEntity(item)?.let { item to it } }
            }
            if (pairs.isEmpty()) return@launch
            val idx = pairs.indexOfFirst { it.first == candidate }.coerceAtLeast(0)
            playQueue(pairs.map { it.second }, idx)
        }
    }

    fun enqueueNextCandidate(candidate: SearchTrackCandidate) {
        if (!candidate.isFullStream) return
        viewModelScope.launch {
            val entity = withContext(Dispatchers.IO) { candidateToEntity(candidate) } ?: return@launch
            runWithController { c ->
                if (c.mediaItemCount == 0) {
                    playQueue(listOf(entity), 0)
                } else {
                    val insertIdx = (c.currentMediaItemIndex + 1).coerceAtMost(c.mediaItemCount)
                    c.addMediaItem(insertIdx, entity.toMediaItem())
                    _playerNotice.value = "Добавлено в очередь: ${entity.title}"
                }
            }
        }
    }

    fun jumpToQueueIndex(queueIndex: Int) {
        val c = controller ?: return
        val id = _upcomingQueue.value.getOrNull(queueIndex)?.internalId?.toString() ?: return
        val target = (c.currentMediaItemIndex + 1 until c.mediaItemCount)
            .firstOrNull { c.getMediaItemAt(it).mediaId == id } ?: return
        c.seekToDefaultPosition(target)
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        c.play()
    }

    private suspend fun toEntities(candidates: List<SearchTrackCandidate>): List<TrackEntity> =
        withContext(Dispatchers.IO) { candidates.mapNotNull { candidateToEntity(it) } }

    private suspend fun candidateToEntity(candidate: SearchTrackCandidate): TrackEntity? {
        val stableUri = candidate.localUri ?: candidate.pageUrl ?: candidate.streamUrl ?: return null
        // A library track may be stored under its page URL rather than its file path.
        for (uri in listOfNotNull(candidate.localUri, candidate.pageUrl, candidate.streamUrl)) {
            dao.findByUri(uri)?.let { return it }
        }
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
        return dao.findById(id) ?: dao.findByUri(stableUri)
    }

    fun downloadCandidate(candidate: SearchTrackCandidate) {
        if (!candidate.isFullStream) return
        viewModelScope.launch {
            val entity = withContext(Dispatchers.IO) { candidateToEntity(candidate) } ?: return@launch
            downloadTrack(entity)
        }
    }

    fun downloadTrack(track: TrackEntity) {
        if (track.localFile() != null || track.source == "LOCAL") {
            _playerNotice.value = "Уже на устройстве"
            return
        }
        if (!downloading.add(track.internalId)) return
        viewModelScope.launch(Dispatchers.IO) {
            val dir = File(app.filesDir, "downloads").apply { mkdirs() }
            val tempFile = File(dir, "track_${track.internalId}.part")
            try {
                val url = if (track.needsStreamResolve()) {
                    searchRepo.resolveFreshStreamUrl(track.streamUrl, track.pageUrl, allowHls = false)
                } else {
                    track.streamUrl?.takeIf { it.startsWith("http") }
                }
                if (url == null || url.substringBefore('?').contains(".m3u8", ignoreCase = true)) {
                    _playerNotice.value = "Для этого трека нет файла для скачивания"
                    return@launch
                }

                var extension = "m4a"
                val request = Request.Builder().url(url).build()
                val complete = httpClient.newCall(request).execute().use { resp ->
                    val type = resp.header("Content-Type").orEmpty().lowercase()
                    val body = resp.body
                    if (!resp.isSuccessful || body == null || type.contains("text/html") ||
                        type.contains("application/json") || type.contains("mpegurl")
                    ) {
                        return@use false
                    }
                    if (type.contains("webm")) extension = "webm"
                    if (type.contains("mpeg")) extension = "mp3"
                    val expected = body.contentLength()
                    body.byteStream().use { input ->
                        tempFile.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                    expected <= 0L || tempFile.length() == expected
                }

                val outFile = File(dir, "track_${track.internalId}.$extension")
                if (complete && tempFile.length() > 4_096L && !looksLikeHtml(tempFile)) {
                    if (outFile.exists()) outFile.delete()
                    if (tempFile.renameTo(outFile)) {
                        dao.markDownloaded(track.internalId, true, outFile.absolutePath, outFile.length())
                        refreshCurrent(track.internalId)
                        _playerNotice.value = "Скачано: ${track.title}"
                        return@launch
                    }
                }
                _playerNotice.value = "Не удалось скачать трек"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _playerNotice.value = "Не удалось скачать трек"
            } finally {
                tempFile.delete()
                downloading.remove(track.internalId)
            }
        }
    }

    private suspend fun refreshCurrent(id: Long) {
        val updated = dao.findById(id) ?: return
        withContext(Dispatchers.Main.immediate) {
            // The user may have switched tracks while the database was busy.
            if (_currentTrack.value?.internalId == id) {
                _currentTrack.value = updated
                sessionTrack = updated
            }
        }
    }

    private fun looksLikeHtml(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val buf = ByteArray(64)
            val read = input.read(buf)
            if (read <= 0) return true
            val head = String(buf, 0, read, Charsets.UTF_8).trimStart().lowercase()
            head.startsWith("<!doctype") || head.startsWith("<html") || head.startsWith("#extm3u")
        }
    }.getOrDefault(false)

    fun playOfflineTrack(track: TrackEntity, list: List<TrackEntity>) {
        waveActive = false
        waveJob?.cancel()
        playJob?.cancel()
        val idx = list.indexOfFirst { it.internalId == track.internalId }.coerceAtLeast(0)
        playQueue(list, idx)
    }

    private fun TrackEntity.toMediaItem(): MediaItem {
        val file = localFile()
        val playUri = when {
            file != null -> Uri.fromFile(file)
            needsStreamResolve() -> StreamUri.build(internalId, streamUrl, pageUrl)
            else -> Uri.parse(streamUrl ?: uri)
        }
        return MediaItem.Builder()
            .setMediaId(internalId.toString())
            .setUri(playUri)
            // Kept so the service can resolve again even after swapping the URI.
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(playUri).build())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(artist)
                    .build()
            )
            .build()
    }

    /** Starts at once: the link of each online track is resolved inside the player. */
    private fun playQueue(list: List<TrackEntity>, startIndex: Int) {
        if (list.isEmpty()) return
        val index = startIndex.coerceIn(0, list.lastIndex)
        val from = (index - 50).coerceAtLeast(0)
        val window = list.subList(from, minOf(list.size, index + 100))
        switchTo(window[index - from])
        runWithController { c ->
            c.setMediaItems(window.map { it.toMediaItem() }, index - from, 0L)
            c.prepare()
            c.play()
        }
    }

    fun togglePlayPause() {
        runWithController { c ->
            when {
                c.playbackState == Player.STATE_ENDED -> {
                    c.seekToDefaultPosition()
                    c.play()
                }
                c.playbackState == Player.STATE_IDLE -> {
                    c.prepare()
                    c.play()
                }
                c.playWhenReady -> c.pause()
                else -> c.play()
            }
        }
    }

    fun nextTrack() {
        val c = controller
        if (c != null && c.hasNextMediaItem()) {
            c.seekToNextMediaItem()
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
        } else {
            startWave()
        }
    }

    fun prevTrack() {
        controller?.let {
            if (it.hasPreviousMediaItem()) {
                it.seekToPreviousMediaItem()
                if (it.playbackState == Player.STATE_IDLE) it.prepare()
            }
        }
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
            refreshCurrent(t.internalId)
        }
    }

    fun hideCurrentForever() {
        val t = _currentTrack.value ?: return
        viewModelScope.launch {
            dao.banForever(t.internalId)
            val c = controller ?: return@launch
            val id = t.internalId.toString()
            val wasLast = !c.hasNextMediaItem()
            for (i in c.mediaItemCount - 1 downTo 0) {
                if (c.getMediaItemAt(i).mediaId == id) c.removeMediaItem(i)
            }
            if (wasLast) startWave()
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
                // After a failed setDataSource the retriever still holds the previous file.
                val readable = runCatching { retriever.setDataSource(app, file.uri) }.isSuccess
                val durationMs = if (!readable) 0L else runCatching {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                }.getOrDefault(0L)
                if (prefs.skipUnder60Sec && durationMs in 1..59_999L) return@forEach
                val title = if (!readable) (file.name ?: "Без названия").substringBeforeLast('.') else runCatching {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: (file.name ?: "Без названия").substringBeforeLast('.')
                val artist = if (!readable) "Неизвестный автор" else runCatching {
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

    override fun onCleared() {
        controller?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        controller = null
        super.onCleared()
    }

    private fun checkOnline(): Boolean {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
