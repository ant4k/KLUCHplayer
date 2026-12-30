package com.kluch.player.data

import android.app.Application
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class ResolvedStream(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val mimeType: String? = null
)

data class SourceStatusReport(
    val activeSources: List<String>,
    val lastError: String = ""
)

data class SearchBatchResult(
    val tracks: List<SearchTrackCandidate>,
    val status: SourceStatusReport
)

data class SearchTrackCandidate(
    val title: String,
    val artist: String,
    val genre: String = "Без жанра",
    val durationMs: Long = 0L,
    val source: String,
    val streamUrl: String?,
    val pageUrl: String? = null,
    val artworkUrl: String? = null,
    val bitrateKbps: Int = 128,
    val isFullStream: Boolean = true,
    val isLocalOrDownloaded: Boolean = false,
    val localUri: String? = null,
    val scoreBonus: Int = 0
)

/**
 * Минимальный контракт локальной сущности для компиляции.
 * Если у вас уже объявлен TrackEntity в Room — удалите этот класс.
 */
data class TrackEntity(
    val title: String,
    val artist: String,
    val genre: String = "Без жанра",
    val durationMs: Long = 0L,
    val source: String = "LOCAL",
    val uri: String? = null,
    val streamUrl: String? = null,
    val localFilePath: String? = null,
    val pageUrl: String? = null,
    val artworkUrl: String? = null,
    val bitrateKbps: Int = 320,
    val isDownloaded: Boolean = false,
    val liked: Boolean = false,
    val score: Int = 0
)

class KluchApplication : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            runCatching {
                YoutubeDL.getInstance().init(this@KluchApplication)
                FFmpeg.getInstance().init(this@KluchApplication)
                YoutubeDL.getInstance().updateYoutubeDL(
                    this@KluchApplication,
                    YoutubeDL.UpdateChannel.STABLE
                )
            }
        }
    }
}

class ResolvedStreamDataSourceFactory(
    private val defaultUserAgent: String = "Mozilla/5.0 (Linux; Android 14; Mobile) KLUCH"
) : DataSource.Factory {
    private val headersByUrl = ConcurrentHashMap<String, Map<String, String>>()

    fun registerStream(resolved: ResolvedStream) {
        if (resolved.url.isNotBlank() && resolved.headers.isNotEmpty()) {
            headersByUrl[resolved.url] = resolved.headers
        }
    }

    fun clearStream(url: String?) {
        if (!url.isNullOrBlank()) {
            headersByUrl.remove(url)
        }
    }

    override fun createDataSource(): DataSource {
        val dataSource = DefaultHttpDataSource.Factory()
            .setUserAgent(defaultUserAgent)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
            .setAllowCrossProtocolRedirects(true)
            .createDataSource()

        headersByUrl.values.lastOrNull()?.let { latest ->
            dataSource.setRequestProperty("User-Agent", latest["User-Agent"] ?: defaultUserAgent)
            latest["Referer"]?.let { dataSource.setRequestProperty("Referer", it) }
            latest["Cookie"]?.let { dataSource.setRequestProperty("Cookie", it) }
        }
        return dataSource
    }
}

