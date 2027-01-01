package com.kluch.player.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class KluchPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("kluch_prefs", Context.MODE_PRIVATE)

    var theme: KluchThemeId
        get() = runCatching {
            KluchThemeId.valueOf(prefs.getString("theme", KluchThemeId.CLASSIC.name).orEmpty())
        }.getOrDefault(KluchThemeId.CLASSIC)
        set(value) = prefs.edit().putString("theme", value.name).apply()

    var snowEnabled: Boolean
        get() = prefs.getBoolean("snow_enabled", true)
        set(value) = prefs.edit().putBoolean("snow_enabled", value).apply()

    var nightCalmMode: Boolean
        get() = prefs.getBoolean("night_calm_mode", false)
        set(value) = prefs.edit().putBoolean("night_calm_mode", value).apply()

    var soundcloudEnabled: Boolean
        get() = prefs.getBoolean("soundcloud_enabled", true)
        set(value) = prefs.edit().putBoolean("soundcloud_enabled", value).apply()

    var skipUnder60Sec: Boolean
        get() = prefs.getBoolean("skip_under_60_sec", true)
        set(value) = prefs.edit().putBoolean("skip_under_60_sec", value).apply()

    var mobileBufferGb: Int
        get() = prefs.getInt("mobile_buffer_gb", 2)
        set(value) = prefs.edit().putInt("mobile_buffer_gb", value.coerceAtLeast(1)).apply()

    var wifiBufferGb: Int
        get() = prefs.getInt("wifi_buffer_gb", 8)
        set(value) = prefs.edit().putInt("wifi_buffer_gb", value.coerceAtLeast(1)).apply()

    var customFeedUrl: String
        get() = prefs.getString("custom_feed_url", "").orEmpty()
        set(value) = prefs.edit().putString("custom_feed_url", value.trim()).apply()

    fun getWavePresets(): List<WavePreset> {
        val raw = prefs.getString("wave_presets", null) ?: return defaultPresets()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(
                        WavePreset(
                            id = obj.optString("id"),
                            title = obj.optString("title"),
                            genre = obj.optString("genre").ifBlank { null },
                            nightCalm = obj.optBoolean("nightCalm", false),
                            soundcloudEnabled = obj.optBoolean("soundcloudEnabled", true)
                        )
                    )
                }
            }.ifEmpty { defaultPresets() }
        }.getOrElse { defaultPresets() }
    }

    fun saveWavePreset(preset: WavePreset) {
        val current = getWavePresets().filterNot { it.id == preset.id }
        val updated = listOf(preset) + current.take(7)
        val arr = JSONArray()
        updated.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("title", p.title)
                    put("genre", p.genre ?: "")
                    put("nightCalm", p.nightCalm)
                    put("soundcloudEnabled", p.soundcloudEnabled)
                }
            )
        }
        prefs.edit().putString("wave_presets", arr.toString()).apply()
    }

    private fun defaultPresets(): List<WavePreset> = listOf(
        WavePreset("night_drive", "Ночной драйв", "Ночь", nightCalm = true, soundcloudEnabled = true),
        WavePreset("clean_chill", "Чилл без SC", "Спокойное", nightCalm = false, soundcloudEnabled = false),
        WavePreset("wave_mix", "Эфир микс", null, nightCalm = false, soundcloudEnabled = true)
    )
}
