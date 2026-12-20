package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.native.MediaReader
import dev.agentwechat.litetalk.native.ThumbnailLru
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 视频局部校验（纯本地）：`VideoLookupInput` 控制 JSON 形状、`verifiedVideo` 回执校验、
 * 可播放复制体选择，以及胶片条缩略图的独立 LRU。不创建会话、不联网、不写文件。
 */
@RunWith(AndroidJUnit4::class)
class MediaReaderVideoTest {
    private fun rejected(block: () -> Unit) {
        try {
            block()
            fail("Expected local rejection")
        } catch (_: MediaReader.Rejected) {
        } catch (_: MediaReader.Unsupported) {
        }
    }

    private fun copies(vararg pairs: Pair<String, Any>) = JSONArray().also { array ->
        for ((kind, bytes) in pairs) array.put(JSONObject().put("kind", kind).put("byteCount", bytes))
    }

    private fun videoRow(
        packet: Any? = "AQ==",
        copies: JSONArray = copies("standard" to 2048),
        seconds: Int? = 5,
    ) = JSONObject().put("id", "18446744073709551615").put("threadID", "peer").put(
        "attachedVideo",
        JSONObject().apply {
            if (packet == null) put("protectedPacket", JSONObject.NULL) else put("protectedPacket", packet)
            put("copies", copies)
            if (seconds != null) put("seconds", seconds)
        },
    )

    @Test
    fun videoLookupCarriesNoAccountOrStandardCap() {
        val prepared = MediaReader.prepare(videoRow(), "self", MediaReader.Kind.VIDEO)
        // VideoLookupInput = {thread, server_id, copy, packet}（deny_unknown_fields）。
        assertEquals(setOf("thread", "server_id", "packet"), prepared.lookup.keys().asSequence().toSet())
        assertEquals("18446744073709551615", prepared.lookup.getString("server_id"))
        assertEquals("peer", prepared.lookup.getString("thread"))
        assertEquals("AQ==", prepared.lookup.getString("packet"))
        assertEquals("standard", prepared.copy)
        assertEquals(2048L, prepared.copyBytes)
        assertEquals(5, prepared.seconds)
        val admission = JSONObject(String(prepared.preflight, Charsets.UTF_8))
        assertEquals("self", admission.getString("account"))
        assertEquals("video_poster", admission.getString("kind"))
    }

    @Test
    fun videoNeedsPacketAndPositiveCopies() {
        rejected { MediaReader.prepare(videoRow(copies = JSONArray()), "self", MediaReader.Kind.VIDEO) }
        rejected { MediaReader.prepare(videoRow(packet = null), "self", MediaReader.Kind.VIDEO) }
        rejected { MediaReader.prepare(videoRow(copies = copies("standard" to 0)), "self", MediaReader.Kind.VIDEO) }
        rejected {
            MediaReader.prepare(videoRow(copies = copies("standard" to "2048")), "self", MediaReader.Kind.VIDEO)
        }
        rejected {
            MediaReader.prepare(
                videoRow(copies = copies("standard" to MediaReader.MAX_VIDEO_BYTES + 1)),
                "self",
                MediaReader.Kind.VIDEO,
            )
        }
    }

    @Test
    fun videoCopyPrefersStandardThenFallsBackToOriginal() {
        fun attached(vararg pairs: Pair<String, Any>, packet: Any? = "AQ==") =
            videoRow(packet = packet, copies = copies(*pairs)).getJSONObject("attachedVideo")
        assertEquals("standard" to 10L, MediaReader.videoCopy(attached("original" to 20, "standard" to 10)))
        assertEquals("original" to 20L, MediaReader.videoCopy(attached("original" to 20)))
        assertNull(MediaReader.videoCopy(attached("unknown" to 10)))
        assertNull(MediaReader.videoCopy(attached()))
        assertNull(MediaReader.videoCopy(attached("standard" to 10, packet = null)))
        assertNull(MediaReader.videoCopy(attached("standard" to "10")))
        assertNull(MediaReader.videoCopy(attached("standard" to 0)))
        // 超过两份 copy（Rust 只会投影 standard/original）视为不可下载。
        assertNull(MediaReader.videoCopy(attached("standard" to 10, "original" to 20, "standard" to 30)))
    }

