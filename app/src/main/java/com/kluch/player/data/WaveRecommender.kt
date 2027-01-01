package com.kluch.player.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * My Wave: YouTube Mix and similar artists (Deezer) for the user's taste, plus charts.
 * Deezer and Apple give names only; "q:" tracks are found on YouTube when they start.
 */
class WaveRecommender(private val repo: OnlineSearchRepository) {
    private val http = OkHttpClient.Builder().callTimeout(6, TimeUnit.SECONDS).build()

    suspend fun recommend(
        favorites: List<TrackEntity>,
        topArtists: List<String>,
        genre: String?
    ): List<SearchTrackCandidate> = coroutineScope {
        val popular = async(Dispatchers.IO) { popular(genre) }
        // A chosen genre means that genre only: taste sources ignore genres.
        if (genre != null) return@coroutineScope popular.await().shuffled()

        val similar = async(Dispatchers.IO) {
            val names = (topArtists + favorites.map { cleanArtist(it) }).distinct().shuffled().take(2)
            names.flatMap { byArtist(it) }
        }
        val mix = async {
            val seed = favorites.mapNotNull { videoId(it) }.randomOrNull()
            if (seed == null) emptyList() else repo.youtubeMix(seed)
        }
        val taste = (mix.await().shuffled().take(15) + similar.await().shuffled())
            .shuffled()
        val hits = popular.await().shuffled()
        if (taste.isEmpty()) return@coroutineScope hits

        // Two tracks by taste, then one hit.
        val result = mutableListOf<SearchTrackCandidate>()
        val a = taste.iterator()
        val b = hits.iterator()
        while (a.hasNext()) {
            result.add(a.next())
            if (a.hasNext()) result.add(a.next())
            if (b.hasNext()) result.add(b.next())
        }
        result
    }

    private fun videoId(t: TrackEntity): String? =
        Regex("(?:v=|youtu\\.be/|^yt:)([A-Za-z0-9_-]{11})")
            .find(t.pageUrl ?: t.streamUrl.orEmpty())?.groupValues?.get(1)

    private fun cleanArtist(t: TrackEntity): String {
        val name = if (" - " in t.title) t.title.substringBefore(" - ") else t.artist
        return name.replace(Regex("(?i)\\s*- topic$|vevo$|\\bofficial\\b"), "").trim()
    }

    private fun json(url: String): JSONObject? = runCatching {
        http.newCall(Request.Builder().url(url).build()).execute().use {
            if (it.isSuccessful) JSONObject(it.body?.string().orEmpty()) else null
        }
    }.getOrNull()

    private fun byArtist(name: String): List<SearchTrackCandidate> {
        val query = URLEncoder.encode(name, "UTF-8")
        val id = json("$DEEZER/search/artist?q=$query&limit=1")
            ?.optJSONArray("data")?.optJSONObject(0)?.optLong("id") ?: return emptyList()
        val related = json("$DEEZER/artist/$id/related?limit=10")?.optJSONArray("data")
        val ids = (0 until (related?.length() ?: 0))
            .mapNotNull { related?.optJSONObject(it)?.optLong("id") }
            .shuffled().take(3)
        return deezerTracks("$DEEZER/artist/$id/top?limit=5", null) +
            ids.flatMap { deezerTracks("$DEEZER/artist/$it/top?limit=4", null) }
    }

    private fun popular(genre: String?): List<SearchTrackCandidate> {
        val url = when (genre) {
            "Поп" -> "$DEEZER/chart/132/tracks?limit=50"
            "Рок" -> "$DEEZER/chart/152/tracks?limit=50"
            "Рэп" -> "$DEEZER/chart/116/tracks?limit=50"
            "Электроника" -> "$DEEZER/chart/106/tracks?limit=50"
            "Спокойное" -> "$DEEZER/search?q=chill%20acoustic&limit=50"
            "Ночь" -> "$DEEZER/search?q=late%20night%20chill&limit=50"
            else -> "$DEEZER/chart/0/tracks?limit=50"
        }
        return deezerTracks(url, genre).ifEmpty { appleChart(genre) }
    }

    private fun deezerTracks(url: String, genre: String?): List<SearchTrackCandidate> {
        val data = json(url)?.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            val item = data.optJSONObject(i) ?: return@mapNotNull null
            candidate(
                item.optJSONObject("artist")?.optString("name").orEmpty(),
                item.optString("title"),
                genre,
                item.optLong("duration") * 1000L,
                item.optJSONObject("album")?.optString("cover_medium")
            )
        }
    }

    /** Backup for regions where Deezer does not answer. */
    private fun appleChart(genre: String?): List<SearchTrackCandidate> {
        val id = when (genre) {
            "Поп" -> "/genre=14"
            "Рок" -> "/genre=21"
            "Рэп" -> "/genre=18"
            "Электроника" -> "/genre=7"
            null -> ""
            else -> return emptyList()
        }
        val country = java.util.Locale.getDefault().country.lowercase().ifBlank { "us" }
        val entries = json("https://itunes.apple.com/$country/rss/topsongs/limit=50$id/json")
            ?.optJSONObject("feed")?.optJSONArray("entry") ?: return emptyList()
        return (0 until entries.length()).mapNotNull { i ->
            val e = entries.optJSONObject(i) ?: return@mapNotNull null
            candidate(
                e.optJSONObject("im:artist")?.optString("label").orEmpty(),
                e.optJSONObject("im:name")?.optString("label").orEmpty(),
                genre, 0L, null
            )
        }
    }

    private fun candidate(artist: String, title: String, genre: String?, durationMs: Long, art: String?) =
        if (artist.isBlank() || title.isBlank()) null else SearchTrackCandidate(
            title = title,
            artist = artist,
            genre = genre ?: "Без жанра",
            durationMs = durationMs,
            source = "YT",
            streamUrl = "q:$artist - $title",
            pageUrl = null,
            artworkUrl = art,
            bitrateKbps = 128,
            isFullStream = true
        )

    private companion object {
        const val DEEZER = "https://api.deezer.com"
    }
}
