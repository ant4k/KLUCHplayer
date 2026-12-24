package com.kluch.player.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class SearchTrackCandidate(
    val title: String,
    val artist: String,
    val genre: String,
    val durationMs: Long,
    val source: String,
    val streamUrl: String?,
    val pageUrl: String? = null,
    val artworkUrl: String?,
    val bitrateKbps: Int,
    val isFullStream: Boolean,
    val isLocalOrDownloaded: Boolean = false,
    val localUri: String? = null,
    val scoreBonus: Int = 0
)

data class MirrorConfig(
    val hitmo: List<String> = listOf("https://music.hitmo.net", "https://rus.hitmotop.com", "https://hitmo.club"),
    val sefon: List<String> = listOf("https://sefon.pro", "https://sefon.me", "https://sefon.world"),
    val mp3party: List<String> = listOf("https://mp3party.net", "https://mp3party.cc")
)

data class SourceStatusReport(
    val activeSources: List<String> = emptyList(),
    val cooldownSources: List<String> = emptyList(),
    val disabledSources: List<String> = emptyList(),
    val lastMirrorsSyncMs: Long = 0L,
    val lastError: String = ""
)


data class SearchBatchResult(
    val tracks: List<SearchTrackCandidate>,
    val status: SourceStatusReport
)

class OnlineSearchRepository(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
) {
    private val sourceCooldownUntil = ConcurrentHashMap<String, Long>()
    @Volatile private var cachedConfig = MirrorConfig()
    @Volatile private var configFetchedAt = 0L

    fun forceRefreshMirrors() {
        configFetchedAt = 0L
    }

    fun clearCooldowns() {
        sourceCooldownUntil.clear()
    }

    fun currentStatusReport(
        hitmoEnabled: Boolean,
        sefonEnabled: Boolean,
        mp3partyEnabled: Boolean,
        lastReturnedSources: List<String> = emptyList()
    ): SourceStatusReport {
        val now = System.currentTimeMillis()
        val disabled = buildList {
            if (!hitmoEnabled) add("HITMO")
            if (!sefonEnabled) add("SEFON")
            if (!mp3partyEnabled) add("MP3PARTY")
        }
        val cooldown = listOf("HITMO", "SEFON", "MP3PARTY")
            .filter { it !in disabled && (sourceCooldownUntil[it] ?: 0L) > now }
        return SourceStatusReport(
            activeSources = lastReturnedSources.distinct(),
            cooldownSources = cooldown,
            disabledSources = disabled,
            lastMirrorsSyncMs = configFetchedAt
        )
    }

    suspend fun searchAllWithStatus(
        query: String,
        localTracks: List<TrackEntity>,
        skipUnder60: Boolean,
        customFeedUrl: String = "",
        mirrorsConfigUrl: String = "",
        hitmoEnabled: Boolean = true,
        sefonEnabled: Boolean = true,
        mp3partyEnabled: Boolean = true,
        forceMirrorsSync: Boolean = false
    ): SearchBatchResult = coroutineScope {
        val q = query.trim()
        val localMatches = localTracks.filter {
            q.isEmpty() || it.title.contains(q, true) || it.artist.contains(q, true)
        }.map { it.toCandidate() }

        if (q.isEmpty()) {
            val dedup = deduplicateBest(localMatches.filter { it.isFullStream })
            return@coroutineScope SearchBatchResult(
                tracks = dedup,
                status = currentStatusReport(hitmoEnabled, sefonEnabled, mp3partyEnabled, dedup.map { it.source })
            )
        }

        val config = refreshMirrorsIfNeeded(mirrorsConfigUrl, forceMirrorsSync)

        val customDeferred = async(Dispatchers.IO) {
            if (customFeedUrl.isNotBlank()) searchCustomFeed(customFeedUrl, q) else emptyList()
        }
        val hitmoDeferred = async(Dispatchers.IO) {
            if (hitmoEnabled && isSourceReady("HITMO")) searchHtmlCatalog("HITMO", config.hitmo, q) else emptyList()
        }
        val sefonDeferred = async(Dispatchers.IO) {
            if (sefonEnabled && isSourceReady("SEFON")) searchHtmlCatalog("SEFON", config.sefon, q) else emptyList()
        }
        val mp3partyDeferred = async(Dispatchers.IO) {
            if (mp3partyEnabled && isSourceReady("MP3PARTY")) searchHtmlCatalog("MP3PARTY", config.mp3party, q) else emptyList()
        }

        val custom = customDeferred.await()
        val hitmo = hitmoDeferred.await()
        val sefon = sefonDeferred.await()
        val mp3party = mp3partyDeferred.await()

        val combined = buildList {
            addAll(localMatches)
            addAll(custom)
            addAll(hitmo)
            addAll(sefon)
            addAll(mp3party)
        }
            .filter { it.isFullStream && !it.streamUrl.isNullOrBlank() }
            .filter { !skipUnder60 || it.durationMs == 0L || it.durationMs >= 60_000L }

        val dedup = deduplicateBest(combined)
        val returnedSources = buildList {
            if (custom.isNotEmpty()) add("CUSTOM")
            if (hitmo.isNotEmpty()) add("HITMO")
            if (sefon.isNotEmpty()) add("SEFON")
            if (mp3party.isNotEmpty()) add("MP3PARTY")
            if (localMatches.isNotEmpty()) add("LOCAL")
        }
        SearchBatchResult(
            tracks = dedup,
            status = currentStatusReport(hitmoEnabled, sefonEnabled, mp3partyEnabled, returnedSources)
        )
    }

    suspend fun searchAll(
        query: String,
        localTracks: List<TrackEntity>,
        skipUnder60: Boolean,
        customFeedUrl: String = "",
        mirrorsConfigUrl: String = "",
        hitmoEnabled: Boolean = true,
        sefonEnabled: Boolean = true,
        mp3partyEnabled: Boolean = true
    ): List<SearchTrackCandidate> = searchAllWithStatus(
        query = query,
        localTracks = localTracks,
        skipUnder60 = skipUnder60,
        customFeedUrl = customFeedUrl,
        mirrorsConfigUrl = mirrorsConfigUrl,
        hitmoEnabled = hitmoEnabled,
        sefonEnabled = sefonEnabled,
        mp3partyEnabled = mp3partyEnabled
    ).tracks

    fun resolveFreshStreamUrl(pageUrl: String?, fallbackUrl: String?): String? {
        if (!pageUrl.isNullOrBlank()) {
            val html = getText(pageUrl, pageUrl)
            if (html != null) {
                val mp3 = Regex("""https?://[^\s"'<>]+\.(?:mp3|m4a|aac)(?:\?[^\s"'<>]*)?""", RegexOption.IGNORE_CASE)
                    .find(html)?.value
                if (!mp3.isNullOrBlank()) return mp3
            }
        }
        return fallbackUrl
    }

    private fun refreshMirrorsIfNeeded(configUrl: String, force: Boolean = false): MirrorConfig {
        val now = System.currentTimeMillis()
        if (configUrl.isBlank() || (!force && now - configFetchedAt < TimeUnit.MINUTES.toMillis(30))) {
            return cachedConfig
        }
        configFetchedAt = now
        val raw = getText(configUrl, null) ?: return cachedConfig
        return runCatching {
            val root = JSONObject(raw)
            fun readList(key: String, fallback: List<String>): List<String> {
                val arr = root.optJSONArray(key) ?: return fallback
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i).trim().trimEnd('/')
                        if (s.startsWith("http")) add(s)
                    }
                }
                return list.ifEmpty { fallback }
            }
            MirrorConfig(
                hitmo = readList("hitmo", cachedConfig.hitmo),
                sefon = readList("sefon", cachedConfig.sefon),
                mp3party = readList("mp3party", cachedConfig.mp3party)
            ).also { cachedConfig = it }
        }.getOrDefault(cachedConfig)
    }

    private fun isSourceReady(source: String): Boolean {
        val until = sourceCooldownUntil[source] ?: 0L
        return System.currentTimeMillis() >= until
    }

    private fun tripSourceCooldown(source: String) {
        sourceCooldownUntil[source] = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2)
    }

    private fun TrackEntity.toCandidate() = SearchTrackCandidate(
        title = title,
        artist = artist,
        genre = genre,
        durationMs = durationMs,
        source = if (isDownloaded) "OFFLINE" else source,
        streamUrl = localFilePath?.let { "file://$it" } ?: streamUrl ?: uri,
        pageUrl = null,
        artworkUrl = artworkUrl,
        bitrateKbps = if (isDownloaded || source == "LOCAL") 320 else bitrateKbps,
        isFullStream = true,
        isLocalOrDownloaded = isDownloaded || source == "LOCAL",
        localUri = localFilePath?.let { "file://$it" } ?: uri,
        scoreBonus = score + (if (liked) 3 else 0)
    )

    private fun searchHtmlCatalog(source: String, mirrors: List<String>, query: String): List<SearchTrackCandidate> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        for (base in mirrors) {
            val cleanBase = base.trimEnd('/')
            val searchUrls = when (source) {
                "HITMO" -> listOf(
                    "$cleanBase/search?q=$encoded",
                    "$cleanBase/search/index?q=$encoded"
                )
                "SEFON" -> listOf(
                    "$cleanBase/search/?q=$encoded",
                    "$cleanBase/search?q=$encoded"
                )
                else -> listOf(
                    "$cleanBase/search?q=$encoded",
                    "$cleanBase/mp3/$encoded.html"
                )
            }
            for (searchUrl in searchUrls) {
                val html = getText(searchUrl, "$cleanBase/") ?: continue
                val tracks = extractMp3Candidates(source, cleanBase, searchUrl, html)
                if (tracks.isNotEmpty()) {
                    sourceCooldownUntil.remove(source)
                    return tracks
                }
            }
        }
        tripSourceCooldown(source)
        return emptyList()
    }

    private fun extractMp3Candidates(
        source: String,
        base: String,
        pageUrl: String,
        html: String
    ): List<SearchTrackCandidate> {
        val urlRegex = Regex(
            """(?:data-(?:src|url|mp3)|href|src)\s*=\s*["']([^"']*?\.(?:mp3|m4a|aac)(?:\?[^"']*)?)["']""",
            RegexOption.IGNORE_CASE
        )
        val rawUrls = buildList {
            urlRegex.findAll(html).forEach { add(it.groupValues[1]) }
            Regex("""(/[^\s"'<>]+\.(?:mp3|m4a|aac)(?:\?[^\s"'<>]*)?|https?://[^\s"'<>]+\.(?:mp3|m4a|aac)(?:\?[^\s"'<>]*)?)""", RegexOption.IGNORE_CASE)
                .findAll(html).forEach { add(it.value) }
        }.map { it.replace("&amp;", "&").trim() }
            .filter { it.isNotBlank() && !it.contains("silence", true) }
            .distinct()
            .take(18)

        if (rawUrls.isEmpty()) return emptyList()

        val titleMatches = Regex("""data-(?:title|name)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).map { it.groupValues[1].trim() }.toList()
        val artistMatches = Regex("""data-(?:artist|author)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).map { it.groupValues[1].trim() }.toList()

        return rawUrls.mapIndexed { idx, rawUrl ->
            val fullUrl = when {
                rawUrl.startsWith("http") -> rawUrl
                rawUrl.startsWith("//") -> "https:$rawUrl"
                else -> "$base/${rawUrl.trimStart('/')}"
            }
            val fallbackName = rawUrl.substringAfterLast('/').substringBefore('?').substringBeforeLast('.')
            SearchTrackCandidate(
                title = titleMatches.getOrNull(idx)?.ifBlank { null } ?: fallbackName.ifBlank { "Трек ${idx + 1}" },
                artist = artistMatches.getOrNull(idx)?.ifBlank { null } ?: source,
                genre = "Без жанра",
                durationMs = 0L,
                source = source,
                streamUrl = fullUrl,
                pageUrl = pageUrl,
                artworkUrl = null,
                bitrateKbps = 256,
                isFullStream = true
            )
        }
    }

    private fun searchCustomFeed(feedUrl: String, query: String): List<SearchTrackCandidate> = runCatching {
        val raw = getText(feedUrl, null)?.trim() ?: return emptyList()
        val items = when {
            raw.startsWith("[") -> parseJsonTracks(JSONArray(raw))
            raw.startsWith("{") -> parseJsonTracks(JSONObject(raw).optJSONArray("tracks") ?: JSONArray())
            else -> parseM3uTracks(raw)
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

        private fun parseM3uTracks(raw: String): List<SearchTrackCandidate> {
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

            val fileName = line.substringAfterLast('/').substringBefore('?').substringBeforeLast('.')
            val cleanName = java.net.URLDecoder.decode(fileName, "UTF-8").replace('_', ' ').trim()
            out += SearchTrackCandidate(
                title = pendingTitle ?: cleanName.ifBlank { "Трек ${idx + 1}" },
                artist = pendingArtist,
                genre = "Без жанра",
                durationMs = pendingDurationMs,
                source = "CUSTOM",
                streamUrl = line,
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


    private fun getText(url: String, referer: String?): String? = runCatching {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36")
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7")
        if (!referer.isNullOrBlank()) {
            builder.header("Referer", referer)
        }
        client.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string().orEmpty()
            if (body.length < 120 || body.contains("cf-browser-verification", true) || body.contains("ddos-guard", true)) {
                return@use null
            }
            body
        }
    }.getOrNull()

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
        if (item.isFullStream) s += 2_000
        if (!item.artworkUrl.isNullOrBlank()) s += 50
        if (item.durationMs >= 60_000L) s += 100
        return s
    }

    private fun normalizeKey(artist: String, title: String): String {
        fun clean(v: String) = v.lowercase()
            .replace(Regex("\\(.*?\\)|\\[.*?\\]"), " ")
            .replace(Regex("\\b(feat\\.?|ft\\.?|official|audio|remix|live|cover)\\b"), " ")
            .replace(Regex("[^a-zа-яё0-9]+"), " ")
            .trim()
        return "${clean(artist)}|${clean(title)}"
    }
}
