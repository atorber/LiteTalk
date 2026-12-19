package dev.agentwechat.litetalk.workspace

import dev.agentwechat.litetalk.chat.ChatRow
import dev.agentwechat.litetalk.native.MessageFileReader
import dev.agentwechat.litetalk.settings.AutoDownloadPolicy
import org.json.JSONObject

/**
 * 有界自动下载预取的候选选择（纯 Kotlin：无 Compose、无 Android 上下文、无原生调用）。
 *
 * 宿主（[InboxController]）只负责把选中的行送进既有的 `readMedia` / `readFile` 路径；这里只做
 * 「哪些行值得预取」的确定性判定，因此可以直接在 androidTest 里单测（见
 * androidTest/.../workspace/AutoDownloadPrefetchTest.kt）。
 *
 * 判定规则（与 [AutoDownloadPolicy] 同源，不重复实现阈值语义）：
 * - 跳过已撤回（payload `recalled`）；
 * - 跳过上传中（`attachedFile.uploading`）与未落定的语音（`attachedVoice.streamState`）；
 * - 字节数只认附件对象上的 `byteCount`；**未知大小不预取**（[AutoDownloadPolicy.shouldAutoDownload]
 *   对 null 直接返回 false，因为没有大小就无法保证不超过阈值）；
 * - 有效阈值 = `min(账号阈值, MessageFileReader.MAX_BYTES)`：单文件上限永远优先；
 * - 已经在 [seen] 里的行、以及本次结果里重复的行都不再返回（去重）；
 * - 最新的消息优先（入参按时间升序，这里倒序取），最多 [limit] 条。
 */
internal object AutoDownloadPrefetch {
    /** 一次预取的最大条数；宿主按顺序逐条下载，并发保持 1。 */
    const val DEFAULT_LIMIT = 12

    /** 附件对象里可能带字节数的三个键（图片 / 语音 / 文件）。 */
    private val ATTACHMENT_KEYS = listOf("attachedImage", "attachedVoice", "attachedFile")

    /** 附件上的字节数：只有正整数才算已知，其余一律 null（未知）。 */
    fun attachmentByteCount(row: ChatRow): Long? {
        val payload = payloadOf(row) ?: return null
        for (key in ATTACHMENT_KEYS) {
            val attached = payload.optJSONObject(key) ?: continue
            val value = attached.opt("byteCount")
            if (value is Number) {
                val bytes = value.toLong()
                if (bytes > 0L) return bytes
            }
        }
        return null
    }

    /** 已撤回 / 上传中 / 语音未落定的行不预取。 */
    fun isReady(row: ChatRow): Boolean {
        val payload = payloadOf(row) ?: return false
        if (payload.optBoolean("recalled", false)) return false
        for (key in ATTACHMENT_KEYS) {
            val attached = payload.optJSONObject(key) ?: continue
            if (attached.optBoolean("uploading", false)) return false
            if (attached.has("streamState")) return false
        }
        return ATTACHMENT_KEYS.any { payload.optJSONObject(it) != null }
    }

    /**
     * 选出本轮可以预取的行。
     *
     * @param messages 当前会话的消息（与 [InboxController.publishLocal] 一致：按时间升序）。
     * @param maxBytes 账号级阈值（0 = 关闭）；越界值由 [AutoDownloadPolicy] 收拢。
     * @param seen 已经预取过（或已排队）的行 id；不会重复返回。
     * @param limit 本轮上限，≤ 0 时返回空列表。
     */
    fun selectCandidates(
        messages: List<ChatRow>,
        maxBytes: Long,
        seen: Set<String>,
        limit: Int = DEFAULT_LIMIT,
    ): List<ChatRow> {
        if (limit <= 0) return emptyList()
        val threshold = minOf(AutoDownloadPolicy.clamp(maxBytes), MessageFileReader.MAX_BYTES)
        if (threshold <= 0L) return emptyList()
        val picked = LinkedHashSet<String>()
        val result = mutableListOf<ChatRow>()
        for (row in messages.asReversed()) {
            if (result.size >= limit) break
            if (!isReady(row)) continue
            if (row.id in seen || row.id in picked) continue
            if (!AutoDownloadPolicy.shouldAutoDownload(attachmentByteCount(row), threshold, onWifi = true, wifiOnly = false)) continue
            picked += row.id
            result += row
        }
        return result
    }

    private fun payloadOf(row: ChatRow): JSONObject? =
        runCatching { JSONObject(row.payload) }.getOrNull()
}
