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
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(14, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
) {
    private val pipedInstances = listOf(
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.adminforge.de",
        "https://api.piped.private.coffee",
        "https://pipedapi.tokhmi.xyz"
    )

    private val endpointCooldownUntil = ConcurrentHashMap<String, Long>()
    private val streamCache = ConcurrentHashMap<String, Pair<String, Long>>()
    private val ytDlpMutex = Mutex()
    private val streamCacheTtlMs = TimeUnit.MINUTES.toMillis(15)

    private data class YtDlpAttempt(
        val format: String,
        val playerClient: String?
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
            withTimeoutOrNull(16_000L) {
                searchYouTube(q, errors)
            } ?: emptyList()
        }
        val scDeferred = async(Dispatchers.IO) {
            withTimeoutOrNull(13_000L) {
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
            errors.firstOrNull().orEmpty().ifBlank { "Ничего не найдено" }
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
            val resolved = resolveViaYtDlp(scTarget, isSoundCloud = true)
            if (!resolved.isNullOrBlank()) {
                streamCache[cacheKey] = resolved to System.currentTimeMillis()
                return@withContext resolved
            }
            return@withContext null
        }

        val videoId = extractVideoId(rawMarker) ?: extractVideoId(rawPage)
        if (videoId == null) {
            return@withContext rawMarker.takeIf {
                it.startsWith("http") || it.startsWith("file://") || it.startsWith("content://")
            }
        }

        val watchUrl = "https://www.youtube.com/watch?v=$videoId"
        val ytDirect = resolveViaYtDlp(watchUrl, isSoundCloud = false)
        if (!ytDirect.isNullOrBlank()) {
            streamCache[cacheKey] = ytDirect to System.currentTimeMillis()
            return@withContext ytDirect
        }

        for (base in healthyInstances("streams")) {
            val raw = getTextForEndpoint(base, "streams", "$base/streams/$videoId") ?: continue
            val direct = parseBestAudioFromPiped(raw)
            if (!direct.isNullOrBlank()) {
                streamCache[cacheKey] = direct to System.currentTimeMillis()
                return@withContext direct
            }
        }
        null
    }

    private fun healthyInstances(kind: String): List<String> {
        val now = System.currentTimeMillis()
        val healthy = pipedInstances.filter { (endpointCooldownUntil["$kind|$it"] ?: 0L) <= now }
        return healthy.ifEmpty { pipedInstances }
    }

    private fun markEndpointUnhealthy(
        base: String,
        kind: String,
        cooldownMs: Long = TimeUnit.MINUTES.toMillis(5)
    ) {
        endpointCooldownUntil["$kind|$base"] = System.currentTimeMillis() + cooldownMs
    }

    private suspend fun resolveViaYtDlp(targetUrl: String, isSoundCloud: Boolean): String? =
        withTimeoutOrNull(22_000L) {
            ytDlpMutex.withLock {
                val attempts = if (isSoundCloud) {
                    listOf(
                        YtDlpAttempt("bestaudio/best", null),
                        YtDlpAttempt("best", null)
                    )
                } else {
                    listOf(
                        YtDlpAttempt("bestaudio[ext=m4a]/bestaudio[ext=webm]/bestaudio/best", "android"),
                        YtDlpAttempt("bestaudio*/best", "tv_embedded"),
                        YtDlpAttempt("bestaudio/best", "web_safari"),
                        YtDlpAttempt("best[height<=480]/best", null)
                    )
                }

                for (attempt in attempts) {
                    val direct = runCatching {
                        val req = YoutubeDLRequest(targetUrl).apply {
                            addOption("-f", attempt.format)
                            addOption("-g")
                            addOption("--no-playlist")
                            addOption("--no-warnings")
                            if (attempt.playerClient != null) {
                                addOption("--extractor-args", "youtube:player_client=${attempt.playerClient}")
                            }
                        }
                        val resp = YoutubeDL.getInstance().execute(req)
                        resp.out.lineSequence()
                            .map { it.trim() }
                            .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
                    }.getOrNull()
                    if (!direct.isNullOrBlank()) return@withLock direct

                    val fromJson = runCatching {
                        val req = YoutubeDLRequest(targetUrl).apply {
                            addOption("-f", attempt.format)
                            addOption("--dump-single-json")
                            addOption("--no-playlist")
                            addOption("--no-warnings")
                            if (attempt.playerClient != null) {
                                addOption("--extractor-args", "youtube:player_client=${attempt.playerClient}")
                            }
                        }
                        val resp = YoutubeDL.getInstance().execute(req)
                        extractBestUrlFromYtDlpJson(resp.out)
                    }.getOrNull()
                    if (!fromJson.isNullOrBlank()) return@withLock fromJson
                }
                null
            }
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
            val vcodec = f.optString("vcodec")
            val acodec = f.optString("acodec")
            val ext = f.optString("ext")
            val abr = f.optInt("abr", f.optInt("tbr", 0))
            var score = abr
            if (vcodec == "none" && acodec != "none") score += 500
            if (ext == "m4a" || ext == "mp4") score += 120
            if (score > bestScore) {
                bestScore = score
                bestUrl = url
            }
        }
        bestUrl
    }.getOrNull()

    private suspend fun searchYouTube(
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> {
        val ytDlp = searchYouTubeViaYtDlp(query, errors)
        if (ytDlp.isNotEmpty()) return ytDlp

        val piped = searchYouTubeViaPiped(query, errors)
        if (piped.isNotEmpty()) return piped

        return emptyList()
    }

    private fun searchYouTubeViaPiped(
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        for (base in healthyInstances("search")) {
            val url = "$base/search?q=$encoded&filter=music_songs"
            val raw = getTextForEndpoint(base, "search", url, errors) ?: continue
            val tracks = parsePipedSearch(raw)
            if (tracks.isNotEmpty()) return tracks
        }
        return emptyList()
    }

    private suspend fun searchYouTubeViaYtDlp(
        query: String,
        errors: MutableList<String>
    ): List<SearchTrackCandidate> =
        withTimeoutOrNull(14_000L) {
            ytDlpMutex.withLock {
                runCatching {
                    val req = YoutubeDLRequest("ytsearch12:$query").apply {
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
        withTimeoutOrNull(12_000L) {
            ytDlpMutex.withLock {
                runCatching {
                    val req = YoutubeDLRequest("scsearch8:$query").apply {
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

    private fun parseBestAudioFromPiped(raw: String): String? = runCatching {
        val trimmed = raw.trimStart()
        if (!trimmed.startsWith("{")) return null
        val root = JSONObject(trimmed)
        val streams = root.optJSONArray("audioStreams") ?: return null
        var bestUrl: String? = null
        var bestBitrate = -1
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val url = s.optString("url")
            val bitrate = s.optInt("bitrate", 0)
            val mime = s.optString("mimeType")
            if (url.startsWith("http") && (mime.contains("mp4", true) || mime.contains("m4a", true) || mime.contains("webm", true))) {
                if (bitrate > bestBitrate) {
                    bestBitrate = bitrate
                    bestUrl = url
                }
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
            markEndpointUnhealthy(base, kind, TimeUnit.MINUTES.toMillis(5))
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
