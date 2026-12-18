package dev.agentwechat.litetalk.media

import android.media.Image
import android.media.MediaCodec
import android.media.MediaFormat
import java.nio.ByteBuffer
import kotlin.math.floor
import kotlin.math.min

/**
 * Platform half of the WXGF (a HEVC still wrapped in a WeChat container) decode
 * path. The Rust core parses the container, validates parameter sets and hands
 * over raw NAL units; this object runs them through MediaCodec and returns
 * tightly packed RGB888.
 *
 * Called from a Rust worker thread through `xm_decode_wxgf_still` in
 * `src/main/cpp/jni_bridge.c`, so it must not touch any Android view state.
 */
object WxgfStillDecoder {
    private const val MIME = "video/hevc"
    private const val START_CODE = 1 // 00 00 00 01
    private const val TIMEOUT_US = 10_000L
    private const val DEADLINE_MS = 8_000L

    /**
     * Returns `8-byte big-endian (width, height) + RGB888`, already scaled to
     * fit `maxWidth`×`maxHeight` (the canvas bounds the Rust caller allows), or
     * null when the device decoder cannot handle the stream.
     */
    @JvmStatic
    fun decodeStill(
        sets: Array<ByteArray>,
        sample: ByteArray,
        width: Int,
        height: Int,
        maxWidth: Int,
        maxHeight: Int,
    ): ByteArray? {
        if (width <= 0 || height <= 0 || maxWidth <= 0 || maxHeight <= 0) return null
        return try {
            decode(sets, sample, width, height, maxWidth, maxHeight)
        } catch (_: Throwable) {
            null
        }
    }

    private fun decode(
        sets: Array<ByteArray>,
        sample: ByteArray,
        width: Int,
        height: Int,
        maxWidth: Int,
        maxHeight: Int,
    ): ByteArray? {
        val csd = ByteArrayOutputStreamLike()
        for (set in sets) {
            if (set.isEmpty()) continue
            csd.writeStartCode()
            csd.write(set)
        }
        val annexB = toAnnexB(sample) ?: return null

        val codec = MediaCodec.createDecoderByType(MIME)
        try {
            val format = MediaFormat.createVideoFormat(MIME, width, height)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd.toByteArray()))
            codec.configure(format, null, null, 0)
            codec.start()

            val inputIndex = codec.dequeueInputBuffer(TIMEOUT_US)
            if (inputIndex < 0) return null
            val input = codec.getInputBuffer(inputIndex) ?: return null
            input.clear()
            input.put(annexB)
            codec.queueInputBuffer(
                inputIndex, 0, annexB.size, 0,
                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
            )

