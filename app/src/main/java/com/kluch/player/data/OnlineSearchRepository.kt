"ambient" in r  "chill" in r  "calm" in r || "acoustic" in r -> "Спокойное"
            "rock" in r  "metal" in r  "punk" in r -> "Рок"
            "hip" in r || "rap" in r -> "Рэп"
            "electronic" in r  "edm" in r  "synth" in r -> "Электроника"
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
