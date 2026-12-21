package dev.agentwechat.litetalk.channels

import dev.agentwechat.litetalk.i18n.tr
import org.json.JSONObject

/**
 * 视频号视频下载（M02）。对应 iOS `ChannelsVideoSource` / `xm_session_fetch_channels_into`：
 * 控制面只有 thread / server_id / packet 三个字段，Rust 每次现解析过期 URL。
 *
 * 纯逻辑（org.json），宿主单测直接覆盖；真正写文件在 [ChannelsPlaybackReader]。
 */
internal object ChannelsPlayback {
    /** Rust `ChannelsLookupInput::MAX_PACKET` = 24 KiB，base64 后上限 32 KiB。 */
    const val MAX_PACKET_BASE64 = 32768
    const val MAX_BYTES = 512L * 1024 * 1024

    data class Source(val threadId: String, val serverId: String, val packet: String)

    /** `local-` 开头的编号是本机临时行，没有服务端可查的 packet。 */
    fun validServerId(value: String): Boolean =
        value.isNotBlank() && value.length <= 128 && !value.startsWith("local-")

    fun source(threadId: String, serverId: String, packet: String?): Source? {
        if (threadId.isBlank()) return null
        if (!validServerId(serverId)) return null
        val payload = packet?.trim().orEmpty()
        if (payload.isEmpty() || payload.length > MAX_PACKET_BASE64) return null
        return Source(threadId, serverId, payload)
    }

    /** 从消息载荷里取视频号视频入口：attachedLink.kind == "channels" 且带 channelsPacket。 */
    fun sourceForRow(payload: String, threadId: String, serverId: String?): Source? {
        val link = runCatching { JSONObject(payload) }.getOrNull()?.optJSONObject("attachedLink") ?: return null
        if (link.optString("kind") != "channels") return null
        return source(threadId, serverId.orEmpty(), link.optString("channelsPacket"))
    }

    /** 卡片上是否应该显示播放入口（有 channelsPacket 且长度合法）。 */
    fun hasPlayableLink(payload: String): Boolean {
        val link = runCatching { JSONObject(payload) }.getOrNull()?.optJSONObject("attachedLink") ?: return false
        if (link.optString("kind") != "channels") return false
        val packet = link.optString("channelsPacket").trim()
        return packet.isNotEmpty() && packet.length <= MAX_PACKET_BASE64
    }

    fun control(source: Source): ByteArray = JSONObject()
        .put("thread", source.threadId)
        .put("server_id", source.serverId)
        .put("packet", source.packet)
        .toString().toByteArray(Charsets.UTF_8)

    data class Receipt(val byteCount: Long, val sha256: String)

    fun receipt(payload: ByteArray): Receipt? {
        val json = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return null
        if (json.optString("kind") != "verifiedFile") return null
        val file = json.optJSONObject("verifiedFile") ?: return null
        val count = file.optLong("byteCount", -1L)
        val digest = file.optString("sha256")
        if (count !in 1..MAX_BYTES) return null
        if (digest.length != 64 || !digest.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return Receipt(count, digest)
    }

    fun errorCode(payload: ByteArray): String {
        val json = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return "invalid_receipt"
        return json.optString("error").ifBlank { json.optString("kind").ifBlank { "invalid_receipt" } }
    }

    fun messageFor(code: String): String = when (code) {
        "cancelled" -> tr("视频下载已取消")
        "busy" -> tr("正在处理其他操作，请稍后重试")
        "invalid_state" -> tr("连接状态已变化，请稍后重试")
        "invalid_request" -> tr("视频信息无效，无法下载")
        "expired", "stale" -> tr("视频地址已过期，请重新打开")
        "not_approved", "not_approved_address" -> tr("当前账户无法下载该视频")
        "too_large", "limit" -> tr("视频超过 512 MiB 上限")
        else -> tr("暂时无法下载视频")
    }
}