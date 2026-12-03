package com.ymuncensored.web.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import com.ymuncensored.web.R
import com.ymuncensored.web.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class WebMediaSnapshot(
    val title: String,
    val artist: String,
    val album: String,
    val artworkUrl: String,
    val durationMs: Long,
    val positionMs: Long,
    val playing: Boolean,
    val liked: Boolean,
)

class WebPlaybackService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var notificationManager: NotificationManager
    private lateinit var mediaSession: MediaSession
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastSnapshot: WebMediaSnapshot? = null
    private var lastArtworkUrl: String = ""
    private var cachedArtwork: Bitmap? = null
    private var isForeground: Boolean = false

    private val artClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                commandListener?.invoke("pause", 0L)
            }
        }
    }

    private val sessionCallback = object : MediaSession.Callback() {
        override fun onPlay() { commandListener?.invoke("play", 0L) }
        override fun onPause() { commandListener?.invoke("pause", 0L) }
        override fun onSkipToNext() { commandListener?.invoke("next", 0L) }
        override fun onSkipToPrevious() { commandListener?.invoke("prev", 0L) }
        override fun onSeekTo(pos: Long) { commandListener?.invoke("seek", pos) }
        override fun onCustomAction(action: String, extras: Bundle?) {
            when (action) {
                ACTION_LIKE -> commandListener?.invoke("like", 0L)
                ACTION_DISLIKE -> commandListener?.invoke("dislike", 0L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "YmUnCensored::WebPlayback")

        mediaSession = MediaSession(this, "YmUnCensoredWebSession").apply {
            setCallback(sessionCallback)
            isActive = true
        }
        registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        activeInstance = null
        scope.cancel()
        runCatching { unregisterReceiver(noisyReceiver) }
        releaseWakeLock()
        mediaSession.isActive = false
        mediaSession.release()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Synchronized
    fun updateMedia(snap: WebMediaSnapshot) {
        if (snap.title.isBlank()) return
        lastSnapshot = snap

        if (snap.playing) acquireWakeLock() else releaseWakeLock()

        if (snap.artworkUrl.isNotBlank() && snap.artworkUrl != lastArtworkUrl) {
            lastArtworkUrl = snap.artworkUrl
            loadArtworkAsync(snap.artworkUrl)
        }
        publishSessionAndNotification(snap, cachedArtwork)
    }

    private fun loadArtworkAsync(url: String) {
        scope.launch {
            val bmp = runCatching {
                val req = Request.Builder().url(url).get().build()
                artClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes() ?: return@use null
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
            }.getOrNull()
            if (bmp != null) {
                synchronized(this@WebPlaybackService) {
                    if (lastArtworkUrl == url) {
                        cachedArtwork = bmp
                        lastSnapshot?.let { publishSessionAndNotification(it, bmp) }
                    }
                }
            }
        }
    }

    private fun publishSessionAndNotification(snap: WebMediaSnapshot, cover: Bitmap?) {
        val metaBuilder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, snap.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, snap.artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, snap.album)
        if (snap.durationMs > 0L) {
            metaBuilder.putLong(MediaMetadata.METADATA_KEY_DURATION, snap.durationMs)
        }
        if (cover != null) {
            metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover)
        }
        mediaSession.setMetadata(metaBuilder.build())

        val pbState = if (snap.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO

        val pbBuilder = PlaybackState.Builder()
            .setActions(actions)
            .setState(pbState, snap.positionMs.coerceAtLeast(0L), if (snap.playing) 1f else 0f)
            .addCustomAction(
                PlaybackState.CustomAction.Builder(
                    ACTION_DISLIKE,
                    getString(R.string.action_dislike),
                    R.drawable.ic_dislike,
                ).build(),
            )
            .addCustomAction(
                PlaybackState.CustomAction.Builder(
                    ACTION_LIKE,
                    getString(R.string.action_like),
                    if (snap.liked) R.drawable.ic_like_filled else R.drawable.ic_like_outline,
                ).build(),
            )
        mediaSession.setPlaybackState(pbBuilder.build())

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notifBuilder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_wave)
            .setContentTitle(snap.title)
            .setContentText(snap.artist)
            .setContentIntent(openIntent)
            .setOngoing(snap.playing)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setStyle(Notification.MediaStyle().setMediaSession(mediaSession.sessionToken))
        if (cover != null) {
            notifBuilder.setLargeIcon(cover)
        }
        val notif = notifBuilder.build()

        if (!isForeground) {
            val started = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
            }.isSuccess
            if (started) {
                isForeground = true
            } else {
                notificationManager.notify(NOTIF_ID, notif)
            }
        } else {
            notificationManager.notify(NOTIF_ID, notif)
        }
    }

    private fun acquireWakeLock() {
        val wl = wakeLock ?: return
        if (!wl.isHeld) runCatching { wl.acquire(4L * 60L * 60L * 1000L) }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock ?: return
        if (wl.isHeld) runCatching { wl.release() }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Воспроизведение Я.Музыка UnCensored",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(ch)
        }
    }

    companion object {
        private const val CHANNEL_ID = "ym_web_playback"
        private const val NOTIF_ID = 4710
        private const val ACTION_DISLIKE = "com.ymuncensored.web.DISLIKE"
        private const val ACTION_LIKE = "com.ymuncensored.web.LIKE"

        @Volatile
        var activeInstance: WebPlaybackService? = null

        @Volatile
        var commandListener: ((cmd: String, arg: Long) -> Unit)? = null

        fun start(context: Context) {
            val intent = Intent(context, WebPlaybackService::class.java)
            runCatching { context.startService(intent) }
        }
    }
}