class OnlineSearchRepository(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
) {
    private val pipedInstances = listOf(
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.adminforge.de",
        "https://api.piped.private.coffee",
        "https://pipedapi.tokhmi.xyz",
        "https://pipedapi.moomoo.me"
    )

    private val invidiousInstances = listOf(
        "https://iv.datura.network",
        "https://inv.nadeko.net",
        "https://invidious.nerdvpn.de",
        "https://yt.artemislena.eu"
    )

    private val endpointCooldownUntil = ConcurrentHashMap<String, Long>()
    private val endpointFailures = ConcurrentHashMap<String, Int>()
    private val streamCache = ConcurrentHashMap<String, CachedStream>()
    private val inFlightResolves = ConcurrentHashMap<String, CompletableDeferred<ResolvedStream?>>()

    private val ytSearchMutex = Mutex()
    private val scSearchMutex = Mutex()
    private val resolveMutex = Mutex()

    private val streamCacheTtlMs = TimeUnit.MINUTES.toMillis(3)
    private val maxCustomFeedBytes = 2 * 1024 * 1024

    private data class CachedStream(
        val stream: ResolvedStream,
        val expiresAtMs: Long
    )

    private val versionTagRegex = Regex(
        """\b(remix|live|acoustic|cover|slowed|sped ?up|nightcore|phonk|instrumental|edit|vip|dub)\b""",
        RegexOption.IGNORE_CASE
    )

    private val videoIdRegex = Regex("""^[a-zA-Z0-9_-]{11}$""")
    private val watchParamRegex = Regex("""[?&]v=([a-zA-Z0-9_-]{11})""")
    private val shortUrlRegex = Regex("""youtu\.be/([a-zA-Z0-9_-]{11})""")
    private val shortsPathRegex = Regex("""/shorts/([a-zA-Z0-9_-]{11})""")

    private data class YtDlpAttempt(
        val urlVariant: (String) -> String,
        val format: String,
        val playerClient: String?,
        val forceIpv4: Boolean = false,
        val allowJsonFallback: Boolean = false
    )

    suspend fun searchAllWithStatus(
        query: String,
        localTracks: List<TrackEntity>,
        skipUnder60: Boolean,
        customFeedUrl: String = "",
        soundcloudEnabled: Boolean = true
    ): SearchBatchResult = coroutineScope {
        val q = query.trim()
        val localMatches = localTracks.filter {
            q.isEmpty() || it.title.contains(q, true) || it.artist.contains(q, true)
        }.map { it.toCandidate() }

        if (q.isEmpty()) {
            val dedup = deduplicateBest(localMatches)
            return@coroutineScope SearchBatchResult(
                tracks = dedup,
                status = SourceStatusReport(
                    activeSources = if (dedup.isNotEmpty()) listOf("LOCAL") else emptyList()
                )
            )
        }

        val errors = Collections.synchronizedList(mutableListOf<String>())

        val customDeferred = async(Dispatchers.IO) {
            withTimeoutOrNull(8_000L) {
                if (customFeedUrl.isNotBlank()) searchCustomFeed(customFeedUrl, q, errors) else emptyList()
            } ?: emptyList()
        }
        val ytDeferred = async(Dispatchers.IO) {
            withTimeoutOrNull(22_000L) {
                searchYouTube(q, errors)
            } ?: emptyList()
        }
        val scDeferred = async(Dispatchers.IO) {
            withTimeoutOrNull(16_000L) {
                if (soundcloudEnabled) searchSoundCloudViaYtDlp(q, errors) else emptyList()
            } ?: emptyList()
        }

        val custom = customDeferred.await()
        val yt = ytDeferred.await()
        val sc = scDeferred.await()

        val combined = buildList {
            addAll(localMatches)
            addAll(custom)
            addAll(yt)
            addAll(sc)
        }
            .filter { it.isFullStream && !it.streamUrl.isNullOrBlank() }
            .filter { !skipUnder60 || it.durationMs == 0L || it.durationMs >= 60_000L }

        val dedup = deduplicateBest(combined)
        val active = buildList {
            if (yt.isNotEmpty()) add("YT")
            if (sc.isNotEmpty()) add("SC")
            if (custom.isNotEmpty()) add("CUSTOM")
            if (localMatches.isNotEmpty()) add("LOCAL")
        }

        val errorMsg = if (dedup.isEmpty()) {
            errors.distinct().joinToString(" • ").ifBlank { "Ничего не найдено" }
        } else {
            ""
        }

        SearchBatchResult(
            tracks = dedup,
            status = SourceStatusReport(
                activeSources = active,
                lastError = errorMsg
            )
        )
    }

    fun invalidateStreamCache(streamUrlOrMarker: String?, pageUrl: String?) {
        val key = buildCacheKey(streamUrlOrMarker, pageUrl) ?: return
        streamCache.remove(key)
    }

    fun clearExpiredCache() {
        val now = System.currentTimeMillis()
        streamCache.entries.removeIf { it.value.expiresAtMs <= now }
        endpointCooldownUntil.entries.removeIf { it.value <= now }
    }

    suspend fun resolveFreshStreamUrl(
        streamUrlOrMarker: String?,
        pageUrl: String?
    ): String? = resolveFreshStream(streamUrlOrMarker, pageUrl)?.url

    suspend fun resolveFreshStream(
        streamUrlOrMarker: String?,
        pageUrl: String?
    ): ResolvedStream? = withContext(Dispatchers.IO) {
        clearExpiredCache()

        val rawMarker = streamUrlOrMarker.orEmpty().trim()
        val rawPage = pageUrl.orEmpty().trim()

        if (rawMarker.startsWith("file://") || rawMarker.startsWith("content://")) {
            return@withContext ResolvedStream(rawMarker)
        }
        if (rawMarker.startsWith("http://") || rawMarker.startsWith("https://")) {
            val isExtractorUrl = rawMarker.contains("youtube.com", true) ||
                rawMarker.contains("youtu.be", true) ||
                rawMarker.contains("soundcloud.com", true)
            if (!isExtractorUrl) {
                return@withContext ResolvedStream(rawMarker)
            }
        }

        val cacheKey = buildCacheKey(rawMarker, rawPage)
        val now = System.currentTimeMillis()
        if (cacheKey != null) {
            streamCache[cacheKey]?.let { cached ->
                if (cached.expiresAtMs > now) return@withContext cached.stream
                streamCache.remove(cacheKey)
            }
            inFlightResolves[cacheKey]?.let { return@withContext it.await() }
        }

        val deferred = CompletableDeferred<ResolvedStream?>()
        if (cacheKey != null) {
            val prev = inFlightResolves.putIfAbsent(cacheKey, deferred)
            if (prev != null) return@withContext prev.await()
        }

        try {
            val resolved = performResolve(rawMarker, rawPage)
            if (resolved != null && resolved.url.isNotBlank() && cacheKey != null) {
                streamCache[cacheKey] = CachedStream(
                    stream = resolved,
                    expiresAtMs = System.currentTimeMillis() + streamCacheTtlMs
                )
            }
            deferred.complete(resolved)
            resolved
        } catch (ce: CancellationException) {
            deferred.cancel(ce)
            throw ce
        } catch (_: Throwable) {
            deferred.complete(null)
            null
        } finally {
            if (cacheKey != null) inFlightResolves.remove(cacheKey, deferred)
        }
    }

    suspend fun preparePlayback(
        candidate: SearchTrackCandidate,
        dataSourceFactory: ResolvedStreamDataSourceFactory,
        forceRefresh: Boolean = false
    ): ResolvedStream? {
        if (forceRefresh) {
            dataSourceFactory.clearStream(candidate.streamUrl)
            invalidateStreamCache(candidate.streamUrl, candidate.pageUrl)
        }
        val resolved = resolveFreshStream(candidate.streamUrl, candidate.pageUrl) ?: return null
        dataSourceFactory.registerStream(resolved)
        return resolved
    }

    private suspend fun performResolve(rawMarker: String, rawPage: String): ResolvedStream? {
        val scTarget = when {
            rawMarker.startsWith("sc:") -> rawMarker.removePrefix("sc:").trim()
            rawPage.contains("soundcloud.com", ignoreCase = true) -> rawPage
            rawMarker.contains("soundcloud.com", ignoreCase = true) -> rawMarker
            else -> null
        }
        if (!scTarget.isNullOrBlank()) return resolveSoundCloudViaYtDlp(scTarget)

        val videoId = extractVideoId(rawMarker) ?: extractVideoId(rawPage) ?: return null

        return resolveYouTubeViaYtDlp(videoId)
            ?: resolveYouTubeViaPiped(videoId)?.let { ResolvedStream(it) }
            ?: resolveYouTubeViaInvidious(videoId)?.let { ResolvedStream(it) }
    }

    private fun buildCacheKey(streamUrlOrMarker: String?, pageUrl: String?): String? {
        val marker = streamUrlOrMarker.orEmpty().trim()
        val page = pageUrl.orEmpty().trim()
        if (marker.startsWith("sc:")) return "sc:${marker.removePrefix("sc:").trim()}"
        if (page.contains("soundcloud.com", true)) return "sc:$page"
        val vid = extractVideoId(marker) ?: extractVideoId(page)
        if (vid != null) return "yt:$vid"
        return page.ifBlank { marker }.takeIf { it.isNotBlank() }
    }

    private fun healthyInstances(kind: String, pool: List<String>): List<String> {
        val now = System.currentTimeMillis()
        val healthy = pool.filter { (endpointCooldownUntil["$kind|$it"] ?: 0L) <= now }
        return healthy.ifEmpty { pool }
    }

    private fun recordEndpointSuccess(base: String, kind: String) {
        val key = "$kind|$base"
        endpointFailures.remove(key)
        endpointCooldownUntil.remove(key)
    }

    private fun recordEndpointFailure(
        base: String,
        kind: String,
        cooldownMs: Long = TimeUnit.MINUTES.toMillis(2)
    ) {
        val key = "$kind|$base"
        val count = (endpointFailures[key] ?: 0) + 1
        endpointFailures[key] = count
        if (count >= 2) endpointCooldownUntil[key] = System.currentTimeMillis() + cooldownMs
    }

    private suspend fun resolveSoundCloudViaYtDlp(targetUrl: String): ResolvedStream? =
        withTimeoutOrNull(20_000L) {
            resolveMutex.withLock {
                val formats = listOf("bestaudio[protocol^=http]/bestaudio/best", "bestaudio", "best")
                for ((idx, fmt) in formats.withIndex()) {
                    val stream = executeYtDlpStream(
                        targetUrl = targetUrl,
                        format = fmt,
                        playerClient = null,
                        forceIpv4 = idx == formats.lastIndex,
                        allowJsonFallback = idx == formats.lastIndex
                    )
                    if (stream != null) return@withLock stream
                }
                null
            }
        }

    private suspend fun resolveYouTubeViaYtDlp(videoId: String): ResolvedStream? =
        withTimeoutOrNull(26_000L) {
            resolveMutex.withLock {
                val attempts = listOf(
                    YtDlpAttempt(
                        urlVariant = { "https://www.youtube.com/watch?v=$it" },
                        format = "bestaudio[ext=m4a]/bestaudio[ext=webm]/bestaudio/best",
                        playerClient = "android_vr"
                    ),
                    YtDlpAttempt(
                        urlVariant = { "https://www.youtube.com/watch?v=$it" },
                        format = "bestaudio[ext=m4a]/bestaudio/best",
                        playerClient = "android"
                    ),
                    YtDlpAttempt(
                        urlVariant = { "https://m.youtube.com/watch?v=$it" },
                        format = "bestaudio/best",
                        playerClient = "ios",
                        forceIpv4 = true
                    ),
                    YtDlpAttempt(
                        urlVariant = { "https://www.youtube.com/watch?v=$it" },
                        format = "140/251/250/249/18/best",
                        playerClient = "android",
                        forceIpv4 = true,
                        allowJsonFallback = true
                    )
                )

                for (attempt in attempts) {
                    val stream = executeYtDlpStream(
                        targetUrl = attempt.urlVariant(videoId),
                        format = attempt.format,
                        playerClient = attempt.playerClient,
                        forceIpv4 = attempt.forceIpv4,
                        allowJsonFallback = attempt.allowJsonFallback
                    )
                    if (stream != null) return@withLock stream
                }
                null
            }
        }

    private suspend fun executeYtDlpStream(
        targetUrl: String,
        format: String,
        playerClient: String?,
        forceIpv4: Boolean,
        allowJsonFallback: Boolean
    ): ResolvedStream? = withContext(Dispatchers.IO) {
        val configure: YoutubeDLRequest.() -> Unit = {
            addOption("-f", format)
            addOption("--no-playlist")
            addOption("--no-warnings")
            addOption("--socket-timeout", "10")
            addOption("--retries", "1")
            if (forceIpv4) addOption("-4")
            if (playerClient != null) addOption("--extractor-args", "youtube:player_client=$playerClient")
        }

        val directUrl = runCatching {
            val req = YoutubeDLRequest(targetUrl).apply {
                configure()
                addOption("-g")
            }
            val resp = YoutubeDL.getInstance().execute(req)
            resp.out.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            null
        }
        if (!directUrl.isNullOrBlank()) {
            return@withContext ResolvedStream(
                url = directUrl,
                headers = mapOf("User-Agent" to "com.google.android.youtube/19.29.37 (Linux; U; Android 14)")
            )
        }
        if (!allowJsonFallback) return@withContext null

        runCatching {
            val req = YoutubeDLRequest(targetUrl).apply {
                configure()
                addOption("--dump-single-json")
            }
            val resp = YoutubeDL.getInstance().execute(req)
            extractBestStreamFromYtDlpJson(resp.out)
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            null
        }
    }

    private fun extractBestStreamFromYtDlpJson(rawOut: String): ResolvedStream? = runCatching {
        val jsonLine = rawOut.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("{") }
            ?: return null
        val obj = JSONObject(jsonLine)
        val headers = extractHeaders(obj.optJSONObject("http_headers"))

        val directUrl = obj.optString("url")
        if (directUrl.startsWith("http")) {
            return ResolvedStream(directUrl, headers, obj.optString("mime_type").ifBlank { null })
        }

        val formats = obj.optJSONArray("formats") ?: return null
        var bestUrl: String? = null
        var bestHeaders: Map<String, String> = headers
        var bestMime: String? = null
        var bestScore = -1
        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val url = f.optString("url")
            if (!url.startsWith("http")) continue
            val protocol = f.optString("protocol")
            if (protocol.contains("m3u8_native") || protocol.contains("http_dash_segments")) continue
            val vcodec = f.optString("vcodec")
            val acodec = f.optString("acodec")
            val ext = f.optString("ext")
            val abr = f.optDouble("abr", f.optDouble("tbr", 0.0)).toInt()
            var score = abr
            if (vcodec == "none" && acodec != "none") score += 600
            if (ext == "m4a" || ext == "mp4") score += 160
            if (score > bestScore) {
                bestScore = score
                bestUrl = url
                bestHeaders = extractHeaders(f.optJSONObject("http_headers")).ifEmpty { headers }
                bestMime = f.optString("mime_type").ifBlank { null }
            }
        }
        bestUrl?.let { ResolvedStream(it, bestHeaders, bestMime) }
    }.getOrNull()

    private fun extractHeaders(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = linkedMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k)
            if (k.isNotBlank() && v.isNotBlank()) out[k] = v
        }
        return out
    }

    private fun resolveYouTubeViaPiped(videoId: String): String? {
        for (base in healthyInstances("streams", pipedInstances)) {
            val raw = getTextForEndpoint(base, "streams", "$base/streams/$videoId") ?: continue
            val direct = parseBestAudioFromPiped(raw)
            if (!direct.isNullOrBlank()) return direct
            recordEndpointFailure(base, "streams")
        }
        return null
    }

    private fun resolveYouTubeViaInvidious(videoId: String): String? {
        for (base in healthyInstances("inv_streams", invidiousInstances)) {
            val raw = getTextForEndpoint(base, "inv_streams", "$base/api/v1/videos/$videoId") ?: continue
            val direct = parseBestAudioFromInvidious(raw)
            if (!direct.isNullOrBlank()) return direct
            recordEndpointFailure(base, "inv_streams")
        }
        return null
    }

    private suspend fun searchYouTube(
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> {
        val ytDlp = searchYouTubeViaYtDlp(query, errors)
        if (ytDlp.isNotEmpty()) return ytDlp
        return searchYouTubeViaPiped(query, errors)
    }

    private fun searchYouTubeViaPiped(
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        for (base in healthyInstances("search", pipedInstances)) {
            val raw = getTextForEndpoint(base, "search", "$base/search?q=$encoded&filter=music_songs", errors) ?: continue
            val tracks = parsePipedSearch(raw)
            if (tracks.isNotEmpty()) return tracks
            recordEndpointFailure(base, "search")
        }
        return emptyList()
    }

    private suspend fun searchYouTubeViaYtDlp(
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> =
        withTimeoutOrNull(14_000L) {
            ytSearchMutex.withLock {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val req = YoutubeDLRequest("ytsearch12:$query").apply {
                            addOption("--dump-json")
                            addOption("--no-playlist")
                            addOption("--skip-download")
                            addOption("--flat-playlist")
                            addOption("--no-warnings")
                            addOption("--socket-timeout", "10")
                        }
                        val resp = YoutubeDL.getInstance().execute(req)
                        resp.out.lineSequence()
                            .map { it.trim() }
                            .filter { it.startsWith("{") }
                            .mapNotNull { line ->
                                runCatching {
                                    val obj = JSONObject(line)
                                    val videoId = obj.optString("id").takeIf { videoIdRegex.matches(it) }
                                        ?: extractVideoId(obj.optString("url"))
                                        ?: return@runCatching null
                                    val title = obj.optString("title", "Без названия").trim()
                                    val artist = obj.optString("uploader")
                                        .ifBlank { obj.optString("channel", "YouTube Music") }
                                        .trim()
                                    val durationSec = obj.optDouble("duration", 0.0).toLong().coerceAtLeast(0L)
                                    val thumbs = obj.optJSONArray("thumbnails")
                                    val thumb = thumbs?.optJSONObject(thumbs.length() - 1)?.optString("url")?.ifBlank { null }
                                        ?: thumbs?.optJSONObject(0)?.optString("url")?.ifBlank { null }
                                        ?: obj.optString("thumbnail").ifBlank { null }
                                    SearchTrackCandidate(
                                        title = title,
                                        artist = artist,
                                        genre = "Без жанра",
                                        durationMs = durationSec * 1000L,
                                        source = "YT",
                                        streamUrl = "yt:$videoId",
                                        pageUrl = "https://www.youtube.com/watch?v=$videoId",
                                        artworkUrl = thumb,
                                        bitrateKbps = 160,
                                        isFullStream = true
                                    )
                                }.getOrNull()
                            }
                            .toList()
                    }.getOrElse { e ->
                        if (e is CancellationException) throw e
                        errors += "YT: ${e.javaClass.simpleName}"
                        emptyList()
                    }
                }
            }
        } ?: emptyList()

    private suspend fun searchSoundCloudViaYtDlp(
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> =
        withTimeoutOrNull(14_000L) {
            scSearchMutex.withLock {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val req = YoutubeDLRequest("scsearch8:$query").apply {
                            addOption("--dump-json")
                            addOption("--no-playlist")
                            addOption("--skip-download")
                            addOption("--no-warnings")
                            addOption("--socket-timeout", "10")
                        }
                        val resp = YoutubeDL.getInstance().execute(req)
                        resp.out.lineSequence()
                            .map { it.trim() }
                            .filter { it.startsWith("{") }
                            .mapNotNull { line ->
                                runCatching {
                                    val obj = JSONObject(line)
                                    val webpage = obj.optString("webpage_url")
                                        .ifBlank { obj.optString("original_url") }
                                        .ifBlank { obj.optString("url") }
                                    if (!webpage.startsWith("http")) return@runCatching null
                                    val title = obj.optString("title", "Без названия").trim()
                                    val artist = obj.optString("uploader")
                                        .ifBlank { obj.optString("artist", "SoundCloud") }
                                        .trim()
                                    val durationSec = obj.optDouble("duration", 0.0).toLong().coerceAtLeast(0L)
                                    val thumb = obj.optString("thumbnail").ifBlank { null }
                                    SearchTrackCandidate(
                                        title = title,
                                        artist = artist,
                                        genre = "Без жанра",
                                        durationMs = durationSec * 1000L,
                                        source = "SC",
                                        streamUrl = "sc:$webpage",
                                        pageUrl = webpage,
                                        artworkUrl = thumb,
                                        bitrateKbps = 128,
                                        isFullStream = true
                                    )
                                }.getOrNull()
                            }
                            .toList()
                    }.getOrElse { e ->
                        if (e is CancellationException) throw e
                        errors += "SC: ${e.javaClass.simpleName}"
                        emptyList()
                    }
                }
            }
        } ?: emptyList()

    private fun parsePipedSearch(raw: String): List<SearchTrackCandidate> = runCatching {
        val trimmed = raw.trimStart()
        if (!trimmed.startsWith("{")) return emptyList()
        val root = JSONObject(trimmed)
        val items = root.optJSONArray("items") ?: JSONArray()
        buildList {
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                val videoId = extractVideoId(obj.optString("url")) ?: continue
                val title = obj.optString("title", "Без названия").trim()
                val artist = obj.optString("uploaderName", "YouTube Music").trim()
                val durationSec = obj.optDouble("duration", 0.0).toLong().coerceAtLeast(0L)
                val thumb = obj.optString("thumbnail").ifBlank { null }
                add(
                    SearchTrackCandidate(
                        title = title,
                        artist = artist,
                        genre = "Без жанра",
                        durationMs = durationSec * 1000L,
                        source = "YT",
                        streamUrl = "yt:$videoId",
                        pageUrl = "https://www.youtube.com/watch?v=$videoId",
                        artworkUrl = thumb,
                        bitrateKbps = 160,
                        isFullStream = true
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun parseBestAudioFromPiped(raw: String): String? = runCatching {
        val trimmed = raw.trimStart()
        if (!trimmed.startsWith("{")) return null
        val root = JSONObject(trimmed)
        val streams = root.optJSONArray("audioStreams") ?: return null
        var bestUrl: String? = null
        var bestScore = -1
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val url = s.optString("url")
            if (!url.startsWith("http")) continue
            val bitrate = s.optInt("bitrate", 0)
            val mime = s.optString("mimeType")
            var score = bitrate
            if (mime.contains("mp4", true) || mime.contains("m4a", true)) score += 400
            if (mime.contains("webm", true) || mime.contains("opus", true)) score += 200
            if (score > bestScore) {
                bestScore = score
                bestUrl = url
            }
        }
        bestUrl
    }.getOrNull()

    private fun parseBestAudioFromInvidious(raw: String): String? = runCatching {
        val trimmed = raw.trimStart()
        if (!trimmed.startsWith("{")) return null
        val root = JSONObject(trimmed)
        val formats = root.optJSONArray("adaptiveFormats") ?: return null
        var bestUrl: String? = null
        var bestScore = -1
        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val mime = f.optString("type")
            if (!mime.startsWith("audio/", ignoreCase = true)) continue
            val url = f.optString("url")
            if (!url.startsWith("http")) continue
            val bitrate = f.optInt("bitrate", 0) / 1000
            var score = bitrate
            if (mime.contains("mp4", true)) score += 400
            if (score > bestScore) {
                bestScore = score
                bestUrl = url
            }
        }
        bestUrl
    }.getOrNull()

    private fun extractVideoId(input: String): String? {
        val s = input.trim()
        if (s.startsWith("yt:")) {
            val id = s.removePrefix("yt:").trim()
            return id.takeIf { videoIdRegex.matches(it) }
        }
        watchParamRegex.find(s)?.groupValues?.get(1)?.let { return it }
        shortUrlRegex.find(s)?.groupValues?.get(1)?.let { return it }
        shortsPathRegex.find(s)?.groupValues?.get(1)?.let { return it }
        return if (videoIdRegex.matches(s)) s else null
    }

    private fun searchCustomFeed(
        feedUrl: String,
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> = runCatching {
        val raw = getText(feedUrl, errors)?.trim() ?: return emptyList()
        if (raw.startsWith("<!DOCTYPE", true) || raw.startsWith("<html", true)) {
            errors += "CUSTOM фид вернул HTML"
            return emptyList()
        }
        val items = when {
            raw.startsWith("[") -> parseJsonTracks(JSONArray(raw))
            raw.startsWith("{") -> parseJsonTracks(JSONObject(raw).optJSONArray("tracks") ?: JSONArray())
            else -> parseM3uTracks(raw, feedUrl)
        }
        items.filter { it.title.contains(query, true) || it.artist.contains(query, true) }
    }.getOrDefault(emptyList())

    private fun parseJsonTracks(arr: JSONArray): List<SearchTrackCandidate> {
        val out = mutableListOf<SearchTrackCandidate>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = obj.optString("url").ifBlank { obj.optString("streamUrl") }
            if (url.isBlank()) continue
            out += SearchTrackCandidate(
                title = obj.optString("title", "Без названия"),
                artist = obj.optString("artist", "Свой каталог"),
                genre = obj.optString("genre", "Без жанра"),
                durationMs = obj.optLong("durationMs", 0L),
                source = "CUSTOM",
                streamUrl = url,
                pageUrl = obj.optString("pageUrl").ifBlank { null },
                artworkUrl = obj.optString("artworkUrl").ifBlank { null },
                bitrateKbps = obj.optInt("bitrateKbps", 320),
                isFullStream = true
            )
        }
        return out
    }

    private fun parseM3uTracks(raw: String, baseFeedUrl: String): List<SearchTrackCandidate> {
        val baseUri = runCatching { URI(baseFeedUrl) }.getOrNull()
        val lines = raw.lines().map { it.trim() }
        val out = mutableListOf<SearchTrackCandidate>()
        var pendingDurationMs = 0L
        var pendingArtist = "Свой список"
        var pendingTitle: String? = null

        lines.forEachIndexed { idx, line ->
            if (line.isEmpty()) return@forEachIndexed
            if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                val meta = line.substringAfter(":", "")
                val secStr = meta.substringBefore(",", "").substringBefore(" ").trim()
                pendingDurationMs = (secStr.toDoubleOrNull()?.toLong() ?: 0L).coerceAtLeast(0L) * 1000L
                val titlePart = meta.substringAfter(",", "").trim()
                if (titlePart.isNotEmpty()) {
                    if (" - " in titlePart) {
                        pendingArtist = titlePart.substringBefore(" - ").trim().ifBlank { "Свой список" }
                        pendingTitle = titlePart.substringAfter(" - ").trim().ifBlank { null }
                    } else {
                        pendingTitle = titlePart
                    }
                }
                return@forEachIndexed
            }
            if (line.startsWith("#")) return@forEachIndexed

            val resolvedUrl = if (line.startsWith("http://", true) || line.startsWith("https://", true)) {
                line
            } else {
                runCatching { baseUri?.resolve(line)?.toString() }.getOrNull() ?: line
            }
            val fileName = resolvedUrl.substringAfterLast('/').substringBefore('?').substringBeforeLast('.')
            val cleanName = runCatching { URLDecoder.decode(fileName, "UTF-8") }.getOrDefault(fileName)
                .replace('_', ' ').trim()
            out += SearchTrackCandidate(
                title = pendingTitle ?: cleanName.ifBlank { "Трек ${idx + 1}" },
                artist = pendingArtist,
                genre = "Без жанра",
                durationMs = pendingDurationMs,
                source = "CUSTOM",
                streamUrl = resolvedUrl,
                artworkUrl = null,
                bitrateKbps = 256,
                isFullStream = true
            )
            pendingDurationMs = 0L
            pendingArtist = "Свой список"
            pendingTitle = null
        }
        return out
    }

    private fun toFileUri(pathOrUri: String): String {
        val p = pathOrUri.trim()
        return when {
            p.startsWith("file://") || p.startsWith("content://") -> p
            p.startsWith("/") -> "file://$p"
            else -> "file:///$p"
        }
    }

    private fun TrackEntity.toCandidate(): SearchTrackCandidate {
        val fileRef = localFilePath?.takeIf { it.isNotBlank() }?.let(::toFileUri)
        val effectiveUrl = fileRef ?: streamUrl?.takeIf { it.isNotBlank() } ?: uri?.takeIf { it.isNotBlank() }
        return SearchTrackCandidate(
            title = title,
            artist = artist,
            genre = genre,
            durationMs = durationMs,
            source = if (isDownloaded) "OFFLINE" else source,
            streamUrl = effectiveUrl,
            pageUrl = pageUrl,
            artworkUrl = artworkUrl,
            bitrateKbps = if (isDownloaded || source == "LOCAL") 320 else bitrateKbps,
            isFullStream = true,
            isLocalOrDownloaded = isDownloaded || source == "LOCAL",
            localUri = fileRef ?: uri,
            scoreBonus = score + (if (liked) 3 else 0)
        )
    }

    private fun getTextForEndpoint(
        base: String,
        kind: String,
        url: String,
        errors: MutableList<String>? = null
    ): String? {
        val body = getText(url, errors)
        if (body == null) recordEndpointFailure(base, kind) else recordEndpointSuccess(base, kind)
        return body
    }

    private fun getText(url: String, errors: MutableList<String>? = null): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) KLUCH")
            .header("Accept", "application/json,text/plain,*/*")
            .build()
        client.newCall(req).execute().use { resp ->
            val host = url.substringAfter("://").substringBefore('/')
            if (!resp.isSuccessful) {
                errors?.add("$host: HTTP ${resp.code}")
                return@use null
            }
            val body = resp.body ?: return@use null
            val bytes = body.bytes()
            if (bytes.size > maxCustomFeedBytes) {
                errors?.add("$host: ответ слишком большой")
                return@use null
            }
            bytes.toString(Charsets.UTF_8)
        }
    }.getOrElse { e ->
        if (e is CancellationException) throw e
        errors?.add("${url.substringAfter("://").substringBefore('/')}: ${e.javaClass.simpleName}")
        null
    }

    fun deduplicateBest(items: List<SearchTrackCandidate>): List<SearchTrackCandidate> =
        items
            .filter { it.isFullStream && !it.streamUrl.isNullOrBlank() }
            .groupBy { normalizeKey(it.artist, it.title) }
            .values
            .mapNotNull { group -> group.maxByOrNull { qualityScore(it) } }
            .sortedByDescending { qualityScore(it) }

    private fun qualityScore(item: SearchTrackCandidate): Int {
        var s = item.scoreBonus * 10 + item.bitrateKbps
        if (item.isLocalOrDownloaded) s += 10_000
        if (item.source == "CUSTOM") s += 4_000
        if (item.source == "YT") s += 3_000
        if (item.source == "SC") s += 2_800
        if (!item.artworkUrl.isNullOrBlank()) s += 50
        if (item.durationMs >= 60_000L) s += 100
        else if (item.durationMs == 0L) s -= 25
        return s
    }

    private fun normalizeKey(artist: String, title: String): String {
        val versionTag = versionTagRegex.find("$artist $title")?.value?.lowercase().orEmpty()
        fun clean(v: String) = v.lowercase()
            .replace(Regex("\\(.*?\\)|\\[.*?\\]"), " ")
            .replace(Regex("\\b(feat\\.?|ft\\.?|official|audio|video)\\b"), " ")
            .replace(Regex("[^a-zа-яё0-9]+"), " ")
            .trim()
        return "${clean(artist)}|${clean(title)}|$versionTag"
    }
}
