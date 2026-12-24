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
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Calendar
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
        .readTimeout(25, TimeUnit.SECONDS)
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

    private val _waveReason = MutableStateFlow("Вразброс · онлайн + локалка")
    val waveReason = _waveReason.asStateFlow()

    private val _playerNotice = MutableStateFlow<String?>(null)
    val playerNotice = _playerNotice.asStateFlow()

    private val _sleepTimerMode = MutableStateFlow(SleepTimerMode.OFF)
    val sleepTimerMode = _sleepTimerMode.asStateFlow()

    private val _sleepTimerRemainingMs = MutableStateFlow(0L)
    val sleepTimerRemainingMs = _sleepTimerRemainingMs.asStateFlow()

    private var controller: MediaController? = null
    private var searchJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var sessionStartMs: Long = 0L
    private var errorRetryDoneForCurrent = false
    private val genreSkipStreaks = mutableMapOf<String, Int>()
    private val suppressedGenres = mutableSetOf<String>()

    init {
        connectController()
        viewModelScope.launch {
            while (true) {
                _isOnline.value = checkOnline()
                controller?.let { c ->
                    _isPlaying.value = c.isPlaying
                    _positionMs.value = c.currentPosition.coerceAtLeast(0L)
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

    fun setSleepTimer(mode: SleepTimerMode) {
        sleepTimerJob?.cancel()
        _sleepTimerMode.value = mode
        when (mode) {
            SleepTimerMode.OFF -> {
                _sleepTimerRemainingMs.value = 0L
            }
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

    fun refreshMirrorsNow() {
        viewModelScope.launch(Dispatchers.IO) {
            searchRepo.forceRefreshMirrors()
            val batch = searchRepo.searchAllWithStatus(
                query = "hits",
                localTracks = emptyList(),
                skipUnder60 = prefs.skipUnder60Sec,
                customFeedUrl = prefs.customFeedUrl,
                mirrorsConfigUrl = prefs.mirrorsConfigUrl,
                hitmoEnabled = prefs.hitmoEnabled,
                sefonEnabled = prefs.sefonEnabled,
                mp3partyEnabled = prefs.mp3partyEnabled,
                forceMirrorsSync = true
            )
            _sourceStatus.value = batch.status
            _playerNotice.value = "Зеркала обновлены"
        }
    }
    
    fun resetSourceCooldowns() {
        searchRepo.clearCooldowns()
        _sourceStatus.value = searchRepo.currentStatusReport(
            prefs.hitmoEnabled, prefs.sefonEnabled, prefs.mp3partyEnabled
        )
        _playerNotice.value = "Кулдаун сайтов сброшен"
    }

    
    private fun connectController() {
        val token = SessionToken(app, ComponentName(app, KluchPlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener({
            controller = future.get().apply {
                addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        val prev = _currentTrack.value
                        if (prev != null) {
                            val listened = System.currentTimeMillis() - sessionStartMs
                            commitListenScore(prev, listened)
                        }
                        if (_sleepTimerMode.value == SleepTimerMode.END_OF_TRACK && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                            pause()
                            _sleepTimerMode.value = SleepTimerMode.OFF
                            _playerNotice.value = "Таймер сна: трек завершён"
                            return
                        }
                        errorRetryDoneForCurrent = false
                        sessionStartMs = System.currentTimeMillis()
                        val nextId = mediaItem?.mediaId?.toLongOrNull()
                        if (nextId != null) {
                            viewModelScope.launch {
                                val next = dao.findById(nextId) ?: return@launch
                                _currentTrack.value = next
                                syncUpcomingQueue()
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val current = _currentTrack.value
                        viewModelScope.launch {
                            if (current != null && !errorRetryDoneForCurrent && current.localFilePath == null && current.pageUrl != null) {
                                errorRetryDoneForCurrent = true
                                val fresh = withContext(Dispatchers.IO) {
                                    searchRepo.resolveFreshStreamUrl(current.pageUrl, null)
                                }
                                if (!fresh.isNullOrBlank() && fresh != current.streamUrl) {
                                    dao.updateStreamUrl(current.internalId, fresh)
                                    val idx = currentMediaItemIndex.coerceAtLeast(0)
                                    val item = MediaItem.Builder()
                                        .setMediaId(current.internalId.toString())
                                        .setUri(fresh)
                                        .setMediaMetadata(
                                            MediaMetadata.Builder()
                                                .setTitle(current.title)
                                                .setArtist(current.artist)
                                                .build()
                                        )
                                        .build()
                                    replaceMediaItem(idx, item)
                                    prepare()
                                    play()
                                    return@launch
                                }
                            }
                            _playerNotice.value = "Поток недоступен, переключаю..."
                            nextTrack()
                        }
                    }
                })
            }
        }, MoreExecutors.directExecutor())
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
            val resolved = ids.mapNotNull { id -> dao.findById(id) }
            _upcomingQueue.value = resolved
        }
    }

    private fun commitListenScore(track: TrackEntity, listenedMs: Long) {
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
            dao.addListenScore(track.internalId, delta, System.currentTimeMillis())
        }
    }

    fun toggleGenre(genre: String) {
        val next = if (_selectedGenre.value == genre) null else genre
        _selectedGenre.value = next
        if (next != null) suppressedGenres.remove(next)
    }

    fun startWave() {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val online = _isOnline.value
            val nightCalm = isNightCalmWindow
            val active = dao.getAllActive(now)

            val onlineSeed = if (online) {
                withContext(Dispatchers.IO) {
                    val queries = if (nightCalm) listOf("ambient", "lofi", "chill") else listOf("hits", "rock", "electronic", "pop")
                    queries.flatMap { q ->
                        val batch = searchRepo.searchAllWithStatus(
                            query = q,
                            localTracks = emptyList(),
                            skipUnder60 = prefs.skipUnder60Sec,
                            customFeedUrl = prefs.customFeedUrl,
                            mirrorsConfigUrl = prefs.mirrorsConfigUrl,
                            hitmoEnabled = prefs.hitmoEnabled,
                            sefonEnabled = prefs.sefonEnabled,
                            mp3partyEnabled = prefs.mp3partyEnabled
                        )
                        _sourceStatus.value = batch.status
                        batch.tracks
                    }.take(24).mapNotNull { candidateToEntity(it) }
                }
            } else emptyList()

            val pool = if (online) {
                (active + onlineSeed).distinctBy { it.uri }
            } else {
                active.filter { it.isDownloaded || it.source == "LOCAL" }
            }

            val genreFilter = _selectedGenre.value
            val filtered = if (genreFilter != null) {
                val byGenre = pool.filter { it.source != "LOCAL" && it.genre.equals(genreFilter, ignoreCase = true) }
                byGenre.ifEmpty { pool.filter { it.source == "LOCAL" || it.isDownloaded } }
            } else {
                pool.shuffled()
            }

            _waveReason.value = when {
                !online -> "Офлайн · файлы и скачанное"
                genreFilter != null -> "Жанр: $genreFilter"
                nightCalm -> "Вразброс · ночь (онлайн + локалка)"
                else -> "Вразброс · онлайн + локалка"
            }

            val queue = filtered.sortedByDescending { t ->
                var s = t.score + (0..10).random()
                if (t.source != "LOCAL" && t.genre in suppressedGenres) s -= 8
                if (nightCalm && (t.genre == "Спокойное" || t.genre == "Ночь")) s += 4
                s
            }
            if (queue.isNotEmpty()) playQueue(queue, 0)
        }
    }

    fun searchQuery(query: String) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            _isSearching.value = true
            delay(250)
            val local = dao.getAllActive(System.currentTimeMillis())
            if (_isOnline.value) {
                val batch = searchRepo.searchAllWithStatus(
                    query = query,
                    localTracks = local,
                    skipUnder60 = prefs.skipUnder60Sec,
                    customFeedUrl = prefs.customFeedUrl,
                    mirrorsConfigUrl = prefs.mirrorsConfigUrl,
                    hitmoEnabled = prefs.hitmoEnabled,
                    sefonEnabled = prefs.sefonEnabled,
                    mp3partyEnabled = prefs.mp3partyEnabled
                )
                _searchResults.value = batch.tracks
                _sourceStatus.value = batch.status
            } else {
                val dedup = searchRepo.deduplicateBest(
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
                _searchResults.value = dedup
                _sourceStatus.value = searchRepo.currentStatusReport(
                    prefs.hitmoEnabled, prefs.sefonEnabled, prefs.mp3partyEnabled, listOf("OFFLINE")
                )
            }
            _isSearching.value = false
        }
    }

    fun playSearchCandidate(candidate: SearchTrackCandidate, allCandidates: List<SearchTrackCandidate> = emptyList()) {
        if (!candidate.isFullStream) return
        viewModelScope.launch {
            val entities = withContext(Dispatchers.IO) {
                val list = if (allCandidates.isNotEmpty()) allCandidates else listOf(candidate)
                list.mapNotNull { candidateToEntity(it) }
            }
            if (entities.isEmpty()) return@launch
            val targetUri = candidate.localUri ?: candidate.streamUrl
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
        val uri = candidate.localUri ?: candidate.streamUrl ?: return null
        val existing = dao.findByUri(uri)
        if (existing != null) return existing
        val id = dao.insert(
            TrackEntity(
                uri = uri,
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
        if (!candidate.isFullStream || candidate.streamUrl.isNullOrBlank()) return
        viewModelScope.launch {
            val entity = withContext(Dispatchers.IO) { candidateToEntity(candidate) } ?: return@launch
            downloadTrack(entity)
        }
    }

    fun downloadTrack(track: TrackEntity) {
        val url = track.streamUrl ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val dir = File(app.filesDir, "downloads").apply { mkdirs() }
            val outFile = File(dir, "track_${track.internalId}.mp3")
            val ok = runCatching {
                val req = Request.Builder().url(url).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use false
                    resp.body?.byteStream()?.use { input ->
                        outFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    true
                }
            }.getOrDefault(false)
            if (ok && outFile.exists() && outFile.length() > 0) {
                dao.markDownloaded(track.internalId, true, outFile.absolutePath, outFile.length())
                if (_currentTrack.value?.internalId == track.internalId) {
                    _currentTrack.value = dao.findById(track.internalId)
                }
                _playerNotice.value = "Скачано: ${track.title}"
            }
        }
    }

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
        val c = controller ?: return
        viewModelScope.launch {
            val refreshed = withContext(Dispatchers.IO) {
                list.mapIndexed { idx, t ->
                    if (idx == startIndex && t.localFilePath == null && t.pageUrl != null) {
                        val fresh = searchRepo.resolveFreshStreamUrl(t.pageUrl, t.streamUrl)
                        if (!fresh.isNullOrBlank() && fresh != t.streamUrl) {
                            dao.updateStreamUrl(t.internalId, fresh)
                            t.copy(streamUrl = fresh)
                        } else t
                    } else t
                }
            }
            val items = refreshed.map { it.toMediaItem() }
            errorRetryDoneForCurrent = false
            sessionStartMs = System.currentTimeMillis()
            _currentTrack.value = refreshed[startIndex]
            c.setMediaItems(items, startIndex, 0L)
            c.prepare()
            c.play()
            syncUpcomingQueue()
        }
    }

    fun togglePlayPause() {
        controller?.let { if (it.isPlaying) it.pause() else it.play() }
    }

    fun nextTrack() {
        controller?.let { if (it.hasNextMediaItem()) it.seekToNextMediaItem() else startWave() }
    }

    fun prevTrack() {
        controller?.let { if (it.hasPreviousMediaItem()) it.seekToPreviousMediaItem() }
    }

    fun seekTo(ms: Long) {
        controller?.seekTo(ms)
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
                it.isFile && (it.type?.startsWith("audio/") == true || it.name?.endsWith(".mp3", true) == true)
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
