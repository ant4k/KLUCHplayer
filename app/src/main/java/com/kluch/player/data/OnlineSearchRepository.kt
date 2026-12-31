package com.kluch.player.data

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class OnlineSearchRepository(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(11, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
) {
    private data class Endpoint(val piped: Boolean, val base: String) {
        val label: String
            get() = (if (piped) "Piped " else "Inv ") + base.substringAfter("://")
    }

    private data class Reply(val code: Int, val body: String?, val error: String?)

    private data class Stream(val url: String, val label: String, val score: Int, val hls: Boolean = false)

    private val apiClient: OkHttpClient = client.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val userAgent = "KLUCH/1.0 (Android)"
    private val instanceListUrl = "https://piped-instances.kavin.rocks/"

    private val pipedInstances = listOf(
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.adminforge.de",
        "https://api.piped.private.coffee",
        "https://pipedapi.leptons.xyz",
        "https://pipedapi.nosebs.ru",
        "https://piped-api.privacy.com.de",
        "https://api.piped.yt",
        "https://pipedapi.drgns.space"
    )

    private val invidiousInstances = listOf(
        "https://yewtu.be",
        "https://yewtu.eu",
        "https://yewtu.xyz",
        "https://yewtu.space",
        "https://yewtu.pussthecat.org",
        "https://yewtu.wizardk.xyz",
        "https://inv.riverside.rocks",
        "https://yewtu.nicode.club",
        "https://yewtu.gitlab.io",
        "https://yewtu.greyh.at",
        "https://yewtu.fdn.fr",
        "https://yewtu.lemnoslife.com",
        "https://inv.nadeko.net",
        "https://invidious.nerdvpn.de",
        "https://yt.chocolatemoo53.com",
        "https://invidious.tiekoetter.com"
    )

    @Volatile
    private var discoveredPiped: List<String> = emptyList()

    @Volatile
    private var nextDiscoveryAt = 0L

    private val cooldownUntil = ConcurrentHashMap<String, Long>()
    private val failureCount = ConcurrentHashMap<String, Int>()
    private val latencyMs = ConcurrentHashMap<String, Long>()
    private val streamCache = ConcurrentHashMap<String, Pair<String, Long>>()
    private val searchGate = Semaphore(2)
    private val resolveGate = Semaphore(1)

    private val videoIdRegex = Regex("[a-zA-Z0-9_-]{11}")
    private val videoLinkRegex = Regex("(?:[?&]v=|youtu\\.be/|/shorts/|/embed/|/live/)([a-zA-Z0-9_-]{11})")
    private val expireRegex = Regex("[?&/]expires?[=/](\\d{10})", RegexOption.IGNORE_CASE)
    private val bracketRegex = Regex("\\(.*?\\)|\\[.*?\\]")
    private val noiseRegex = Regex("(?<![\\p{L}\\p{N}])(feat|ft|official|audio|video|lyrics)(?![\\p{L}\\p{N}])")
    private val separatorRegex = Regex("[^\\p{L}\\p{N}]+")
    private val versionRegex = Regex(
        "(?<![\\p{L}\\p{N}])(remix|live|acoustic|cover|slowed|sped up|instrumental|nightcore|ремикс|кавер)(?![\\p{L}\\p{N}])"
    )

    @Volatile
    var lastDebugTrace: String = "Ожидание запроса"
        private set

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
            lastDebugTrace = "Локальный список: ${dedup.size}"
            return@coroutineScope SearchBatchResult(
                tracks = dedup,
                status = SourceStatusReport(
                    activeSources = if (dedup.isNotEmpty()) listOf("LOCAL") else emptyList()
                )
            )
        }

        val errors = Collections.synchronizedList(mutableListOf<String>())
        val trace = Collections.synchronizedList(mutableListOf<String>())
        val started = System.currentTimeMillis()

        val customDeferred = async(Dispatchers.IO) {
            if (customFeedUrl.isBlank()) {
                emptyList<SearchTrackCandidate>()
            } else {
                withTimeoutOrNull(8_000L) { searchCustomFeed(customFeedUrl.trim(), q, errors) }
                    ?: run {
                        errors += "CUSTOM: timeout"
                        emptyList<SearchTrackCandidate>()
                    }
            }
        }
        val ytDeferred = async(Dispatchers.IO) { searchYouTube(q, errors, trace) }
        val scDeferred = async(Dispatchers.IO) {
            if (soundcloudEnabled) searchSoundCloud(q, errors, trace) else emptyList()
        }

        val custom = customDeferred.await()
        val yt = ytDeferred.await()
        val sc = if (yt.isEmpty() && custom.isEmpty()) {
            scDeferred.await()
        } else {
            withTimeoutOrNull((8_000L - (System.currentTimeMillis() - started)).coerceAtLeast(500L)) {
                scDeferred.await()
            } ?: run {
                scDeferred.cancel()
                trace += "yt-dlp SC: не дождались, отдаём готовое"
                emptyList()
            }
        }

        if (soundcloudEnabled && sc.isEmpty()) errors += "SC: ничего не найдено"

        val combined = (localMatches + custom + yt + sc)
            .filter { it.isFullStream && !it.streamUrl.isNullOrBlank() }
            .filter { !skipUnder60 || it.durationMs == 0L || it.durationMs >= 60_000L }

        val dedup = deduplicateBest(combined)
        val active = buildList {
            if (yt.isNotEmpty()) add("YT")
            if (sc.isNotEmpty()) add("SC")
            if (custom.isNotEmpty()) add("CUSTOM")
            if (localMatches.isNotEmpty()) add("LOCAL")
        }
        val errorText = errors.toList().distinct()

        publishTrace(
            "q=\"$q\" found=${dedup.size} (YT=${yt.size}, SC=${sc.size}, CUSTOM=${custom.size}, LOCAL=${localMatches.size}) ${System.currentTimeMillis() - started}ms",
            trace + errorText.map { "ERR $it" }
        )

        SearchBatchResult(
            tracks = dedup,
            status = SourceStatusReport(
                activeSources = active,
                lastError = if (dedup.isEmpty()) errorText.joinToString(" • ").ifBlank { "Ничего не найдено" } else ""
            )
        )
    }

    suspend fun resolveFreshStreamUrl(
        streamUrlOrMarker: String?,
        pageUrl: String?
    ): String? = withContext(Dispatchers.IO) {
        val marker = streamUrlOrMarker.orEmpty().trim()
        val page = pageUrl.orEmpty().trim()

        if (marker.startsWith("file://") || marker.startsWith("content://")) {
            lastDebugTrace = "STREAM OK: local"
            return@withContext marker
        }

        val soundCloud = when {
            marker.startsWith("sc:") -> marker.removePrefix("sc:").trim()
            isSoundCloudPage(marker) -> marker
            isSoundCloudPage(page) -> page
            else -> ""
        }.ifEmpty { null }
        val videoId = if (soundCloud != null) null else extractVideoId(marker) ?: extractVideoId(page)

        val direct = isWeb(marker) && !isYouTubePage(marker) && !isSoundCloudPage(marker)
        val refreshable = soundCloud != null || videoId != null

        if (direct && !(refreshable && isTemporary(marker))) {
            lastDebugTrace = "STREAM OK: direct"
            return@withContext marker
        }
        if (!refreshable) {
            lastDebugTrace = "STREAM FAIL: нет videoId и ссылки SoundCloud"
            return@withContext null
        }

        val key = soundCloud?.let { "sc:$it" } ?: "yt:$videoId"
        streamCache[key]?.let { (url, expiresAt) ->
            if (url != marker && System.currentTimeMillis() < expiresAt && probe(url)) {
                lastDebugTrace = "STREAM OK: cache ($key)"
                return@withContext url
            }
            streamCache.remove(key)
        }

        val trace = Collections.synchronizedList(mutableListOf<String>())
        val started = System.currentTimeMillis()
        val stream = withTimeoutOrNull(32_000L) {
            if (soundCloud != null) {
                resolveViaYtDlp(soundCloud, "SC", listOf(null), trace)
            } else {
                resolveYouTube(videoId.orEmpty(), trace)
            }
        }
        val took = System.currentTimeMillis() - started

        if (stream != null) {
            if (streamCache.size > 200) streamCache.clear()
            streamCache[key] = stream.url to expiryOf(stream.url)
            publishTrace("STREAM OK: ${stream.label} ($key) ${took}ms", trace)
            return@withContext stream.url
        }
        if (direct && probe(marker)) {
            publishTrace("STREAM OK: прежняя ссылка ещё жива ($key) ${took}ms", trace)
            return@withContext marker
        }
        publishTrace("STREAM FAIL: $key ${took}ms", trace)
        null
    }

    private fun publishTrace(head: String, lines: List<String>) {
        lastDebugTrace = (listOf(head) + lines.toList().takeLast(16)).joinToString("\n")
    }

    private suspend fun <T : Any> race(
        count: Int,
        staggerMs: Long,
        attempt: suspend (Int) -> T?
    ): T? = coroutineScope {
        val results = Channel<T?>(Channel.UNLIMITED)
        val jobs = List(count) { index ->
            launch {
                var value: T? = null
                try {
                    delay(index * staggerMs)
                    value = attempt(index)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    value = null
                }
                results.send(value)
            }
        }
        var winner: T? = null
        var remaining = count
        while (winner == null && remaining > 0) {
            winner = results.receive()
            remaining--
        }
        jobs.forEach { it.cancel() }
        results.cancel()
        winner
    }

    private suspend fun <T> await(
        http: OkHttpClient,
        request: Request,
        failure: (Exception) -> T,
        success: (Response) -> T
    ): T = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resume(failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                val value = try {
                    response.use(success)
                } catch (e: Exception) {
                    failure(e)
                }
                if (continuation.isActive) continuation.resume(value)
            }
        })
    }

    private fun buildRequest(url: String): Request.Builder? = runCatching {
        Request.Builder().url(url).header("User-Agent", userAgent)
    }.getOrNull()

    private suspend fun fetch(url: String, http: OkHttpClient = apiClient): Reply {
        val request = buildRequest(url)?.header("Accept", "application/json,text/plain,*/*")?.build()
            ?: return Reply(0, null, "плохой URL")
        return await(
            http,
            request,
            failure = { Reply(0, null, "${it.javaClass.simpleName} ${it.message.orEmpty().take(40)}".trim()) },
            success = {
                if (it.isSuccessful) Reply(it.code, it.body?.string(), null) else Reply(it.code, null, "HTTP ${it.code}")
            }
        )
    }

    private suspend fun probe(url: String): Boolean {
        val request = buildRequest(url)?.header("Range", "bytes=0-1")?.build() ?: return false
        return withTimeoutOrNull(5_000L) {
            await(
                apiClient,
                request,
                failure = { false },
                success = {
                    val type = it.header("Content-Type").orEmpty().lowercase()
                    (it.isSuccessful || it.code == 206) &&
                        !type.startsWith("text/html") &&
                        !type.startsWith("application/json") &&
                        !type.startsWith("application/vnd.yt-ump")
                }
            )
        } ?: false
    }

    private fun refreshPipedInstances() {
        val now = System.currentTimeMillis()
        if (now < nextDiscoveryAt) return
        nextDiscoveryAt = now + TimeUnit.MINUTES.toMillis(10)
        val request = buildRequest(instanceListUrl)?.build() ?: return
        apiClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit

            override fun onResponse(call: Call, response: Response) {
                runCatching {
                    response.use { reply ->
                        if (!reply.isSuccessful) return@use
                        val found = JSONArray(reply.body?.string().orEmpty()).objects()
                            .map { it.text("api_url").trimEnd('/') }
                            .filter { it.startsWith("https://") }
                            .take(20)
                        if (found.isNotEmpty()) {
                            discoveredPiped = found
                            nextDiscoveryAt = System.currentTimeMillis() + TimeUnit.HOURS.toMillis(6)
                        }
                    }
                }
            }
        })
    }

    private fun rank(kind: String): List<Endpoint> {
        val now = System.currentTimeMillis()
        val pool = (pipedInstances + discoveredPiped).distinct().map { Endpoint(true, it) } +
            invidiousInstances.map { Endpoint(false, it) }
        val scored = pool.map { endpoint ->
            val key = "$kind|${endpoint.base}"
            Triple(endpoint, cooldownUntil[key] ?: 0L, latencyMs[key] ?: if (endpoint.piped) 1_500L else 2_000L)
        }
        val healthy = scored.filter { it.second <= now }.sortedBy { it.third }
        if (healthy.isEmpty()) return scored.sortedBy { it.second }.take(4).map { it.first }
        return (healthy.filter { it.first.piped }.take(8) + healthy.filter { !it.first.piped }.take(4))
            .sortedBy { it.third }
            .map { it.first }
    }

    private fun penalize(key: String, code: Int) {
        if (code == 400 || code == 404) return
        val count = ((failureCount[key] ?: 0) + 1).coerceAtMost(5)
        failureCount[key] = count
        val step = if (code == 403 || code == 429) TimeUnit.MINUTES.toMillis(5) else TimeUnit.SECONDS.toMillis(45)
        val pause = (step * (1L shl (count - 1))).coerceAtMost(TimeUnit.MINUTES.toMillis(30))
        cooldownUntil[key] = System.currentTimeMillis() + pause
    }

    private suspend fun <T : Any> requestEndpoint(
        kind: String,
        endpoint: Endpoint,
        url: String,
        trace: MutableList<String>,
        parse: (String) -> T?
    ): T? {
        val key = "$kind|${endpoint.base}"
        val started = System.currentTimeMillis()
        val reply = fetch(url)
        val took = System.currentTimeMillis() - started
        val body = reply.body?.trimStart()
        if (body != null && (body.startsWith("{") || body.startsWith("["))) {
            val value = parse(body)
            if (value != null) {
                failureCount.remove(key)
                cooldownUntil.remove(key)
                latencyMs[key] = took
                trace += "${endpoint.label}: OK ${took}ms"
                return value
            } else {
                latencyMs[key] = took + 3_000L
                trace += "${endpoint.label}: HTTP ${reply.code}, пусто ${took}ms"
            }
            return null
        }
        penalize(key, reply.code)
        trace += "${endpoint.label}: ${reply.error ?: "HTTP ${reply.code}, не JSON"} ${took}ms"
        return null
    }

    private suspend fun searchYouTube(
        query: String,
        errors: MutableList<String>,
        trace: MutableList<String>
    ): List<SearchTrackCandidate> {
        refreshPipedInstances()
        val encoded = URLEncoder.encode(query, "UTF-8")
        val endpoints = rank("search")
        val found = withTimeoutOrNull(17_000L) {
            race(endpoints.size + 1, 120L) { index ->
                val endpoint = endpoints.getOrNull(index)
                if (endpoint == null) {
                    delay(1_500L)
                    searchYouTubeViaYtDlp(query, trace).ifEmpty { null }
                } else {
                    val url = if (endpoint.piped) {
                        "${endpoint.base}/search?q=$encoded&filter=music_songs"
                    } else {
                        "${endpoint.base}/api/v1/search?q=$encoded&type=video"
                    }
                    requestEndpoint("search", endpoint, url, trace) { body ->
                        val tracks = if (endpoint.piped) {
                            parsePipedSearch(body)
                        } else {
                            parseInvidiousSearch(body, endpoint.base)
                        }
                        tracks.ifEmpty { null }
                    }
                }
            }
        }
        if (found == null) errors += "YT: Piped, Invidious и yt-dlp не дали результата"
        return found.orEmpty()
    }

    private fun ytDlpRequest(target: String): YoutubeDLRequest {
        val request = YoutubeDLRequest(target)
        request.addOption("--no-warnings")
        request.addOption("--no-playlist")
        request.addOption("--socket-timeout", "8")
        request.addOption("--retries", "1")
        request.addOption("--extractor-retries", "1")
        System.getProperty("java.io.tmpdir")?.let {
            request.addOption("--cache-dir", File(it, "yt-dlp").absolutePath)
        }
        return request
    }

    private suspend fun runYtDlp(
        gate: Semaphore,
        label: String,
        timeoutMs: Long,
        request: YoutubeDLRequest,
        trace: MutableList<String>
    ): String? = gate.withPermit {
        try {
            val out = withTimeoutOrNull(timeoutMs) {
                runInterruptible(Dispatchers.IO) { YoutubeDL.getInstance().execute(request).out }
            }
            if (out == null) trace += "$label: timeout ${timeoutMs / 1000}s"
            return out
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            trace += "$label: ${describe(e)}"
            null
        }
    }

    private fun describe(error: Throwable): String {
        val lines = error.message.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }
        val reason = lines.firstOrNull { it.startsWith("ERROR") } ?: lines.lastOrNull().orEmpty()
        return "${error.javaClass.simpleName} ${reason.take(140)}".trim()
    }

    private suspend fun searchYouTubeViaYtDlp(
        query: String,
        trace: MutableList<String>
    ): List<SearchTrackCandidate> {
        val request = ytDlpRequest("ytsearch10:$query")
        request.addOption("--dump-json")
        request.addOption("--flat-playlist")
        request.addOption("--ignore-errors")
        val out = runYtDlp(searchGate, "yt-dlp YT", 12_000L, request, trace) ?: return emptyList()
        val tracks = jsonLines(out).mapNotNull { item ->
            val videoId = item.text("id").takeIf { videoIdRegex.matches(it) }
                ?: extractVideoId(item.text("url"))
                ?: return@mapNotNull null
            if (item.text("live_status") == "is_live") return@mapNotNull null
            youtubeCandidate(
                videoId,
                item.text("title"),
                item.text("uploader").ifEmpty { item.text("channel") },
                item.optLong("duration", 0L),
                thumbnailOf(item)
            )
        }
        trace += "yt-dlp YT: ${tracks.size}"
        return tracks
    }

    private suspend fun searchSoundCloud(
        query: String,
        errors: MutableList<String>,
        trace: MutableList<String>
    ): List<SearchTrackCandidate> {
        val request = ytDlpRequest("scsearch10:$query")
        request.addOption("--dump-json")
        request.addOption("--flat-playlist")
        request.addOption("--ignore-errors")
        val out = runYtDlp(searchGate, "yt-dlp SC", 14_000L, request, trace)
        if (out == null) {
            errors += "SC: yt-dlp не ответил"
            return emptyList()
        }
        val tracks = jsonLines(out).mapNotNull { item ->
            val page = item.text("webpage_url").ifEmpty { item.text("url") }
            if (!isWeb(page)) return@mapNotNull null
            SearchTrackCandidate(
                title = item.text("title").ifEmpty { "Без названия" },
                artist = item.text("uploader").ifEmpty { "SoundCloud" },
                genre = "Без жанра",
                durationMs = item.optLong("duration", 0L) * 1000L,
                source = "SC",
                streamUrl = "sc:$page",
                pageUrl = page,
                artworkUrl = thumbnailOf(item),
                bitrateKbps = 128,
                isFullStream = true
            )
        }
        if (tracks.isEmpty()) errors += "SC: ничего не найдено"
        trace += "yt-dlp SC: ${tracks.size}"
        return tracks
    }

    private fun youtubeCandidate(
        videoId: String,
        title: String,
        artist: String,
        seconds: Long,
        artwork: String?
    ) = SearchTrackCandidate(
        title = title.ifBlank { "Без названия" },
        artist = artist.removeSuffix(" - Topic").ifBlank { "YouTube" },
        genre = "Без жанра",
        durationMs = seconds.coerceAtLeast(0L) * 1000L,
        source = "YT",
        streamUrl = "yt:$videoId",
        pageUrl = "https://www.youtube.com/watch?v=$videoId",
        artworkUrl = artwork,
        bitrateKbps = 160,
        isFullStream = true
    )

    private fun parsePipedSearch(raw: String): List<SearchTrackCandidate> = runCatching {
        JSONObject(raw).optJSONArray("items").objects().mapNotNull { item ->
            val videoId = extractVideoId(item.text("url")) ?: return@mapNotNull null
            val seconds = item.optLong("duration", 0L)
            if (seconds < 0L) return@mapNotNull null
            youtubeCandidate(
                videoId,
                item.text("title"),
                item.text("uploaderName"),
                seconds,
                item.text("thumbnail").ifEmpty { null }
            )
        }
    }.getOrDefault(emptyList())

    private fun parseInvidiousSearch(raw: String, base: String): List<SearchTrackCandidate> = runCatching {
        JSONArray(raw).objects().mapNotNull { item ->
            val videoId = item.text("videoId").takeIf { videoIdRegex.matches(it) } ?: return@mapNotNull null
            if (item.optBoolean("liveNow")) return@mapNotNull null
            val thumbnails = item.optJSONArray("videoThumbnails").objects()
            val thumbnail = thumbnails.firstOrNull { it.text("quality") == "medium" } ?: thumbnails.firstOrNull()
            youtubeCandidate(
                videoId,
                item.text("title"),
                item.text("author"),
                item.optLong("lengthSeconds", 0L),
                thumbnail?.text("url")?.ifEmpty { null }?.let { absolute(base, it) }
            )
        }
    }.getOrDefault(emptyList())

    private fun thumbnailOf(item: JSONObject): String? {
        val thumbnails = item.optJSONArray("thumbnails").objects()
        val best = thumbnails.firstOrNull { it.text("id") == "t500x500" } ?: thumbnails.lastOrNull()
        return item.text("thumbnail").ifEmpty { best?.text("url").orEmpty() }.ifEmpty { null }
    }

    private suspend fun resolveYouTube(videoId: String, trace: MutableList<String>): Stream? {
        refreshPipedInstances()
        val endpoints = rank("streams")
        return race(endpoints.size + 1, 150L) { index ->
            val endpoint = endpoints.getOrNull(index)
            if (endpoint == null) {
                delay(800L)
                resolveViaYtDlp(
                    "https://www.youtube.com/watch?v=$videoId",
                    "YT",
                    listOf(null, "android,android_vr,web_embedded,mweb"),
                    trace
                )
            } else {
                resolveViaProxy(endpoint, videoId, trace)
            }
        }
    }

    private suspend fun resolveViaProxy(
        endpoint: Endpoint,
        videoId: String,
        trace: MutableList<String>
    ): Stream? {
        val url = if (endpoint.piped) {
            "${endpoint.base}/streams/$videoId"
        } else {
            "${endpoint.base}/api/v1/videos/$videoId?local=true"
        }
        val streams = requestEndpoint("streams", endpoint, url, trace) { body ->
            val parsed = if (endpoint.piped) parsePipedStreams(body) else parseInvidiousStreams(body, endpoint.base)
            parsed.sortedByDescending { it.score }.ifEmpty { null }
        } ?: return null
        val playable = streams.take(2).firstOrNull { probe(it.url) }
        if (playable == null) {
            trace += "${endpoint.label}: ссылка не открылась"
            return null
        }
        return playable.copy(label = "${endpoint.label} ${playable.label}")
    }

    private suspend fun resolveViaYtDlp(
        target: String,
        source: String,
        playerClients: List<String?>,
        trace: MutableList<String>
    ): Stream? {
        var playlist: Stream? = null
        for (playerClient in playerClients) {
            val tag = "yt-dlp $source ${playerClient ?: "default"}"
            val request = ytDlpRequest(target)
            request.addOption("-f", "bestaudio/best")
            request.addOption("--dump-single-json")
            if (playerClient != null) {
                request.addOption("--extractor-args", "youtube:player_client=$playerClient")
            }
            val out = runYtDlp(resolveGate, tag, 18_000L, request, trace) ?: continue
            val streams = parseYtDlpStreams(out).sortedByDescending { it.score }
            if (playlist == null) playlist = streams.firstOrNull { it.hls }
            val playable = streams.filter { !it.hls }.take(3).firstOrNull { probe(it.url) }
            if (playable != null) return playable.copy(label = "$tag ${playable.label}")
            trace += "$tag: прямой рабочей ссылки нет (форматов ${streams.size})"
        }
        return playlist?.takeIf { probe(it.url) }?.let { it.copy(label = "yt-dlp $source ${it.label}") }
    }

    private fun parseYtDlpStreams(raw: String): List<Stream> = runCatching {
        val root = jsonLines(raw).first()
        val formats = root.optJSONArray("formats")?.objects() ?: listOf(root)
        formats.mapNotNull { format ->
            val url = format.text("url")
            val protocol = format.text("protocol")
            val hls = protocol.startsWith("m3u8")
            val progressive = protocol.isEmpty() || protocol == "http" || protocol == "https"
            if (!isWeb(url) || !(hls || progressive)) return@mapNotNull null
            if (format.text("acodec") == "none" || format.optBoolean("has_drm")) return@mapNotNull null
            if (format.text("format_id").contains("preview")) return@mapNotNull null
            val ext = format.text("ext")
            val kbps = format.optDouble("abr", format.optDouble("tbr", 0.0)).toInt().coerceIn(0, 512)
            var score = kbps + containerScore(ext) + format.optInt("language_preference", 0) * 100
            if (format.text("vcodec") == "none") score += 1_000
            if (format.text("format_id").contains("drc")) score -= 50
            Stream(url, "$ext ${kbps}k" + if (hls) " HLS" else "", score, hls)
        }
    }.getOrDefault(emptyList())

    private fun containerScore(type: String): Int = when {
        type.contains("m4a", true) || type.contains("mp4", true) -> 300
        type.contains("webm", true) || type.contains("opus", true) -> 200
        type.contains("mp3", true) || type.contains("mpeg", true) -> 150
        else -> 0
    }

    private fun parsePipedStreams(raw: String): List<Stream> = runCatching {
        val root = JSONObject(raw)
        val audio = root.optJSONArray("audioStreams").objects().mapNotNull { item ->
            val url = item.text("url")
            if (!isWeb(url)) return@mapNotNull null
            val mime = item.text("mimeType")
            val kbps = item.optInt("bitrate", 0) / 1000
            val track = item.text("audioTrackType")
            val penalty = if (track.isEmpty() || track == "ORIGINAL") 0 else 500
            Stream(url, "$mime ${kbps}k", 1_000 + kbps + containerScore(mime) - penalty)
        }
        val muxed = root.optJSONArray("videoStreams").objects()
            .filter { !it.optBoolean("videoOnly", true) && isWeb(it.text("url")) }
            .map { Stream(it.text("url"), "muxed ${it.text("quality")}", containerScore(it.text("mimeType"))) }
        audio + muxed
    }.getOrDefault(emptyList())

    private fun parseInvidiousStreams(raw: String, base: String): List<Stream> = runCatching {
        val root = JSONObject(raw)
        val audio = root.optJSONArray("adaptiveFormats").objects().mapNotNull { item ->
            val mime = item.text("type")
            val url = item.text("url")
            if (!mime.startsWith("audio/", true) || url.isEmpty()) return@mapNotNull null
            val kbps = item.optInt("bitrate", 0) / 1000
            Stream(absolute(base, url), "${mime.substringBefore(';')} ${kbps}k", 1_000 + kbps + containerScore(mime))
        }
        val muxed = root.optJSONArray("formatStreams").objects()
            .filter { it.text("url").isNotEmpty() }
            .map { Stream(absolute(base, it.text("url")), "muxed ${it.text("quality")}", containerScore(it.text("type"))) }
        audio + muxed
    }.getOrDefault(emptyList())

    private fun JSONArray?.objects(): List<JSONObject> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optJSONObject(it) }
    }

    private fun JSONObject.text(name: String): String = if (isNull(name)) "" else optString(name).trim()

    private fun jsonLines(raw: String): List<JSONObject> =
        raw.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("{") }
            .mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
            .toList()

    private fun absolute(base: String, url: String): String = when {
        isWeb(url) -> url
        url.startsWith("//") -> "https:$url"
        else -> base.trimEnd('/') + "/" + url.trimStart('/')
    }

    private fun isWeb(url: String): Boolean =
        url.startsWith("http://", true) || url.startsWith("https://", true)

    private fun hostOf(url: String): String =
        if (!isWeb(url)) {
            ""
        } else {
            url.substringAfter("://")
                .substringBefore('/')
                .substringBefore('?')
                .substringAfterLast('@')
                .substringBefore(':')
                .lowercase()
        }

    private fun isDomain(host: String, domain: String): Boolean = host == domain || host.endsWith(".$domain")

    private fun isYouTubePage(url: String): Boolean {
        val host = hostOf(url)
        return isDomain(host, "youtube.com") || isDomain(host, "youtu.be") || isDomain(host, "youtube-nocookie.com")
    }

    private fun isSoundCloudPage(url: String): Boolean = isDomain(hostOf(url), "soundcloud.com")

    private fun isTemporary(url: String): Boolean {
        val host = hostOf(url)
        return isDomain(host, "googlevideo.com") ||
            isDomain(host, "sndcdn.com") ||
            isDomain(host, "soundcloud.cloud") ||
            url.contains("/videoplayback")
    }

    private fun expiryOf(url: String): Long {
        val now = System.currentTimeMillis()
        val declared = expireRegex.find(url)?.groupValues?.get(1)?.toLongOrNull()
            ?: return now + TimeUnit.MINUTES.toMillis(5)
        return minOf(declared * 1000L - 60_000L, now + TimeUnit.MINUTES.toMillis(20))
    }

    private fun extractVideoId(input: String): String? {
        val s = input.trim()
        if (s.startsWith("yt:")) return s.removePrefix("yt:").trim().takeIf { videoIdRegex.matches(it) }
        if (videoIdRegex.matches(s)) return s
        if (isWeb(s) && !isYouTubePage(s)) return null
        return videoLinkRegex.find(s)?.groupValues?.get(1)
    }

    private suspend fun searchCustomFeed(
        feedUrl: String,
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> {
        val reply = fetch(feedUrl, client)
        val raw = reply.body?.trim()
        if (raw == null) {
            errors += "CUSTOM: ${reply.error ?: "пустой ответ"}"
            return emptyList()
        }
        if (raw.startsWith("<!DOCTYPE", true) || raw.startsWith("<html", true)) {
            errors += "CUSTOM фид вернул HTML"
            return emptyList()
        }
        return runCatching {
            val items = when {
                raw.startsWith("[") -> parseJsonTracks(JSONArray(raw))
                raw.startsWith("{") -> parseJsonTracks(JSONObject(raw).optJSONArray("tracks") ?: JSONArray())
                else -> parseM3uTracks(raw, feedUrl)
            }
            items.filter { it.title.contains(query, true) || it.artist.contains(query, true) }
        }.getOrElse {
            errors += "CUSTOM: ${describe(it)}"
            emptyList()
        }
    }

    private fun parseJsonTracks(arr: JSONArray): List<SearchTrackCandidate> {
        val out = mutableListOf<SearchTrackCandidate>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = obj.optString("url").ifBlank { obj.optString("streamUrl") }
            if (url.isBlank()) continue
            out += SearchTrackCandidate(
                title = obj.optString("title", "Без названия"),
                artist = obj.optString("artist", "Свой каталог"),
                genre = "Без жанра",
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
                pendingDurationMs = (secStr.toLongOrNull() ?: 0L).coerceAtLeast(0L) * 1000L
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

            val resolvedUrl = if (isWeb(line)) {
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
                pageUrl = null,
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

    private fun TrackEntity.toCandidate() = SearchTrackCandidate(
        title = title,
        artist = artist,
        genre = genre,
        durationMs = durationMs,
        source = if (isDownloaded) "OFFLINE" else source,
        streamUrl = localFilePath?.let { "file://$it" } ?: streamUrl,
        pageUrl = pageUrl,
        artworkUrl = artworkUrl,
        bitrateKbps = if (isDownloaded || source == "LOCAL") 320 else bitrateKbps,
        isFullStream = true,
        isLocalOrDownloaded = isDownloaded || source == "LOCAL",
        localUri = localFilePath?.let { "file://$it" } ?: uri,
        scoreBonus = score + (if (liked) 3 else 0)
    )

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
        return s
    }

    private fun normalizeKey(artist: String, title: String): String {
        fun clean(value: String) = value.lowercase()
            .replace(bracketRegex, " ")
            .replace(noiseRegex, " ")
            .replace(separatorRegex, " ")
            .trim()

        val version = versionRegex.findAll(title.lowercase()).map { it.value }.distinct().sorted().joinToString("+")
        val cleanArtist = clean(artist.removeSuffix(" - Topic"))
        val cleanTitle = clean(title).removePrefix("$cleanArtist ").ifEmpty { title.lowercase().trim() }
        return "$cleanArtist|$cleanTitle|$version"
    }
}
