package com.kluch.player

import android.app.Application
import com.kluch.player.data.KluchDatabase
import com.kluch.player.data.KluchPrefs

class KluchApp : Application() {
    lateinit var database: KluchDatabase
        private set
    lateinit var prefs: KluchPrefs
        private set

    override fun onCreate() {
        super.onCreate()
        database = KluchDatabase.build(this)
        prefs = KluchPrefs(this)
    }
}
