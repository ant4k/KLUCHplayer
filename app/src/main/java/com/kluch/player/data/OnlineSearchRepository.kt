package com.kluch.player.data

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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

class OnlineSearchRepository(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(11, TimeUnit.SECONDS)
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
    private val streamCache = ConcurrentHashMap<String, Pair<String, Long>>()
    private val ytDlpMutex = Mutex()
    private val streamCacheTtlMs = TimeUnit.MINUTES.toMillis(10)

    private data class YtDlpAttempt(
        val urlVariant: (String) -> String,
        val format: String,
        val playerClient: String?,
        val forceIpv4: Boolean = false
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
            withTimeoutOrNull(6_000L) {
                if (customFeedUrl.isNotBlank()) searchCustomFeed(customFeedUrl, q, errors) else emptyList()
            } ?: emptyList()
        }
        val ytDeferred = async(Dispatchers.IO) {
            withTimeoutOrNull(11_000L) {
                searchYouTube(q, errors)
            } ?: emptyList()
        }
        val scDeferred = async(Dispatchers.IO) {
            withTimeoutOrNull(9_000L) {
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
            errors.distinct().joinToString(" | ").ifBlank { "Ничего не найдено" }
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

    suspend fun resolveFreshStreamUrl(
        streamUrlOrMarker: String?,
        pageUrl: String?
    ): String? = withContext(Dispatchers.IO) {
        val rawMarker = streamUrlOrMarker.orEmpty().trim()
        val rawPage = pageUrl.orEmpty().trim()

        if (rawMarker.startsWith("file://") || rawMarker.startsWith("content://")) {
            return@withContext rawMarker
        }
        if (rawMarker.startsWith("http://") || rawMarker.startsWith("https://")) {
            if (!rawMarker.contains("youtube.com", true) &&
                !rawMarker.contains("youtu.be", true) &&
                !rawMarker.contains("soundcloud.com", true)
            ) {
                return@withContext rawMarker
            }
        }

        val cacheKey = rawPage.ifBlank { rawMarker }
        if (cacheKey.isNotBlank()) {
            streamCache[cacheKey]?.let { (url, ts) ->
                if (System.currentTimeMillis() - ts < streamCacheTtlMs) return@withContext url
                streamCache.remove(cacheKey)
            }
        }

        val scTarget = when {
            rawMarker.startsWith("sc:") -> rawMarker.removePrefix("sc:").trim()
            rawPage.contains("soundcloud.com", ignoreCase = true) -> rawPage
            else -> null
        }
        if (!scTarget.isNullOrBlank()) {
            val resolved = resolveSoundCloudViaYtDlp(scTarget)
            if (!resolved.isNullOrBlank()) {
                streamCache[cacheKey] = resolved to System.currentTimeMillis()
                return@withContext resolved
            }
            return@withContext null
        }

        val videoId = extractVideoId(rawMarker) ?: extractVideoId(rawPage) ?: return@withContext null

        val pipedDirect = resolveYouTubeViaPiped(videoId)
        if (!pipedDirect.isNullOrBlank()) {
            streamCache[cacheKey] = pipedDirect to System.currentTimeMillis()
            return@withContext pipedDirect
        }

        val invidiousDirect = resolveYouTubeViaInvidious(videoId)
        if (!invidiousDirect.isNullOrBlank()) {
            streamCache[cacheKey] = invidiousDirect to System.currentTimeMillis()
            return@withContext invidiousDirect
        }

        val ytDirect = resolveYouTubeViaYtDlp(videoId)
        if (!ytDirect.isNullOrBlank()) {
            streamCache[cacheKey] = ytDirect to System.currentTimeMillis()
            return@withContext ytDirect
        }

        null
    }

    private fun healthyInstances(kind: String, pool: List<String>): List<String> {
        val now = System.currentTimeMillis()
        val healthy = pool.filter { (endpointCooldownUntil["$kind|$it"] ?: 0L) <= now }
        return healthy.ifEmpty { pool }
    }

    private fun markEndpointUnhealthy(
        base: String,
        kind: String,
        cooldownMs: Long = TimeUnit.MINUTES.toMillis(3)
    ) {
        endpointCooldownUntil["$kind|$base"] = System.currentTimeMillis() + cooldownMs
    }

    private suspend fun resolveSoundCloudViaYtDlp(targetUrl: String): String? =
        withTimeoutOrNull(20_000L) {
            ytDlpMutex.withLock {
                val formats = listOf(
                    "bestaudio[protocol^=http]/bestaudio/best",
                    "bestaudio",
                    "best"
                )
                for (fmt in formats) {
                    val url = executeYtDlpUrl(targetUrl, fmt, playerClient = null, forceIpv4 = false)
                    if (!url.isNullOrBlank()) return@withLock url
                }
                null
            }
        }

    private suspend fun resolveYouTubeViaYtDlp(videoId: String): String? =
        withTimeoutOrNull(26_000L) {
            ytDlpMutex.withLock {
                val attempts = listOf(
                    YtDlpAttempt({ "https://www.youtube.com/watch?v=$it" }, "bestaudio[ext=m4a]/bestaudio[ext=webm]/bestaudio/best", "android", false),
                    YtDlpAttempt({ "https://music.youtube.com/watch?v=$it" }, "bestaudio/best", "android_music", false),
                    YtDlpAttempt({ "https://www.youtube.com/watch?v=$it" }, "bestaudio*/best", "tv_embedded", false),
                    YtDlpAttempt({ "https://m.youtube.com/watch?v=$it" }, "bestaudio/best", "ios", true),
                    YtDlpAttempt({ "https://www.youtube.com/watch?v=$it" }, "140/251/250/249/18/best", "android", true)
                )

                for (attempt in attempts) {
                    val target = attempt.urlVariant(videoId)
                    val direct = executeYtDlpUrl(target, attempt.format, attempt.playerClient, attempt.forceIpv4)
                    if (!direct.isNullOrBlank()) return@withLock direct
                }
                null
            }
        }

    private fun executeYtDlpUrl(
        targetUrl: String,
        format: String,
        playerClient: String?,
        forceIpv4: Boolean
    ): String? {
        val direct = runCatching {
            val req = YoutubeDLRequest(targetUrl).apply {
                addOption("-f", format)
                addOption("-g")
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--no-check-certificates")
                if (forceIpv4) addOption("-4")
                if (playerClient != null) {
                    addOption("--extractor-args", "youtube:player_client=$playerClient")
                }
            }
            val resp = YoutubeDL.getInstance().execute(req)
            resp.out.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
        }.getOrNull()
        if (!direct.isNullOrBlank()) return direct

        return runCatching {
            val req = YoutubeDLRequest(targetUrl).apply {
                addOption("-f", format)
                addOption("--dump-single-json")
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--no-check-certificates")
                if (forceIpv4) addOption("-4")
                if (playerClient != null) {
                    addOption("--extractor-args", "youtube:player_client=$playerClient")
                }
            }
            val resp = YoutubeDL.getInstance().execute(req)
            extractBestUrlFromYtDlpJson(resp.out)
        }.getOrNull()
    }

    private fun extractBestUrlFromYtDlpJson(rawOut: String): String? = runCatching {
        val jsonLine = rawOut.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("{") }
            ?: return null
        val obj = JSONObject(jsonLine)
        val directUrl = obj.optString("url")
        if (directUrl.startsWith("http")) return directUrl

        val formats = obj.optJSONArray("formats") ?: return null
        var bestUrl: String? = null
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
            val abr = f.optInt("abr", f.optInt("tbr", 0))
            var score = abr
            if (vcodec == "none" && acodec != "none") score += 600
            if (ext == "m4a" || ext == "mp4") score += 160
            if (score > bestScore) {
                bestScore = score
                bestUrl = url
            }
        }
        bestUrl
    }.getOrNull()

    private fun resolveYouTubeViaPiped(videoId: String): String? {
        for (base in healthyInstances("streams", pipedInstances)) {
            val raw = getTextForEndpoint(base, "streams", "$base/streams/$videoId") ?: continue
            val direct = parseBestAudioFromPiped(raw)
            if (!direct.isNullOrBlank()) return direct
        }
        return null
    }

    private fun resolveYouTubeViaInvidious(videoId: String): String? {
        for (base in healthyInstances("inv_streams", invidiousInstances)) {
            val raw = getTextForEndpoint(base, "inv_streams", "$base/api/v1/videos/$videoId") ?: continue
            val direct = parseBestAudioFromInvidious(raw)
            if (!direct.isNullOrBlank()) return direct
        }
        return null
    }

    private suspend fun searchYouTube(
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> {
        val piped = searchYouTubeViaPiped(query, errors)
        if (piped.isNotEmpty()) return piped

        val invidious = searchYouTubeViaInvidious(query, errors)
        if (invidious.isNotEmpty()) return invidious

        return searchYouTubeViaYtDlp(query, errors)
    }

    private fun searchYouTubeViaPiped(
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        for (base in healthyInstances("search", pipedInstances)) {
            val url = "$base/search?q=$encoded&filter=music_songs"
            val raw = getTextForEndpoint(base, "search", url, errors) ?: continue
            val tracks = parsePipedSearch(raw)
            if (tracks.isNotEmpty()) return tracks
        }
        return emptyList()
    }

    private fun searchYouTubeViaInvidious(
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        for (base in healthyInstances("inv_search", invidiousInstances)) {
            val url = "$base/api/v1/search?q=$encoded&type=video"
            val raw = getTextForEndpoint(base, "inv_search", url, errors) ?: continue
            val tracks = parseInvidiousSearch(raw)
            if (tracks.isNotEmpty()) return tracks
        }
        return emptyList()
    }

    private suspend fun searchYouTubeViaYtDlp(
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> =
        withTimeoutOrNull(7_000L) {
            ytDlpMutex.withLock {
                runCatching {
                    val req = YoutubeDLRequest("ytsearch10:$query").apply {
                        addOption("--dump-json")
                        addOption("--no-playlist")
                        addOption("--skip-download")
                        addOption("--flat-playlist")
                        addOption("--no-warnings")
                    }
                    val resp = YoutubeDL.getInstance().execute(req)
                    resp.out.lineSequence()
                        .map { it.trim() }
                        .filter { it.startsWith("{") }
                        .mapNotNull { line ->
                            runCatching {
                                val obj = JSONObject(line)
                                val videoId = obj.optString("id").takeIf { it.length == 11 }
                                    ?: extractVideoId(obj.optString("url"))
                                    ?: return@runCatching null
                                val title = obj.optString("title", "Без названия").trim()
                                val artist = obj.optString("uploader")
                                    .ifBlank { obj.optString("channel", "YouTube Music") }
                                    .trim()
                                val durationSec = obj.optLong("duration", 0L)
                                val thumb = obj.optJSONArray("thumbnails")
                                    ?.optJSONObject(0)
                                    ?.optString("url")
                                    ?.ifBlank { null }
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
                    errors += "YT: ${e.javaClass.simpleName}"
                    emptyList()
                }
            }
        } ?: emptyList()

    private suspend fun searchSoundCloudViaYtDlp(
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> =
        withTimeoutOrNull(7_000L) {
            ytDlpMutex.withLock {
                runCatching {
                    val req = YoutubeDLRequest("scsearch6:$query").apply {
                        addOption("--dump-json")
                        addOption("--no-playlist")
                        addOption("--skip-download")
                        addOption("--no-warnings")
                    }
                    val resp = YoutubeDL.getInstance().execute(req)
                    resp.out.lineSequence()
                        .map { it.trim() }
                        .filter { it.startsWith("{") }
                        .mapNotNull { line ->
                            runCatching {
                                val obj = JSONObject(line)
                                val webpage = obj.optString("webpage_url").ifBlank { obj.optString("url") }
                                if (!webpage.startsWith("http")) return@runCatching null
                                val title = obj.optString("title", "Без названия").trim()
                                val artist = obj.optString("uploader")
                                    .ifBlank { obj.optString("artist", "SoundCloud") }
                                    .trim()
                                val durationSec = obj.optLong("duration", 0L)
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
                    errors += "SC: ${e.javaClass.simpleName}"
                    emptyList()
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
                val urlPath = obj.optString("url")
                val videoId = extractVideoId(urlPath) ?: continue
                val title = obj.optString("title", "Без названия").trim()
                val artist = obj.optString("uploaderName", "YouTube Music").trim()
                val durationSec = obj.optLong("duration", 0L)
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

    private fun parseInvidiousSearch(raw: String): List<SearchTrackCandidate> = runCatching {
        val trimmed = raw.trimStart()
        if (!trimmed.startsWith("[")) return emptyList()
        val arr = JSONArray(trimmed)
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val videoId = obj.optString("videoId").takeIf { it.length == 11 } ?: continue
                val title = obj.optString("title", "Без названия").trim()
                val artist = obj.optString("author", "YouTube").trim()
                val durationSec = obj.optLong("lengthSeconds", 0L)
                val thumb = obj.optJSONArray("videoThumbnails")
                    ?.optJSONObject(0)
                    ?.optString("url")
                    ?.ifBlank { null }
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
        if (s.startsWith("yt:")) return s.removePrefix("yt:").trim().takeIf { it.length == 11 }
        Regex("""[?&]v=([a-zA-Z0-9_-]{11})""").find(s)?.groupValues?.get(1)?.let { return it }
        Regex("""youtu\.be/([a-zA-Z0-9_-]{11})""").find(s)?.groupValues?.get(1)?.let { return it }
        Regex("""/watch\?v=([a-zA-Z0-9_-]{11})""").find(s)?.groupValues?.get(1)?.let { return it }
        return if (Regex("""^[a-zA-Z0-9_-]{11}$""").matches(s)) s else null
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
                pendingDurationMs = (secStr.toLongOrNull() ?: 0L) * 1000L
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

    private fun TrackEntity.toCandidate() = SearchTrackCandidate(
        title = title,
        artist = artist,
        genre = genre,
        durationMs = durationMs,
        source = if (isDownloaded) "OFFLINE" else source,
        streamUrl = localFilePath?.let { "file://$it" } ?: streamUrl ?: uri,
        pageUrl = pageUrl,
        artworkUrl = artworkUrl,
        bitrateKbps = if (isDownloaded || source == "LOCAL") 320 else bitrateKbps,
        isFullStream = true,
        isLocalOrDownloaded = isDownloaded || source == "LOCAL",
        localUri = localFilePath?.let { "file://$it" } ?: uri,
        scoreBonus = score + (if (liked) 3 else 0)
    )

    private fun getTextForEndpoint(
        base: String,
        kind: String,
        url: String,
        errors: MutableList<String>? = null
    ): String? {
        val body = getText(url, errors)
        if (body == null) {
            markEndpointUnhealthy(base, kind, TimeUnit.MINUTES.toMillis(3))
        }
        return body
    }

    private fun getText(url: String, errors: MutableList<String>? = null): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) KLUCH")
            .header("Accept", "application/json,text/plain,*/*")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                errors?.add("${url.substringAfter("://").substringBefore('/')}: HTTP ${resp.code}")
                return@use null
            }
            resp.body?.string()
        }
    }.getOrElse { e ->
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
        return s
    }

    private fun normalizeKey(artist: String, title: String): String {
        val lowerTitle = title.lowercase()
        val versionTag = listOf("remix", "live", "acoustic", "cover", "slowed", "sped up", "instrumental")
            .firstOrNull { lowerTitle.contains(it) } ?: ""

        fun clean(v: String) = v.lowercase()
            .replace(Regex("\\(.*?\\)|\\[.*?\\]"), " ")
            .replace(Regex("\\b(feat\\.?|ft\\.?|official|audio|video)\\b"), " ")
            .replace(Regex("[^a-zа-яё0-9]+"), " ")
            .trim()
        return "${clean(artist)}|${clean(title)}|$versionTag"
    }
}
