package com.kluch.player.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.kluch.player.KluchApp
import com.kluch.player.MainActivity
import com.kluch.player.data.OnlineSearchRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.FileNotFoundException
import java.io.InterruptedIOException

/**
 * A queue item for an online track carries kluch://track/<id>?s=...&p=...
 * The real audio URL is looked up only when the player opens it, so the queue
 * never holds expired links and keeps working while the UI is closed.
 */
object StreamUri {
    const val SCHEME = "kluch"

    fun build(trackId: Long, streamUrl: String?, pageUrl: String?): Uri =
        Uri.Builder()
            .scheme(SCHEME)
            .authority("track")
            .appendPath(trackId.toString())
            .appendQueryParameter("s", streamUrl.orEmpty())
            .appendQueryParameter("p", pageUrl.orEmpty())
            .build()

    fun streamUrl(uri: Uri): String = uri.getQueryParameter("s").orEmpty()

    fun pageUrl(uri: Uri): String = uri.getQueryParameter("p").orEmpty()
}

/** FileNotFoundException is not retried by the loader: the resolver already tried every source. */
private class ResolveFailedException : FileNotFoundException("Не удалось получить аудиопоток")

@OptIn(UnstableApi::class)
class KluchPlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var repo: OnlineSearchRepository
    private var prefetchJob: Job? = null
    private var prefetchingId: String? = null
    private var currentId: String? = null
    private var retriedId: String? = null
    private var failuresInRow = 0

    override fun onCreate() {
        super.onCreate()
        repo = (application as KluchApp).searchRepo

        val http = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(5_000)
            .setReadTimeoutMs(10_000)
            .setAllowCrossProtocolRedirects(true)
        val resolving = ResolvingDataSource.Factory(
            DefaultDataSource.Factory(this, http),
            ResolvingDataSource.Resolver { spec ->
                if (spec.uri.scheme != StreamUri.SCHEME) {
                    spec
                } else {
                    // Runs on the player's loading thread, which may block.
                    val url = try {
                        runBlocking {
                            repo.resolveFreshStreamUrl(StreamUri.streamUrl(spec.uri), StreamUri.pageUrl(spec.uri))
                        }
                    } catch (e: InterruptedException) {
                        throw InterruptedIOException()
                    }
                    spec.withUri(Uri.parse(url ?: throw ResolveFailedException()))
                }
            }
        )
        val errorPolicy = object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val code = (loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                // A dead link stays dead: go to the fallback instead of retrying it.
                return if (code == 403 || code == 404 || code == 410) {
                    C.TIME_UNSET
                } else {
                    super.getRetryDelayMsFor(loadErrorInfo)
                }
            }
        }

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(resolving).setLoadErrorHandlingPolicy(errorPolicy))
            .setLoadControl(
                DefaultLoadControl.Builder()
                    // Start after 0.7 s of audio is buffered.
                    .setBufferDurationsMs(15_000, 50_000, 700, 1_500)
                    .build()
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.addListener(playerListener(player))

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(openAppIntent)
            .build()
    }

    private fun playerListener(player: ExoPlayer) = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (mediaItem?.mediaId != currentId) {
                currentId = mediaItem?.mediaId
                retriedId = null
            }
            prefetchNext(player)
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            prefetchNext(player)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
                failuresInRow = 0
                prefetchNext(player)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            recover(player, error)
        }
    }

    /** Resolves the next track while the current one plays, so the switch is instant. */
    private fun prefetchNext(player: ExoPlayer) {
        // While the current track is still loading, do not compete with it.
        if (player.playbackState != Player.STATE_READY) return
        val index = player.nextMediaItemIndex
        if (index == C.INDEX_UNSET) return
        val item = player.getMediaItemAt(index)
        val source = item.requestMetadata.mediaUri?.takeIf { it.scheme == StreamUri.SCHEME } ?: return
        if (item.mediaId == prefetchingId && prefetchJob?.isActive == true) return
        prefetchJob?.cancel()
        prefetchingId = item.mediaId
        prefetchJob = scope.launch {
            val url = repo.resolveFreshStreamUrl(StreamUri.streamUrl(source), StreamUri.pageUrl(source))
                ?: return@launch
            // HLS needs its own media source, so the item is swapped in advance.
            if (isHls(url) && index < player.mediaItemCount && index != player.currentMediaItemIndex) {
                val queued = player.getMediaItemAt(index)
                if (queued.mediaId == item.mediaId && queued.localConfiguration?.uri?.toString() != url) {
                    player.replaceMediaItem(index, queued.asHls(url))
                }
            }
        }
    }

    private fun recover(player: ExoPlayer, error: PlaybackException) {
        val item = player.currentMediaItem ?: return
        val index = player.currentMediaItemIndex
        val source = item.requestMetadata.mediaUri?.takeIf { it.scheme == StreamUri.SCHEME }
        val resolveFailed = generateSequence<Throwable>(error) { it.cause }.any { it is ResolveFailedException }

        // No network: keep the track and the position instead of skipping through the queue.
        if (source != null && !isOnline()) return

        if (source != null && !resolveFailed) {
            val streamUrl = StreamUri.streamUrl(source)
            val pageUrl = StreamUri.pageUrl(source)
            val cached = repo.cachedStreamUrl(streamUrl, pageUrl)
            val playingUri = item.localConfiguration?.uri?.toString()
            if (cached != null && isHls(cached) && playingUri != cached) {
                // An HLS link was opened as a plain file: reopen it with the right type.
                player.replaceMediaItem(index, item.asHls(cached))
                player.prepare()
                return
            }
            if (retriedId != item.mediaId) {
                retriedId = item.mediaId
                repo.reportPlaybackFailure(streamUrl, pageUrl)
                if (playingUri != source.toString()) {
                    player.replaceMediaItem(index, item.buildUpon().setUri(source).setMimeType(null).build())
                }
                player.prepare()
                return
            }
        }

        failuresInRow++
        if (failuresInRow < 3 && player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
            player.prepare()
        }
    }

    private fun isOnline(): Boolean {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun isHls(url: String): Boolean = url.substringBefore('?').contains(".m3u8", ignoreCase = true)

    private fun MediaItem.asHls(url: String): MediaItem =
        buildUpon().setUri(url).setMimeType(MimeTypes.APPLICATION_M3U8).build()

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_ENDED
        ) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }
}
