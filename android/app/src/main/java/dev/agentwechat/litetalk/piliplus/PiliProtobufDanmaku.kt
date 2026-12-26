package dev.agentwechat.litetalk.piliplus

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.ceil

/**
 * Pure-Kotlin Protobuf wire reader for Bilibili segmented danmaku
 * (`https://api.bilibili.com/x/v2/dm/web/seg.so`).
 *
 * Parses `DmSegMobileReply` (field 1 repeated `DanmakuElem`):
 * - field 2 (int32): progress in milliseconds
 * - field 5 (uint32): RGB color
 * - field 7 (string): UTF-8 danmaku text
 */
internal object PiliProtobufDanmaku {
    private const val SEGMENT_DURATION_SEC = 360 // 6 minutes per Bilibili Protobuf segment
    private const val MAX_SEGMENTS = 10
    private const val MAX_ITEMS = 2000

    fun fetchSegmentedDanmaku(
        cid: Long,
        aid: Long,
        durationSec: Int,
        cookieHeader: String,
        userAgent: String,
    ): List<BiliDanmakuItem> {
        if (cid <= 0L) return emptyList()
        val segmentCount = if (durationSec > 0) {
            ceil(durationSec.toDouble() / SEGMENT_DURATION_SEC.toDouble()).toInt().coerceIn(1, MAX_SEGMENTS)
        } else {
            2
        }
        val merged = ArrayList<BiliDanmakuItem>(512)
        for (segIndex in 1..segmentCount) {
            if (merged.size >= MAX_ITEMS) break
            val url = buildString {
                append("https://api.bilibili.com/x/v2/dm/web/seg.so?type=1&oid=")
                append(cid)
                if (aid > 0L) {
                    append("&pid=")
                    append(aid)
                }
                append("&segment_index=")
                append(segIndex)
            }
            val bytes = fetchBytes(url, cookieHeader, userAgent) ?: continue
            if (bytes.isEmpty()) continue
            val parsed = parseDmSegMobileReply(bytes, MAX_ITEMS - merged.size)
            if (parsed.isEmpty() && segIndex > 1) break
            merged.addAll(parsed)
        }
        return merged.sortedBy { it.timeSec }
    }

    internal fun parseDmSegMobileReply(data: ByteArray, limit: Int = MAX_ITEMS): List<BiliDanmakuItem> {
        val out = ArrayList<BiliDanmakuItem>()
        val reader = WireReader(data)
        while (!reader.eof && out.size < limit) {
            val tag = reader.readVarint() ?: break
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            if (fieldNum == 1 && wireType == 2) {
                val elemBytes = reader.readBytes() ?: break
                parseDanmakuElem(elemBytes)?.let { out.add(it) }
            } else if (!reader.skip(wireType)) {
                break
            }
        }
        return out
    }

    private fun parseDanmakuElem(data: ByteArray): BiliDanmakuItem? {
        val reader = WireReader(data)
        var progressMs = 0L
        var color = 0xFFFFFF
        var text = ""
        while (!reader.eof) {
            val tag = reader.readVarint() ?: break
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            when {
                fieldNum == 2 && wireType == 0 -> progressMs = reader.readVarint() ?: 0L
                fieldNum == 5 && wireType == 0 -> color = (reader.readVarint() ?: 0xFFFFFFL).toInt()
                fieldNum == 7 && wireType == 2 -> {
                    val raw = reader.readBytes() ?: break
                    text = String(raw, Charsets.UTF_8).trim()
                }
                else -> if (!reader.skip(wireType)) break
            }
        }
        if (text.isEmpty()) return null
        return BiliDanmakuItem(
            timeSec = (progressMs.coerceAtLeast(0L) / 1000f),
            text = text,
            colorInt = color,
        )
    }

    private fun fetchBytes(urlStr: String, cookieHeader: String, userAgent: String): ByteArray? {
        val conn = runCatching { URL(urlStr).openConnection() as HttpURLConnection }.getOrNull() ?: return null
        return try {
            conn.connectTimeout = 8_000
            conn.readTimeout = 10_000
            conn.setRequestProperty("User-Agent", userAgent)
            conn.setRequestProperty("Referer", "https://www.bilibili.com/")
            if (cookieHeader.isNotBlank()) {
                conn.setRequestProperty("Cookie", cookieHeader)
            }
            if (conn.responseCode != 200) return null
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            conn.inputStream.use { inp ->
                while (out.size() < 4 * 1024 * 1024) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } catch (_: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private class WireReader(private val buf: ByteArray) {
        private var pos = 0

        val eof: Boolean
            get() = pos >= buf.size

        fun readVarint(): Long? {
            var shift = 0
            var result = 0L
            while (pos < buf.size && shift < 64) {
                val b = buf[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return null
        }

        fun readBytes(): ByteArray? {
            val len = readVarint()?.toInt() ?: return null
            if (len < 0 || pos + len > buf.size) return null
            val slice = buf.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }

        fun skip(wireType: Int): Boolean = when (wireType) {
            0 -> readVarint() != null
            1 -> {
                if (pos + 8 > buf.size) false else {
                    pos += 8
                    true
                }
            }
            2 -> {
                val len = readVarint()?.toInt() ?: return false
                if (len < 0 || pos + len > buf.size) false else {
                    pos += len
                    true
                }
            }
            5 -> {
                if (pos + 4 > buf.size) false else {
                    pos += 4
                    true
                }
            }
            else -> false
        }
    }
}
