package com.kluch.player

import android.app.Application
import androidx.room.Room
import com.kluch.player.data.KluchDatabase
import com.kluch.player.data.KluchPrefs
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class KluchApp : Application() {
    lateinit var database: KluchDatabase
        private set
    lateinit var prefs: KluchPrefs
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        database = Room.databaseBuilder(
            this,
            KluchDatabase::class.java,
            "kluch.db"
        )
            .fallbackToDestructiveMigration()
            .build()
        prefs = KluchPrefs(this)

        appScope.launch {
            runCatching {
                YoutubeDL.getInstance().init(this@KluchApp)
            }
        }
    }
}
