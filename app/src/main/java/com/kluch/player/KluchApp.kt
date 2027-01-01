package com.kluch.player

import android.app.Application
import com.kluch.player.data.KluchDatabase
import com.kluch.player.data.KluchPrefs
import com.kluch.player.data.OnlineSearchRepository
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit

class KluchApp : Application() {
    lateinit var database: KluchDatabase
        private set
    lateinit var prefs: KluchPrefs
        private set
    /** One instance for the screen and the playback service, so they share the URL cache. */
    lateinit var searchRepo: OnlineSearchRepository
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        database = KluchDatabase.build(this)
        prefs = KluchPrefs(this)

        val ytDlpReady = appScope.async {
            runCatching { YoutubeDL.getInstance().init(this@KluchApp) }.isSuccess
        }
        searchRepo = OnlineSearchRepository(awaitYtDlp = { ytDlpReady.await() })
        searchRepo.refreshPipedInstances()

        appScope.launch {
            if (ytDlpReady.await()) updateYtDlp()
        }
    }

    /**
     * YouTube changes often, so the bundled yt-dlp goes stale. Updates it once a day
     * and restores the previous file if the new one does not start.
     */
    private fun updateYtDlp() {
        val state = getSharedPreferences("kluch_ytdlp", MODE_PRIVATE)
        if (state.getBoolean("blocked", false)) return
        if (System.currentTimeMillis() - state.getLong("checked", 0L) < TimeUnit.DAYS.toMillis(1)) return

        val binary = File(noBackupFilesDir, "youtubedl-android/yt-dlp/yt-dlp")
        val backup = File(cacheDir, "yt-dlp.bak")
        runCatching {
            if (binary.exists()) binary.copyTo(backup, overwrite = true)
            YoutubeDL.getInstance().updateYoutubeDL(this)
            val check = YoutubeDLRequest(emptyList<String>())
            check.addOption("--version")
            val works = runCatching { YoutubeDL.getInstance().execute(check) }.isSuccess
            if (!works && backup.exists()) {
                // Usually the library's Python is too old: update the library in Gradle.
                backup.copyTo(binary, overwrite = true)
                state.edit().putBoolean("blocked", true).apply()
            }
            state.edit().putLong("checked", System.currentTimeMillis()).apply()
        }
        backup.delete()
    }
}
