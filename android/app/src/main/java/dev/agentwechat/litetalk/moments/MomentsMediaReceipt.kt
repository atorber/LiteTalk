package dev.agentwechat.litetalk.moments

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Validates the two JSON replies of the Moments streaming-media JNI contract:
 *
 * - `xm_session_prepare_moments_media` refusal: a bounded (1..4096 byte) error
 *   envelope written into a fixed host buffer with an explicit byte count.
 * - `xm_moments_media_job_into` receipt: `{"kind":"verifiedFile","verifiedFile":
 *   {"byteCount":N,"sha256":"<64 lowercase hex>"},"momentsMediaKind":"image|video|sticker"}`.
 *
 * Pure JVM logic so host unit tests cover every validation branch without loading
 * the native library.
 */
internal object MomentsMediaReceipt {
    /** Mirrors the 4096-byte refusal bound in media_bridge.c / RustSession. */
    const val MAX_REFUSAL_BYTES = 4096
    private val MEDIA_KINDS = setOf("image", "video", "sticker")

    data class Verified(val byteCount: Long, val sha256: String, val mediaKind: String?)

    /** Parse the job receipt. Returns null when any field fails validation. */
    fun parseVerified(payload: ByteArray?): Verified? {
        if (payload == null || payload.isEmpty()) return null
        val reply = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return null
        if (reply.optString("kind") != "verifiedFile") return null
        val file = reply.optJSONObject("verifiedFile") ?: return null
        val countValue = file.opt("byteCount")
        val count = when (countValue) {
            is Int -> countValue.toLong()
            is Long -> countValue
            else -> -1L
        }
        if (count <= 0L) return null
        val digest = file.opt("sha256") as? String ?: return null
        if (digest.length != 64 || !digest.all { it in '0'..'9' || it in 'a'..'f' }) return null
        val kind = reply.opt("momentsMediaKind") as? String
        if (kind != null && kind.isNotEmpty() && kind !in MEDIA_KINDS) return null
        return Verified(count, digest, kind?.takeIf { it.isNotEmpty() })
    }

    /**
     * Return the Rust error code carried by an admission refusal, or null when
     * the buffer is empty/oversized/unparseable. [length] is the byte count the
     * JNI layer wrote into [failure] (the envelope has no terminator).
     */
    fun refusalCode(failure: ByteArray, length: Int): String? {
        if (length !in 1..minOf(failure.size, MAX_REFUSAL_BYTES)) return null
        val reply = runCatching {
            JSONObject(String(failure, 0, length, Charsets.UTF_8))
        }.getOrNull() ?: return null
        val code = reply.optString("error")
        return code.takeIf { it.isNotBlank() }
    }

    /** Compute the lowercase SHA-256 of a landed media file for receipt cross-checking. */
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
