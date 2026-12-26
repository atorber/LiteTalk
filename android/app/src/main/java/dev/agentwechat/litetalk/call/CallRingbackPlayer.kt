package dev.agentwechat.litetalk.call

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import dev.agentwechat.litetalk.R

/**
 * Plays:
 * 1. The bundled soft outgoing ringback tone (`res/raw/agent_wechat_soft_ring.wav`, shared with iOS)
 *    while an outgoing VoIP call is in `CallPhase.Dialing`.
 * 2. Online RingBack clip previews (with optional start/end timestamp clipping) inside RingBack settings.
 */
internal class CallRingbackPlayer(
    private val context: Context,
) : AutoCloseable {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var outgoingPlayer: MediaPlayer? = null
    private var previewPlayer: MediaPlayer? = null
    private var previewStopRunnable: Runnable? = null

    @Volatile
    var previewingId: String? = null
        private set

    fun startOutgoingRingback(useSpeaker: Boolean = false) {
        stopOutgoingRingback()
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(
                    if (useSpeaker) {
                        AudioAttributes.USAGE_NOTIFICATION_RINGTONE
                    } else {
                        AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
                    },
                )
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val afd = context.resources.openRawResourceFd(R.raw.agent_wechat_soft_ring) ?: return
            val mp = MediaPlayer()
            try {
                mp.setAudioAttributes(attrs)
                mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                afd.close()
                mp.isLooping = true
                mp.setVolume(0.55f, 0.55f)
                mp.prepare()
                mp.start()
                outgoingPlayer = mp
            } catch (t: Throwable) {
                runCatching { afd.close() }
                runCatching { mp.release() }
                throw t
            }
        }
    }

    fun stopOutgoingRingback() {
        val mp = outgoingPlayer ?: return
        outgoingPlayer = null
        runCatching {
            if (mp.isPlaying) mp.stop()
        }
        runCatching { mp.release() }
    }

    fun startPreview(
        ringId: String,
        audioUrl: String,
        startSec: Int = 0,
        endSec: Int = 0,
        onStateChanged: (String?) -> Unit = {},
    ) {
        stopPreview(onStateChanged)
        if (audioUrl.isBlank()) return
        previewingId = ringId
        onStateChanged(ringId)
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val mp = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(audioUrl)
                setOnPreparedListener { player ->
                    if (startSec > 0) {
                        runCatching { player.seekTo(startSec * 1000) }
                    }
                    player.start()
                    if (endSec > startSec) {
                        val durationMs = ((endSec - startSec).coerceIn(3, 60)) * 1000L
                        val stopTask = Runnable { stopPreview(onStateChanged) }
                        previewStopRunnable = stopTask
                        mainHandler.postDelayed(stopTask, durationMs)
                    }
                }
                setOnCompletionListener {
                    stopPreview(onStateChanged)
                }
                setOnErrorListener { _, _, _ ->
                    stopPreview(onStateChanged)
                    true
                }
                prepareAsync()
            }
            previewPlayer = mp
        }.onFailure {
            stopPreview(onStateChanged)
        }
    }

    fun stopPreview(onStateChanged: (String?) -> Unit = {}) {
        previewStopRunnable?.let { mainHandler.removeCallbacks(it) }
        previewStopRunnable = null
        val mp = previewPlayer
        previewPlayer = null
        if (mp != null) {
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
        if (previewingId != null) {
            previewingId = null
            onStateChanged(null)
        }
    }

    override fun close() {
        stopOutgoingRingback()
        stopPreview()
    }
}
