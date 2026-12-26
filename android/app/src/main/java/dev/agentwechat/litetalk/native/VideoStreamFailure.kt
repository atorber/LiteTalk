package dev.agentwechat.litetalk.native

/**
 * Decodes the sanitized `stage: detail` reason that `videoStreamOpen` writes into
 * its fixed 256-byte error buffer. Pure JVM logic so host tests can cover the
 * boundary without loading the native bridge.
 */
internal object VideoStreamFailure {
    /** Must match VIDEO_STREAM_ERROR_MAX in call_bridge.c. */
    const val MAX_BYTES = 256

    fun reason(buffer: ByteArray?): String? {
        if (buffer == null) return null
        val limit = minOf(buffer.size, MAX_BYTES)
        var end = 0
        while (end < limit && buffer[end] != 0.toByte()) end++
        // A full buffer without a NUL terminator is a truncated/unsafe write; reject it.
        if (end == 0 || end >= limit) return null
        val text = runCatching { String(buffer, 0, end, Charsets.UTF_8) }.getOrNull() ?: return null
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_BYTES) return null
        if (trimmed.any { it.isISOControl() && it != '\t' }) return null
        return trimmed
    }
}
