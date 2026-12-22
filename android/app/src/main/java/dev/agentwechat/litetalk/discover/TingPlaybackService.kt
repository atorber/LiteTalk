package dev.agentwechat.litetalk.discover

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.agentwechat.litetalk.MainActivity
import dev.agentwechat.litetalk.R

/** Shared observable playback state between [TingPlaybackService] and [TingScreen]. */
internal object TingPlaybackState {
    var trackId by mutableStateOf<String?>(null)
    var title by mutableStateOf("")
    var author by mutableStateOf("")
    var streamUrl by mutableStateOf("")
    var isPlaying by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
}

/**
 * Foreground audio playback service for Discover -> 听一听 (Ting).
 * Keeps playback alive across screen navigation and lock screen with notification bar Play/Pause/Stop controls.
 */
class TingPlaybackService : Service() {
    private var mediaPlayer: MediaPlayer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> {
                val url = intent.getStringExtra(EXTRA_URL).orEmpty()
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "听一听" }
                val author = intent.getStringExtra(EXTRA_AUTHOR).orEmpty().ifBlank { "小而美音频" }
                val trackId = intent.getStringExtra(EXTRA_TRACK_ID).orEmpty()
                if (url.isNotBlank()) {
                    startTrack(trackId, title, author, url)
                }
            }
            ACTION_TOGGLE -> {
                val mp = mediaPlayer
                if (mp != null) {
                    if (mp.isPlaying) {
                        mp.pause()
                        TingPlaybackState.isPlaying = false
                    } else {
                        mp.start()
                        TingPlaybackState.isPlaying = true
                    }
                    postNotification()
                }
            }
            ACTION_STOP -> {
                stopPlaybackAndSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startTrack(trackId: String, title: String, author: String, url: String) {
        releasePlayer()
        TingPlaybackState.trackId = trackId
        TingPlaybackState.title = title
        TingPlaybackState.author = author
        TingPlaybackState.streamUrl = url
        TingPlaybackState.error = null
        TingPlaybackState.isPlaying = false

        promoteForeground(buildNotification(title, author, playing = true))

        val mp = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build(),
            )
            setOnPreparedListener { player ->
                player.start()
                TingPlaybackState.isPlaying = true
                postNotification()
            }
            setOnCompletionListener {
                TingPlaybackState.isPlaying = false
                postNotification()
            }
            setOnErrorListener { _, _, _ ->
                TingPlaybackState.isPlaying = false
                TingPlaybackState.error = "音频流播放失败"
                postNotification()
                true
            }
            runCatching {
                setDataSource(url)
                prepareAsync()
            }.onFailure { err ->
                TingPlaybackState.error = err.message ?: "无法加载音频流"
                TingPlaybackState.isPlaying = false
                postNotification()
            }
        }
        mediaPlayer = mp
    }

    private fun promoteForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun postNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(
            NOTIFICATION_ID,
            buildNotification(
                title = TingPlaybackState.title.ifBlank { "听一听" },
                author = TingPlaybackState.author.ifBlank { "小而美音频" },
                playing = TingPlaybackState.isPlaying,
            ),
        )
    }

    private fun buildNotification(title: String, author: String, playing: Boolean): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            301,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val toggleIntent = PendingIntent.getService(
            this,
            302,
            Intent(this, TingPlaybackService::class.java).apply { action = ACTION_TOGGLE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            303,
            Intent(this, TingPlaybackService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(author)
            .setOngoing(playing)
            .setSilent(true)
            .setContentIntent(openApp)
            .addAction(0, if (playing) "暂停" else "播放", toggleIntent)
            .addAction(0, "停止", stopIntent)
            .build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "听一听后台播放",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "保持听一听音乐与播客在后台播放并显示控制条"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun releasePlayer() {
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
    }

    private fun stopPlaybackAndSelf() {
        releasePlayer()
        TingPlaybackState.isPlaying = false
        TingPlaybackState.trackId = null
        TingPlaybackState.title = ""
        TingPlaybackState.author = ""
        TingPlaybackState.streamUrl = ""
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        releasePlayer()
        TingPlaybackState.isPlaying = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "litetalk_ting_playback"
        private const val NOTIFICATION_ID = 4109
        const val ACTION_PLAY = "dev.agentwechat.litetalk.ting.PLAY"
        const val ACTION_TOGGLE = "dev.agentwechat.litetalk.ting.TOGGLE"
        const val ACTION_STOP = "dev.agentwechat.litetalk.ting.STOP"
        const val EXTRA_TRACK_ID = "track_id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_AUTHOR = "author"
        const val EXTRA_URL = "url"

        fun play(context: Context, trackId: String, title: String, author: String, url: String) {
            val intent = Intent(context, TingPlaybackService::class.java).apply {
                action = ACTION_PLAY
                putExtra(EXTRA_TRACK_ID, trackId)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_AUTHOR, author)
                putExtra(EXTRA_URL, url)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun toggle(context: Context) {
            val intent = Intent(context, TingPlaybackService::class.java).apply {
                action = ACTION_TOGGLE
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, TingPlaybackService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
