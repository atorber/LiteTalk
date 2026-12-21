package dev.agentwechat.litetalk.calls.video

/** 与 iOS `CallVideoError` 同名的三类失败。 */
internal enum class CallVideoError { INVALID_UNIT, MISSING_KEYFRAME, INVALID_FORMAT }

internal class CallVideoSampleException(val error: CallVideoError) : Exception(error.name)

/** 已带外（4 字节大端长度前缀）的一帧，可直接喂给 MediaCodec 的同步输入缓冲。 */
internal data class CallVideoSample(
    val bytes: ByteArray,
    val codec: Int,
    val timestampMs: Long,
    val orientation: Int,
    val keyframe: Boolean,
    val reset: Boolean,
    val formatChanged: Boolean,
    val format: CallVideoFormat,
)

/** 解码器需要的参数集（H.264: SPS/PPS；HEVC: VPS/SPS/PPS），不带起始码。 */
internal class CallVideoFormat(
    val codec: Int,
    val parameterSets: List<ByteArray>,
) {
    val mime: String get() = CallVideoCodec.mime(codec) ?: "video/avc"
    val csdCount: Int get() = parameterSets.size

    /** MediaCodec 的 csd-N 必须自己补上 4 字节 Annex-B 起始码。 */
    fun csd(index: Int): ByteArray {
        val ps = parameterSets[index]
        val out = ByteArray(4 + ps.size)
        out[3] = 1
        System.arraycopy(ps, 0, out, 4, ps.size)
        return out
    }

    fun sameParameterSets(other: List<ByteArray>): Boolean {
        if (parameterSets.size != other.size) return false
        for (i in parameterSets.indices) if (!parameterSets[i].contentEquals(other[i])) return false
        return true
    }
}

/**
 * 把已通过鉴权的 Annex-B access unit 变成 MediaCodec 可直接吃的 AVCC 样本。
 * 逐条移植 iOS `CallVideoSamples`：起始码切分、参数集提取与关键帧门禁都保持一致，
 * 解码器只在拿到完整参数集之后才配置。这个类不依赖任何 android.*，可在宿主单测。
 */
internal class CallVideoSamples {
    private var codec: Int = 0
    private var parameterSets: List<ByteArray> = emptyList()

    var format: CallVideoFormat? = null
        private set

    fun clear() {
        codec = 0
        parameterSets = emptyList()
        format = null
    }

    /**
     * @throws CallVideoSampleException INVALID_UNIT / MISSING_KEYFRAME / INVALID_FORMAT
     */
    fun sample(
        payload: ByteArray,
        timestampMs: Long,
        codec: Int,
        orientation: Int,
        flags: Int,
    ): CallVideoSample {
        if (!CallVideoCodec.isValid(codec)) throw CallVideoSampleException(CallVideoError.INVALID_FORMAT)
        val units = units(payload)
            ?: throw CallVideoSampleException(CallVideoError.INVALID_UNIT)
        val keyframe = flags and CallVideoFlags.KEYFRAME != 0
        val config = flags and CallVideoFlags.CONFIG != 0
        val reset = flags and CallVideoFlags.RESET != 0
        if (reset || this.codec != codec) clear()

        val tags: IntArray = if (codec == CallVideoCodec.H264) intArrayOf(7, 8) else intArrayOf(32, 33, 34)
        val settings = HashMap<Int, ByteArray>()
        val out = java.io.ByteArrayOutputStream(payload.size + 32)
        var hasSlice = false
        var hasIdr = false

        for (range in units) {
            val first = payload[range.first].toInt() and 0xff
            if (first and 0x80 != 0) throw CallVideoSampleException(CallVideoError.INVALID_UNIT)
            if (codec == CallVideoCodec.HEVC && range.last - range.first + 1 < 2) {
                throw CallVideoSampleException(CallVideoError.INVALID_UNIT)
            }
            val type = if (codec == CallVideoCodec.H264) first and 0x1f else (first shr 1) and 0x3f
            if (type in tags) {
                if (range.last - range.first + 1 > 4096 || settings.containsKey(type)) {
                    throw CallVideoSampleException(CallVideoError.INVALID_FORMAT)
                }
                settings[type] = payload.copyOfRange(range.first, range.last + 1)
                continue
            }
            val slice = if (codec == CallVideoCodec.H264) type in 1..5 else type in 0..31
            if (slice) hasSlice = true
            if (codec == CallVideoCodec.H264) {
                if (type == 5) hasIdr = true
            } else if (type in 16..21) {
                hasIdr = true
            }
            val size = range.last - range.first + 1
            out.write((size ushr 24) and 0xff)
            out.write((size ushr 16) and 0xff)
            out.write((size ushr 8) and 0xff)
            out.write(size and 0xff)
            out.write(payload, range.first, size)
        }
        if (!hasSlice || out.size() == 0) throw CallVideoSampleException(CallVideoError.INVALID_UNIT)

        var changed = false
        if (settings.isNotEmpty()) {
            val sets = tags.toList().mapNotNull { settings[it] }
            if (!keyframe || !config || !hasIdr || sets.size != tags.size) {
                throw CallVideoSampleException(CallVideoError.MISSING_KEYFRAME)
            }
            if (format == null || !format!!.sameParameterSets(sets)) {
                format = CallVideoFormat(codec, sets)
                parameterSets = sets
                changed = true
            }
        }
        val current = format
        if (current == null || (reset && !(keyframe && hasIdr))) {
            throw CallVideoSampleException(CallVideoError.MISSING_KEYFRAME)
        }
        this.codec = codec
        return CallVideoSample(
            bytes = out.toByteArray(),
            codec = codec,
            timestampMs = timestampMs,
            orientation = orientation,
            keyframe = keyframe,
            reset = reset,
            formatChanged = changed,
            format = current,
        )
    }

    companion object {
        /**
         * 返回每个 NAL 的内容区间（不含起始码与尾巴的 0）。任何畸形输入返回 null：
         * 第一个起始码前必须是全 0；起始码之间必须非空；最多 127 个 NAL。
         */
        internal fun units(data: ByteArray): List<IntRange>? {
            if (data.isEmpty() || data.size > CallVideoCodec.MAX_FRAME_BYTES) return null
            val spans = ArrayList<IntRange>(8)
            var start = -1
            var zeros = 0
            for (index in data.indices) {
                val byte = data[index].toInt() and 0xff
                if (byte == 1 && zeros >= 2) {
                    val end = index - zeros
                    if (start >= 0) {
                        if (end <= start || spans.size >= 127) return null
                        spans.add(start until end)
                    } else if (end != 0) {
                        return null
                    }
                    start = index + 1
                }
                zeros = if (byte == 0) zeros + 1 else 0
            }
            if (start < 0 || data.size - zeros <= start) return null
            spans.add(start until (data.size - zeros))
            return spans
        }
    }
}
