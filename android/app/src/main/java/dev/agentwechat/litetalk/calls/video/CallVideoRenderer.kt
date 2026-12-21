package dev.agentwechat.litetalk.calls.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import dev.agentwechat.litetalk.native.XmNative
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 对方视频下行：`xm_call_video_pop` → Annex-B 校验 / 转 AVCC → MediaCodec 解码 → Surface。
 *
 * - 只在真的拿到 Surface 后才配置解码器；Surface 回来/丢掉会 flush 并重新请求关键帧；
 * - reset flag 会被 [CallVideoSamples] 当作清空格式，下一帧（必须是完整关键帧）重建解码器；
 * - 所有失败都只影响当前帧，并立刻 `callVideoRequestKeyframe` 等下一枚关键帧。
 */
internal class CallVideoRenderer(
    private val port: Long,
    private val onState: (State) -> Unit,
) {
    data class State(
        val hasVideo: Boolean = false,
        val rotation: Int = 0,
        val aspectRatio: Float = 4f / 3f,
        val submitted: Int = 0,
        val rejected: Int = 0,
        val lastError: String? = null,
    )

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private val samples = CallVideoSamples()

    @Volatile private var surface: Surface? = null
    @Volatile private var surfaceDirty = false
    private var decoder: MediaCodec? = null
    private var decoderCodec = 0
    private var decoderCsd: List<ByteArray> = emptyList()
    private var needsKeyframe = true
    private var decodedWidth = 640
    private var decodedHeight = 480
    private var rotation = 0
    private var submitted = 0
    private var rejected = 0
    private var lastError: String? = null
    private var lastState: State? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({ loop() }, "LiteTalkCallVideoRender").also { it.start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        thread?.interrupt()
        try {
            thread?.join(1000)
        } catch (_: InterruptedException) {
        }
        thread = null
        releaseDecoder()
    }

    /** SurfaceView 的 Surface；null 表示画面不可见，立刻释放解码器。 */
    fun setSurface(value: Surface?) {
        if (surface === value) return
        surface = value
        surfaceDirty = true
    }

    private fun loop() {
        val meta = LongArray(4)
        while (running.get()) {
            if (surfaceDirty) {
                surfaceDirty = false
                runCatching { applySurfaceChange() }
            }
            drainOutput()
            val payload = try {
                XmNative.callVideoPop(port, meta)
            } catch (_: Throwable) {
                null
            }
            if (payload == null || payload.isEmpty()) {
                if (payload == null) {
                    try {
                        Thread.sleep(4)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                continue
            }
            handleFrame(payload, meta[0], meta[1].toInt(), meta[2].toInt(), meta[3].toInt())
            drainOutput()
        }
    }

    private fun handleFrame(payload: ByteArray, timestampMs: Long, codec: Int, orientation: Int, flags: Int) {
        val sample = try {
            samples.sample(payload, timestampMs, codec, orientation, flags)
        } catch (error: CallVideoSampleException) {
            rejected += 1
            lastError = error.error.name
            publishState()
            if (error.error == CallVideoError.MISSING_KEYFRAME || error.error == CallVideoError.INVALID_FORMAT) {
                requestKeyframe()
            } else {
                samples.clear()
                requestKeyframe()
            }
            return
        }
        rotation = if (sample.orientation == 1) 90 else 0
        val visible = surface != null
        if (!visible) {
            publishState()
            return
        }
        if (decoder == null || sample.formatChanged || decoderCodec != sample.codec) {
            configureDecoder(sample.format)
        }
        val d = decoder ?: return
        if (needsKeyframe && !sample.keyframe) return
        val inputIndex = try {
            d.dequeueInputBuffer(0)
        } catch (_: IllegalStateException) {
            return
        }
        if (inputIndex < 0) {
            if (sample.keyframe) { needsKeyframe = true; requestKeyframe() }
            return
        }
        val buffer = try { d.getInputBuffer(inputIndex) } catch (_: IllegalStateException) { null } ?: return
        buffer.clear()
        buffer.put(sample.bytes)
        try {
            d.queueInputBuffer(
                inputIndex,
                0,
                sample.bytes.size,
                sample.timestampMs * 1000L,
                if (sample.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
            )
        } catch (_: IllegalStateException) {
            return
        }
        needsKeyframe = false
    }

    private fun configureDecoder(format: CallVideoFormat) {
        val target = surface ?: return
        releaseDecoder()
        try {
            val mediaFormat = MediaFormat.createVideoFormat(format.mime, DECODER_WIDTH, DECODER_HEIGHT)
            for (i in 0 until format.csdCount) {
                mediaFormat.setByteBuffer("csd-$i", ByteBuffer.wrap(format.csd(i)))
            }
            val codec = MediaCodec.createDecoderByType(format.mime)
            codec.configure(mediaFormat, target, null, 0)
            codec.start()
            decoder = codec
            decoderCodec = format.codec
            decoderCsd = format.parameterSets.map { it.copyOf() }
            needsKeyframe = true
            lastError = null
            publishState()
        } catch (error: Exception) {
            lastError = error.message ?: "decoder"
            rejected += 1
            releaseDecoder()
            publishState()
        }
    }

    private fun releaseDecoder() {
        val codec = decoder ?: return
        decoder = null
        decoderCodec = 0
        decoderCsd = emptyList()
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    private fun applySurfaceChange() {
        val target = surface
        releaseDecoder()
        needsKeyframe = true
        if (target != null) {
            val format = samples.format
            if (format != null) configureDecoder(format)
            requestKeyframe()
        }
        publishState()
    }

    private fun drainOutput() {
        val codec = decoder ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = try {
                codec.dequeueOutputBuffer(info, 0)
            } catch (_: IllegalStateException) {
                return
            }
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val output = codec.outputFormat
                    val width = output.getInteger(MediaFormat.KEY_WIDTH)
                    val height = output.getInteger(MediaFormat.KEY_HEIGHT)
                    if (width > 0 && height > 0) {
                        decodedWidth = width
                        decodedHeight = height
                        publishState()
                    }
                }
                index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> continue
                index >= 0 -> {
                    codec.releaseOutputBuffer(index, true)
                    submitted += 1
                    publishState()
                }
            }
        }
    }

    private fun requestKeyframe() {
        needsKeyframe = true
        runCatching { XmNative.callVideoRequestKeyframe(port) }
    }

    private fun publishState() {
        val next = State(
            hasVideo = submitted > 0 && surface != null,
            rotation = rotation,
            aspectRatio = if (decodedHeight > 0) decodedWidth.toFloat() / decodedHeight.toFloat() else 4f / 3f,
            submitted = submitted,
            rejected = rejected,
            lastError = lastError,
        )
        if (next != lastState) {
            lastState = next
            onState(next)
        }
    }

    private companion object {
        const val DECODER_WIDTH = 640
        const val DECODER_HEIGHT = 480
    }
}
