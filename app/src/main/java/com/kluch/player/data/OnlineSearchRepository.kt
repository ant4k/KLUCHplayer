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
    val hitmo: List<String> = listOf("https://music.hitmo.net", "https://rus.hitmotop.com"),
    val sefon: List<String> = listOf("https://sefon.pro", "https://sefon.me"),
    val mp3party: List<String> = listOf("https://mp3party.net")
)

data class SourceStatusReport(
    val activeSources: List<String> = emptyList(),
    val cooldownSources: List<String> = emptyList(),
    val disabledSources: List<String> = emptyList(),
    val lastMirrorsSyncMs: Long = 0L
)

data class SearchBatchResult(
    val tracks: List<SearchTrackCandidate>,
    val status: SourceStatusReport
)

class OnlineSearchRepository(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()
) {
    private val sourceCooldownUntil = ConcurrentHashMap<String, Long>()
    @Volatile private var cachedConfig = MirrorConfig()
    @Volatile private var configFetchedAt = 0L

    fun forceRefreshMirrors() {
        configFetchedAt = 0L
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
            val html = getText(pageUrl)
            if (html != null) {
                val mp3 = Regex("""https?://[^\s"'<>]+\.mp3(?:\?[^\s"'<>]*)?""", RegexOption.IGNORE_CASE)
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
        val raw = getText(configUrl) ?: return cachedConfig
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
        sourceCooldownUntil[source] = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(20)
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
            val searchUrl = when (source) {
                "HITMO" -> "$cleanBase/search?q=$encoded"
                "SEFON" -> "$cleanBase/search/?q=$encoded"
                else -> "$cleanBase/search?q=$encoded"
            }
            val html = getText(searchUrl) ?: continue
            val tracks = extractMp3Candidates(source, cleanBase, searchUrl, html)
            if (tracks.isNotEmpty()) return tracks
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
        val mp3Matches = Regex("""(/[^\s"'<>]+\.mp3(?:\?[^\s"'<>]*)?|https?://[^\s"'<>]+\.mp3(?:\?[^\s"'<>]*)?)""")
            .findAll(html)
            .map { it.value }
            .distinct()
            .take(15)
            .toList()

        val titleMatches = Regex("""data-title\s*=\s*["']([^"']+)["']""")
            .findAll(html).map { it.groupValues[1].trim() }.toList()
        val artistMatches = Regex("""data-artist\s*=\s*["']([^"']+)["']""")
            .findAll(html).map { it.groupValues[1].trim() }.toList()

        return mp3Matches.mapIndexed { idx, rawUrl ->
            val fullUrl = if (rawUrl.startsWith("http")) rawUrl else "$base$rawUrl"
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
        val raw = getText(feedUrl)?.trim() ?: return emptyList()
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

    private fun parseM3uTracks(raw: String): List<SearchTrackCandidate> =
        raw.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.mapIndexed { idx, url ->
            val fileName = url.substringAfterLast('/').substringBefore('?').substringBeforeLast('.')
            SearchTrackCandidate(
                title = fileName.ifBlank { "Трек ${idx + 1}" },
                artist = "Свой список",
                genre = "Без жанра",
                durationMs = 0L,
                source = "CUSTOM",
                streamUrl = url,
                artworkUrl = null,
                bitrateKbps = 256,
                isFullStream = true
            )
        }

    private fun getText(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Android; Mobile; KLUCH)")
            .build()
        client.newCall(req).execute().use { resp -> if (!resp.isSuccessful) null else resp.body?.string() }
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