    private fun receipt(
        kind: String = "verifiedVideo",
        length: Any = 42,
        hash: String = "a".repeat(64),
        format: Any? = "mp4",
        withFile: Boolean = true,
    ): ByteArray {
        val payload = JSONObject()
        if (withFile) payload.put("file", JSONObject().put("byteCount", length).put("sha256", hash))
        if (format != null) payload.put("format", format)
        return JSONObject().put("kind", kind).put("verifiedVideo", payload).toString().toByteArray()
    }

    @Test
    fun verifiedVideoReceiptMustMatchKindLengthDigestAndFormat() {
        val accepted = MediaReader.parseVideoReceipt(receipt())
        assertEquals(MediaReader.VerifiedVideo(42, "a".repeat(64), "mp4"), accepted)
        assertEquals("mov", MediaReader.parseVideoReceipt(receipt(format = "MOV")).format)

        rejected { MediaReader.parseVideoReceipt(receipt(kind = "verifiedFile")) }
        rejected { MediaReader.parseVideoReceipt(receipt(length = "42")) }
        rejected { MediaReader.parseVideoReceipt(receipt(length = 0)) }
        rejected { MediaReader.parseVideoReceipt(receipt(length = MediaReader.MAX_VIDEO_BYTES + 1)) }
        rejected { MediaReader.parseVideoReceipt(receipt(hash = "A".repeat(64))) }
        rejected { MediaReader.parseVideoReceipt(receipt(hash = "z".repeat(64))) }
        rejected { MediaReader.parseVideoReceipt(receipt(hash = "a".repeat(63))) }
        rejected { MediaReader.parseVideoReceipt(receipt(format = "avi")) }
        rejected { MediaReader.parseVideoReceipt(receipt(format = null)) }
        rejected { MediaReader.parseVideoReceipt(receipt(withFile = false)) }
        rejected { MediaReader.parseVideoReceipt(ByteArray(0)) }
        rejected { MediaReader.parseVideoReceipt(ByteArray(4097) { ' '.code.toByte() }) }
        rejected { MediaReader.parseVideoReceipt("""{"kind":"error","error":"cancelled"}""".toByteArray()) }
    }

    @Test
    fun thumbnailReplyMustBeAPicturePreview() {
        rejected { MediaReader.decodeThumbnail("""{"kind":"video"}""".toByteArray()) }
        rejected { MediaReader.decodeThumbnail("""{"kind":"image"}""".toByteArray()) }
        rejected {
            MediaReader.decodeThumbnail("""{"kind":"image","pictureMotion":{}}""".toByteArray())
        }
        rejected {
            MediaReader.decodeThumbnail("""{"kind":"image","imagePreview":"https://example.test/a"}""".toByteArray())
        }
    }

    @Test
    fun thumbnailCacheIsCappedAndEvictsLeastRecentlyUsed() {
        assertEquals(128, MediaReader.THUMBNAIL_EDGE)
        assertEquals(12, MediaReader.THUMBNAIL_CACHE_CAPACITY)

        val cache = ThumbnailLru<Int>(3)
        cache.put("a", 1)
        cache.put("b", 2)
        cache.put("c", 3)
        assertEquals(listOf("a", "b", "c"), cache.keysInEvictionOrder())
        assertEquals(1, cache.get("a")) // 访问 a：a 变成最近使用
        cache.put("d", 4)
        assertEquals(listOf("c", "a", "d"), cache.keysInEvictionOrder())
        assertEquals(3, cache.size())
        assertNull(cache.get("b"))
        // 覆盖同一个 key 不占额外名额。
        cache.put("a", 9)
        assertEquals(3, cache.size())
        assertEquals(9, cache.get("a"))
        cache.clear()
        assertEquals(0, cache.size())
    }

    @Test
    fun thumbnailCacheRejectsNonPositiveCapacity() {
        try {
            ThumbnailLru<Int>(0)
            fail("Expected capacity rejection")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(ThumbnailLru<Int>(1).size() == 0)
    }
}