            val info = MediaCodec.BufferInfo()
            val deadline = System.currentTimeMillis() + DEADLINE_MS
            while (System.currentTimeMillis() < deadline) {
                when (val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                    else -> if (outIndex >= 0) {
                        var result: ByteArray? = null
                        try {
                            val image = codec.getOutputImage(outIndex)
                            if (image != null) {
                                result = rgbScaled(image, maxWidth, maxHeight)
                            }
                        } finally {
                            codec.releaseOutputBuffer(outIndex, false)
                        }
                        if (result != null) return result
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } finally {
            try {
                codec.stop()
            } catch (_: Throwable) {
            }
            codec.release()
        }
        return null
    }

    /** MediaCodec wants Annex-B start codes; the core hands us AVCC lengths. */
    private fun toAnnexB(sample: ByteArray): ByteArray? {
        val builder = ByteArrayOutputStreamLike(sample.size + 64)
        var at = 0
        while (at + 4 <= sample.size) {
            val len = ((sample[at].toInt() and 0xFF) shl 24) or
                ((sample[at + 1].toInt() and 0xFF) shl 16) or
                ((sample[at + 2].toInt() and 0xFF) shl 8) or
                (sample[at + 3].toInt() and 0xFF)
            at += 4
            if (len <= 0 || at + len > sample.size) return null
            builder.writeStartCode()
            builder.write(sample, at, len)
            at += len
        }
        if (at != sample.size || builder.size() == 0) return null
        return builder.toByteArray()
    }

    /**
     * Converts the decoder's YUV_420_888 image to RGB888 with nearest-neighbour
     * downscaling, and prepends the big-endian dimension header the C hook
     * parses. One pass, no full-size intermediate bitmap.
     */
    private fun rgbScaled(image: Image, maxWidth: Int, maxHeight: Int): ByteArray? {
        val sourceWidth = image.width
        val sourceHeight = image.height
        if (sourceWidth <= 0 || sourceHeight <= 0) return null
        val planes = image.planes
        if (planes.size < 3) return null

        val scale = min(1.0, min(maxWidth.toDouble() / sourceWidth, maxHeight.toDouble() / sourceHeight))
        val outWidth = maxOf(1, floor(sourceWidth * scale).toInt())
        val outHeight = maxOf(1, floor(sourceHeight * scale).toInt())
        if (outWidth > maxWidth || outHeight > maxHeight) return null

        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuffer: ByteBuffer = yPlane.buffer
        val uBuffer: ByteBuffer = uPlane.buffer
        val vBuffer: ByteBuffer = vPlane.buffer
        val yStride = yPlane.rowStride
        val yPixel = yPlane.pixelStride
        val uStride = uPlane.rowStride
        val uPixel = uPlane.pixelStride
        val vStride = vPlane.rowStride
        val vPixel = vPlane.pixelStride

        val out = ByteArray(8 + outWidth * outHeight * 3)
        out[0] = (outWidth ushr 24).toByte()
        out[1] = (outWidth ushr 16).toByte()
        out[2] = (outWidth ushr 8).toByte()
        out[3] = outWidth.toByte()
        out[4] = (outHeight ushr 24).toByte()
        out[5] = (outHeight ushr 16).toByte()
        out[6] = (outHeight ushr 8).toByte()
        out[7] = outHeight.toByte()

        var dst = 8
        for (y in 0 until outHeight) {
            val sy = ((y.toLong() * sourceHeight) / outHeight).toInt()
            val cy = sy / 2
            for (x in 0 until outWidth) {
                val sx = ((x.toLong() * sourceWidth) / outWidth).toInt()
                val cx = sx / 2
                val yv = yBuffer.get(sy * yStride + sx * yPixel).toInt() and 0xFF
                val u = (uBuffer.get(cy * uStride + cx * uPixel).toInt() and 0xFF) - 128
                val v = (vBuffer.get(cy * vStride + cx * vPixel).toInt() and 0xFF) - 128
                val c = (yv - 16).coerceAtLeast(0)
                val r = ((298 * c + 409 * v + 128) shr 8).coerceIn(0, 255)
                val g = ((298 * c - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
                val b = ((298 * c + 516 * u + 128) shr 8).coerceIn(0, 255)
                out[dst++] = r.toByte()
                out[dst++] = g.toByte()
                out[dst++] = b.toByte()
            }
        }
        return out
    }

    /** Tiny growable byte buffer; avoids dragging java.io into the hot path. */
    private class ByteArrayOutputStreamLike(initial: Int = 512) {
        private var data = ByteArray(initial)
        private var length = 0

        fun size(): Int = length

        private fun ensure(extra: Int) {
            if (length + extra <= data.size) return
            var next = data.size * 2
            while (next < length + extra) next *= 2
            data = data.copyOf(next)
        }

        fun write(value: ByteArray) = write(value, 0, value.size)

        fun write(value: ByteArray, offset: Int, count: Int) {
            ensure(count)
            System.arraycopy(value, offset, data, length, count)
            length += count
        }

        fun writeStartCode() {
            ensure(4)
            data[length++] = 0
            data[length++] = 0
            data[length++] = 0
            data[length++] = START_CODE.toByte()
        }

        fun toByteArray(): ByteArray = data.copyOf(length)
    }
}