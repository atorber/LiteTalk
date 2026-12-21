package dev.agentwechat.litetalk.chat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 出站媒体 control 构造、预校验与回执映射的纯真值表测试（无网络、无账号、无设备）。
 * 构造器必须精确复刻 Rust `deny_unknown_fields` 的字段形状：缺可选键而不是写 null，
 * 两对可选字段必须成对出现——这些表只断言“形状”，不模拟任何会话。
 */
class MediaSendRequestsTest {
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())

    private fun picture(
        imageGroupId: String? = null,
        imageGroupCount: Int? = null,
        quoteServerId: String? = null,
        quoteCreatedAt: Long? = null,
    ) = MediaSendRequests.pictureControl(
        operation = "op-1",
        account = "wxid_self",
        recipient = "wxid_peer",
        clientId = 7L,
        createdAt = 1_700_000_100L,
        imageGroupId = imageGroupId,
        imageGroupCount = imageGroupCount,
        quoteServerId = quoteServerId,
        quoteCreatedAt = quoteCreatedAt,
    )

    private fun ok(control: MediaSendControl) = (control as MediaSendControl.Ok).json

    // ---- 基本形状：七个公共字段，可选键缺席而非 null ----

    @Test
    fun pictureControlCarriesSevenCommonFields() {
        val json = ok(picture())
        assertEquals("op-1", json.getString("operation"))
        assertEquals("wxid_self", json.getString("account"))
        assertEquals("wxid_peer", json.getString("recipient"))
        assertEquals("wxid_peer", json.getString("confirmed_recipient"))
        assertEquals(7L, json.getLong("client_id"))
        assertEquals(1_700_000_100L, json.getLong("created_at"))
        assertEquals(6, json.length())
    }

    @Test
    fun optionalPairsAreOmittedNotNulled() {
        val json = ok(picture())
        assertFalse(json.has("image_group_id"))
        assertFalse(json.has("image_group_count"))
        assertFalse(json.has("quote_server_id"))
        assertFalse(json.has("quote_created_at"))
    }

    // ---- 成对字段 ----

    @Test
    fun imageGroupRequiresBothFields() {
        assertTrue(picture(imageGroupId = "group-1") is MediaSendControl.Invalid)
        assertTrue(picture(imageGroupCount = 3) is MediaSendControl.Invalid)
    }

    @Test
    fun imageGroupCountBelowTwoIsRejected() {
        assertTrue(picture(imageGroupId = "group-1", imageGroupCount = 1) is MediaSendControl.Invalid)
        assertTrue(picture(imageGroupId = " ", imageGroupCount = 3) is MediaSendControl.Invalid)
    }

    @Test
    fun imageGroupPairIsWrittenTogether() {
        val json = ok(picture(imageGroupId = "group-1", imageGroupCount = 3))
        assertEquals("group-1", json.getString("image_group_id"))
        assertEquals(3, json.getInt("image_group_count"))
    }

    @Test
    fun quoteRequiresBothFields() {
        assertTrue(picture(quoteServerId = "123") is MediaSendControl.Invalid)
        assertTrue(picture(quoteCreatedAt = 100L) is MediaSendControl.Invalid)
    }

    @Test
    fun quoteServerIdMustParseAsUnsignedLong() {
        assertTrue(picture(quoteServerId = "abc", quoteCreatedAt = 100L) is MediaSendControl.Invalid)
        assertTrue(picture(quoteServerId = "-1", quoteCreatedAt = 100L) is MediaSendControl.Invalid)
    }

    @Test
    fun quotePairIsWrittenTogether() {
        val json = ok(picture(quoteServerId = "12345678901234567890", quoteCreatedAt = 100L))
        assertEquals("12345678901234567890", json.getString("quote_server_id"))
        assertEquals(100L, json.getLong("quote_created_at"))
    }

    // ---- 文件名与 file/video 构造 ----

    @Test
    fun fileControlAppendsValidName() {
        val json = ok(MediaSendRequests.fileControl("op-1", "wxid_self", "wxid_peer", 7L, 1_700_000_100L, "年度总结.pdf"))
        assertEquals("年度总结.pdf", json.getString("name"))
        assertEquals(7, json.length())
    }

    @Test
    fun fileControlRejectsIllegalNames() {
        val illegal = listOf("a/b", "a\\b", "a:b", ".", "..", " 首空格", "尾空格 ", "")
        for (name in illegal) {
            assertTrue(MediaSendRequests.fileControl("op", "a", "b", 1L, 1L, name) is MediaSendControl.Invalid)
        }
        val control = "控制" + "\u202E" + "字符"
        assertTrue(MediaSendRequests.fileControl("op", "a", "b", 1L, 1L, control) is MediaSendControl.Invalid)
    }

    @Test
    fun fileControlRejectsOverlongName() {
        val long = "x".repeat(256)
        assertTrue(MediaSendRequests.fileControl("op", "a", "b", 1L, 1L, long) is MediaSendControl.Invalid)
        assertEquals(255, "x".repeat(255).toByteArray(Charsets.UTF_8).size)
    }

    @Test
    fun videoControlBoundsSeconds() {
        for (seconds in listOf(0, 121, -1)) {
            assertTrue(MediaSendRequests.videoControl("op-1", "a", "b", 1L, 1L, seconds) is MediaSendControl.Invalid)
        }
        val json = ok(MediaSendRequests.videoControl("op-1", "a", "b", 1L, 1L, 120))
        assertEquals(120, json.getInt("seconds"))
        assertEquals(7, json.length())
    }

    // ---- 媒体字节预校验 ----

    @Test
    fun pictureBytesRequireJpegMagicAndLimit() {
        assertNull(MediaSendRequests.pictureBytesReason(jpeg))
        assertEquals("图片需为 JPEG 格式。", MediaSendRequests.pictureBytesReason(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
        val oversized = ByteArray(MediaSendRequests.MAX_PICTURE_BYTES + 1) { 0xFF.toByte() }
        oversized[0] = 0xFF.toByte(); oversized[1] = 0xD8.toByte(); oversized[2] = 0xFF.toByte()
        assertEquals("图片超过 4 MiB 上限。", MediaSendRequests.pictureBytesReason(oversized))
    }

    @Test
    fun videoBytesRequireMp4PosterAndDuration() {
        val mp4 = ByteArray(16) { 0x00 }
        mp4[4] = 'f'.code.toByte(); mp4[5] = 't'.code.toByte(); mp4[6] = 'y'.code.toByte(); mp4[7] = 'p'.code.toByte()
        assertNull(MediaSendRequests.videoBytesReason(mp4, jpeg, 10))
        assertEquals("视频需为 MP4 格式。", MediaSendRequests.videoBytesReason(ByteArray(16), jpeg, 10))
        assertEquals("视频时长需在 1..120 秒。", MediaSendRequests.videoBytesReason(mp4, jpeg, 0))
    }

    @Test
    fun voiceBytesRejectOddShortAndOversize() {
        assertNull(MediaSendRequests.voiceBytesReason(ByteArray(6_400)))
        assertEquals("录音数据损坏。", MediaSendRequests.voiceBytesReason(ByteArray(6_401)))
        assertEquals("语音太短，至少 0.2 秒。", MediaSendRequests.voiceBytesReason(ByteArray(6_398)))
        assertEquals("语音超过 60 秒上限。", MediaSendRequests.voiceBytesReason(ByteArray(MediaSendRequests.MAX_VOICE_BYTES + 2)))
    }

    // ---- 回执映射：五种 kind + null + 坏 JSON ----

    @Test
    fun receiptPhaseMapsAllFiveKinds() {
        assertEquals("needs_review", MediaSendRequests.receiptPhase(null))
        assertEquals("accepted", MediaSendRequests.receiptPhase("{\"kind\":\"accepted\",\"serverID\":42}".toByteArray()))
        assertEquals("rejected", MediaSendRequests.receiptPhase("{\"kind\":\"rejected\"}".toByteArray()))
        assertEquals("not_submitted", MediaSendRequests.receiptPhase("{\"kind\":\"not_submitted\"}".toByteArray()))
        assertEquals("not_submitted", MediaSendRequests.receiptPhase("{\"kind\":\"error\"}".toByteArray()))
        assertEquals("needs_review", MediaSendRequests.receiptPhase("{\"kind\":\"weird\"}".toByteArray()))
        assertEquals("needs_review", MediaSendRequests.receiptPhase("not json".toByteArray()))
    }

    @Test
    fun receiptJsonParsesAcceptedServerId() {
        val receipt = MediaSendRequests.receiptJson("{\"kind\":\"accepted\",\"serverID\":42}".toByteArray())
        assertEquals("accepted", receipt?.optString("kind"))
        assertEquals(42L, receipt?.optLong("serverID"))
        assertNull(MediaSendRequests.receiptJson(null))
    }

    @Test
    fun clientIdAndTimestampRanges() {
        assertTrue(MediaSendRequests.pictureControl("op", "a", "b", 0L, 1L) is MediaSendControl.Invalid)
        assertTrue(MediaSendRequests.pictureControl("op", "a", "b", 1L, 0L) is MediaSendControl.Invalid)
        assertTrue(MediaSendRequests.pictureControl("op", "a", "b", 1L + 0xFFFF_FFFFL, 1L) is MediaSendControl.Invalid)
        assertTrue(MediaSendRequests.pictureControl("", "a", "b", 1L, 1L) is MediaSendControl.Invalid)
    }
}