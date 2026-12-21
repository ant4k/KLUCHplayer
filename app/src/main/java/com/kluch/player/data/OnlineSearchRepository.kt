package com.kluch.player.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class SearchTrackCandidate(
    val title: String,
    val artist: String,
    val genre: String,
    val durationMs: Long,
    val source: String,
    val streamUrl: String?,
    val artworkUrl: String?,
    val bitrateKbps: Int,
    val isFullStream: Boolean,
    val isLocalOrDownloaded: Boolean = false,
    val localUri: String? = null,
    val scoreBonus: Int = 0
)

class OnlineSearchRepository(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()
) {
    suspend fun searchAll(
        query: String,
        localTracks: List<TrackEntity>,
        skipUnder60: Boolean,
        customFeedUrl: String = ""
    ): List<SearchTrackCandidate> = coroutineScope {
        val q = query.trim()
        val localMatches = localTracks.filter {
            q.isEmpty() || it.title.contains(q, true) || it.artist.contains(q, true)
        }.map { it.toCandidate() }

        if (q.isEmpty()) {
            return@coroutineScope deduplicateBest(localMatches.filter { it.isFullStream })
        }

        val audiusDeferred = async(Dispatchers.IO) { searchAudius(q) }
        val archiveDeferred = async(Dispatchers.IO) { searchArchive(q) }
        val customDeferred = async(Dispatchers.IO) {
            if (customFeedUrl.isNotBlank()) searchCustomFeed(customFeedUrl, q) else emptyList()
        }

        val combined = buildList {
            addAll(localMatches)
            addAll(audiusDeferred.await())
            addAll(archiveDeferred.await())
            addAll(customDeferred.await())
        }
            .filter { it.isFullStream && !it.streamUrl.isNullOrBlank() }
            .filter { !skipUnder60 || it.durationMs == 0L || it.durationMs >= 60_000L }

        deduplicateBest(combined)
    }

    private fun TrackEntity.toCandidate() = SearchTrackCandidate(
        title = title,
        artist = artist,
        genre = genre,
        durationMs = durationMs,
        source = if (isDownloaded) "OFFLINE" else source,
        streamUrl = localFilePath?.let { "file://$it" } ?: streamUrl ?: uri,
        artworkUrl = artworkUrl,
        bitrateKbps = if (isDownloaded || source == "LOCAL") 320 else bitrateKbps,
        isFullStream = true,
        isLocalOrDownloaded = isDownloaded || source == "LOCAL",
        localUri = localFilePath?.let { "file://$it" } ?: uri,
        scoreBonus = score + (if (liked) 3 else 0)
    )

    private fun searchAudius(query: String): List<SearchTrackCandidate> = runCatching {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://discoveryprovider.audius.co/v1/tracks/search?query=$encoded&app_name=KLUCH"
        val body = getText(url) ?: return emptyList()
        val data = JSONObject(body).optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<SearchTrackCandidate>()
        for (i in 0 until minOf(data.length(), 15)) {
            val item = data.optJSONObject(i) ?: continue
            val id = item.optString("id")
            if (id.isBlank()) continue
            out += SearchTrackCandidate(
                title = item.optString("title", "Без названия"),
                artist = item.optJSONObject("user")?.optString("name") ?: "Неизвестный автор",
                genre = mapGenre(item.optString("genre", "Спокойное")),
                durationMs = item.optLong("duration", 0L) * 1000L,
                source = "AUDIUS",
                streamUrl = "https://discoveryprovider.audius.co/v1/tracks/$id/stream?app_name=KLUCH",
                        artworkUrl = item.optJSONObject("artwork")?.optString("480x480")?.ifBlank { null },
                bitrateKbps = 256,
                isFullStream = true
            )
        }
        out
    }.getOrDefault(emptyList())

    private fun searchArchive(query: String): List<SearchTrackCandidate> = runCatching {
        val encoded = URLEncoder.encode("$query AND mediatype:audio", "UTF-8")
        val url = "https://archive.org/advancedsearch.php?q=$encoded&fl[]=identifier,title,creator&rows=10&output=json"
        val body = getText(url) ?: return emptyList()
        val docs = JSONObject(body).optJSONObject("response")?.optJSONArray("docs") ?: return emptyList()
        val out = mutableListOf<SearchTrackCandidate>()
        for (i in 0 until docs.length()) {
            val doc = docs.optJSONObject(i) ?: continue
            val id = doc.optString("identifier")
            if (id.isBlank()) continue
            val creator = (doc.opt("creator") as? String) ?: "Internet Archive"
            out += SearchTrackCandidate(
                title = doc.optString("title", id),
                artist = creator,
                genre = "Спокойное",
                durationMs = 0L,
                source = "ARCHIVE",
                streamUrl = "https://archive.org/download/$id/$id.mp3",
                artworkUrl = "https://archive.org/services/img/$id",
                bitrateKbps = 192,
                isFullStream = true
            )
        }
        out
    }.getOrDefault(emptyList())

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
                genre = mapGenre(obj.optString("genre", "Спокойное")),
                durationMs = obj.optLong("durationMs", 0L),
                source = "CUSTOM",
                streamUrl = url,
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
                genre = "Спокойное",
                durationMs = 0L,
                source = "CUSTOM",
                streamUrl = url,
                artworkUrl = null,
                bitrateKbps = 256,
                isFullStream = true
            )
        }

    private fun mapGenre(raw: String): String {
        val r = raw.lowercase()
        return when {
                    "ambient" in r || "chill" in r || "calm" in r || "acoustic" in r -> "Спокойное"
            "rock" in r || "metal" in r || "punk" in r -> "Рок"
            "hip" in r || "rap" in r -> "Рэп"
            "electronic" in r || "edm" in r || "synth" in r -> "Электроника"
            "night" in r || "lofi" in r -> "Ночь"
            "pop" in r -> "Поп"
            else -> "Спокойное"
        }
    }

    private fun getText(url: String): String? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", "KLUCH-Android/0.3").build()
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
            .replace(Regex("\\b(feat\\.?|ft\\.?|official|audio|remix|live)\\b"), " ")
            .replace(Regex("[^a-zа-яё0-9]+"), " ")
            .trim()
        return "${clean(artist)}|${clean(title)}"
    }
}
