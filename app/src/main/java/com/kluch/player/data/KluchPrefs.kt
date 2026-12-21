package com.kluch.player.data

import android.content.Context

enum class KluchThemeId(val title: String) {
    CLASSIC("Классика"),
    NIGHT("Ночь"),
    SUNSET("Закат"),
    WINTER("Зима")
}

class KluchPrefs(context: Context) {
    private val sp = context.getSharedPreferences("kluch_settings", Context.MODE_PRIVATE)

    var theme: KluchThemeId
        get() = runCatching {
            KluchThemeId.valueOf(sp.getString("theme", KluchThemeId.CLASSIC.name)!!)
        }.getOrDefault(KluchThemeId.CLASSIC)
        set(value) = sp.edit().putString("theme", value.name).apply()

    var snowEnabled: Boolean
        get() = sp.getBoolean("snow_enabled", false)
        set(value) = sp.edit().putBoolean("snow_enabled", value).apply()

    var nightCalmMode: Boolean
        get() = sp.getBoolean("night_calm_mode", true)
        set(value) = sp.edit().putBoolean("night_calm_mode", value).apply()

    var skipUnder60Sec: Boolean
        get() = sp.getBoolean("skip_under_60", true)
        set(value) = sp.edit().putBoolean("skip_under_60", value).apply()

    var mobileBufferGb: Int
        get() = sp.getInt("mobile_buffer_gb", 2)
        set(value) = sp.edit().putInt("mobile_buffer_gb", value).apply()

    var wifiBufferGb: Int
        get() = sp.getInt("wifi_buffer_gb", 5)
        set(value) = sp.edit().putInt("wifi_buffer_gb", value).apply()

    var customFeedUrl: String
        get() = sp.getString("custom_feed_url", "") ?: ""
        set(value) = sp.edit().putString("custom_feed_url", value.trim()).apply()
}
