package dev.agentwechat.litetalk.moments

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 朋友圈媒体：控制面、回执校验、失败文案与显示策略（P03/P04，宿主层）。 */
class MomentsMediaTest {
    private val sha = "0123456789abcdef".repeat(4)
    private val version = "ab".repeat(32)
    private val cacheKey = "cd".repeat(32)

    private fun mediaJson(index: Int = 0, preview: Boolean = true, original: Boolean = true, type: Int? = null, key: String = cacheKey) =
        JSONObject().put("index", index).put("cache_key", key).put("width", 640).put("height", 480)
            .put("preview_available", preview).put("original_available", original)
            .put("source_hosts", JSONArray(listOf("mmbiz.qpic.cn")))
            .also { if (type != null) it.put("media_type", type) }

    private fun post(vararg media: JSONObject, mediaCount: Int = media.size, issue: String? = null): MomentPost {
        val json = JSONObject().put("id", "123456789").put("publisher", "wxid_a").put("nickname", "作者").put("created_at", 1)
            .put("content", "hi").put("media_count", mediaCount).put("version", version)
            .put("likes", JSONArray()).put("comments", JSONArray())
            .put("media", JSONArray(media.toList()))
        issue?.let { json.put("media_issue", it) }
        return parseMoment(json)
    }

    private fun verified(bytes: Long = 10, kind: String = "image") = JSONObject()
        .put("kind", "verifiedFile")
        .put("verifiedFile", JSONObject().put("byteCount", bytes).put("sha256", sha))
        .put("momentsMediaKind", kind).toString().toByteArray()

    @Test
    fun controlCarriesTheRustInputShape() {
        val target = MomentsMedia.Target("123", version, 2, preview = true)
        val json = JSONObject(String(MomentsMedia.control("wxid_a", 7L, target)))
        assertEquals("wxid_a", json.getString("account"))
        assertEquals(7L, json.getLong("generation"))
        assertEquals("123", json.getString("post"))
        assertEquals(version, json.getString("version"))
        assertEquals(2, json.getInt("index"))
        assertTrue(json.getBoolean("preview"))
        assertFalse(json.has("comment_index"))
        assertFalse(json.has("comment_kind"))
        assertEquals("123|$version|post||2|true", target.key)
    }

    @Test
    fun commentTargetsCarryIndexAndKind() {
        val target = MomentsMedia.Target("1", version, 3, preview = false, commentIndex = 4, commentKind = "emoji")
        val json = JSONObject(String(MomentsMedia.control("wxid_a", 1L, target)))
        assertEquals(4, json.getInt("comment_index"))
        assertEquals("emoji", json.getString("comment_kind"))
        assertFalse(json.getBoolean("preview"))
        assertTrue(target.isComment)
    }

    @Test
    fun controlRejectsIncompleteOrOversizedTargets() {
        val base = MomentsMedia.Target("1", version, 0, preview = true)
        fun reject(block: () -> Unit) = try { block(); null } catch (e: MomentsMedia.Rejected) { e.message }
        assertEquals("朋友圈媒体下载缺少会话", reject { MomentsMedia.control(" ", 1L, base) })
        assertEquals("朋友圈媒体下载缺少会话", reject { MomentsMedia.control("a", 0L, base) })
        assertEquals("朋友圈评论媒体种类无效", reject { MomentsMedia.control("a", 1L, base.copy(commentIndex = 1, commentKind = "video")) })
        assertEquals("朋友圈评论媒体目标不完整", reject { MomentsMedia.control("a", 1L, base.copy(commentIndex = 1)) })
        assertEquals("朋友圈媒体请求过大", reject { MomentsMedia.control("a", 1L, base.copy(post = "x".repeat(4096))) })
    }

    @Test
    fun receiptAcceptsVerifiedFilesAndRejectsEverythingElse() {
        val receipt = MomentsMedia.receipt(verified(bytes = 1024, kind = "video"))
        assertEquals(1024L, receipt.bytes)
        assertEquals(sha, receipt.sha256)
        assertEquals("video", receipt.kind)
        fun reject(payload: ByteArray) = try { MomentsMedia.receipt(payload); null } catch (e: MomentsMedia.Rejected) { e.message }
        assertEquals("朋友圈媒体下载未取得有效回执", reject("not json".toByteArray()))
        assertEquals("朋友圈媒体下载未取得有效回执", reject(JSONObject().put("kind", "problem").toString().toByteArray()))
        assertEquals("朋友圈媒体下载回执缺少校验信息", reject(JSONObject().put("kind", "verifiedFile").toString().toByteArray()))
        assertEquals("朋友圈媒体回执长度无效", reject(verified(bytes = 0)))
        assertEquals("朋友圈媒体回执长度无效", reject(verified(bytes = MomentsMedia.MAX_FILE_BYTES + 1)))
        assertEquals("朋友圈媒体回执校验值无效", reject(JSONObject().put("kind", "verifiedFile")
            .put("verifiedFile", JSONObject().put("byteCount", 5).put("sha256", "AB".repeat(32))).toString().toByteArray()))
        assertEquals("朋友圈媒体回执种类无效", reject(verified(kind = "audio")))
    }

    @Test
    fun failureMessagesFollowTheIosWording() {
        fun message(code: String, stage: String = "", http: Int? = null, cdn: Int? = null, host: String = "") =
            MomentsMedia.Failure(code, stage, http, cdn, host).let { it.message }
        assertEquals("媒体格式暂不支持", message("media_format"))
        assertEquals("媒体信息已变化，请刷新", message("media_no_source"))
        assertEquals("媒体超过显示上限", message("media_limit"))
        assertEquals("媒体地址未获准", message("not_approved"))
        assertEquals("[M-BUSY] 正在同步，请稍后重试", message("busy"))
        assertEquals("[M-CANCELLED] 媒体读取已取消", message("cancelled"))
        assertEquals("媒体下载失败，点此重试", message("whatever"))
        assertEquals("[M-DNS]", message("media_transport", stage = "dns"))
        assertEquals("[M-HTTP] HTTP 404 · CDN -5 · mmbiz.qpic.cn", message("media_http", stage = "http", http = 404, cdn = -5, host = "mmbiz.qpic.cn"))
        assertEquals("[M-CONNECT] · 证书校验失败", message("media_tls_certificate", stage = "connect"))
        assertEquals("[M-UNKNOWN]", message("media_transport", stage = "weird"))
        assertTrue(MomentsMedia.Failure("x", "route", null, null, "").transient)
        assertTrue(MomentsMedia.Failure("busy", "", null, null, "").transient)
        assertFalse(MomentsMedia.Failure("media_format", "format", null, null, "").transient)
    }

    @Test
    fun errorReceiptsSurfaceTheFailureMessage() {
        val error = JSONObject().put("kind", "error").put("error", "media_limit")
            .put("momentsMediaError", JSONObject().put("code", "media_limit").put("stage", "limit"))
        val message = try { MomentsMedia.receipt(error.toString().toByteArray()); null } catch (e: MomentsMedia.Rejected) { e.message }
        assertEquals("[M-LIMIT]", message)
    }

    @Test
    fun mediaParsingAppliesTheIosValidityRules() {
        val valid = MomentMedia.parse(mediaJson(type = 6), MomentMedia.MAX_POST_MEDIA)
        assertTrue(valid.valid)
        assertTrue(valid.isVideo)
        assertTrue(valid.loadable(true))
        assertEquals(640f / 480f, valid.aspectRatio(), 0.001f)
        assertEquals(16f / 9f, MomentMedia.parse(mediaJson(type = 6).put("width", 0).put("height", 0), 128).aspectRatio(), 0.001f)
        assertEquals("[SRC] 域名/地址未获准：mmbiz.qpic.cn", valid.sourceIssue)
        assertFalse(MomentMedia.parse(mediaJson(key = "short"), 128).valid)
        assertFalse(MomentMedia.parse(mediaJson(index = 128), 128).valid)
        assertFalse(MomentMedia.parse(mediaJson(preview = false), 128).loadable(true))
        assertFalse(MomentMedia.parse(mediaJson(original = false), 128).loadable(false))
        assertEquals("[SRC] 媒体地址格式无效", MomentMedia.sourceIssue(emptyList(), "invalid_address"))
        assertEquals("[SRC] 未找到媒体链接", MomentMedia.sourceIssue(emptyList(), null))
        assertEquals("[SRC] 域名/地址未获准：a.com", MomentMedia.sourceIssue(listOf("a.com"), null))
        val broken = JSONObject().put("index", 500)
        assertEquals(-1, MomentMedia.parse(broken, 128).index)
    }

    @Test
    fun postsReportUnmatchedMediaMetadata() {
        val matched = post(mediaJson())
        assertTrue(matched.mediaMatched)
        assertNull(matched.mediaNotice)
        val unmatched = post(mediaCount = 2, issue = "部分媒体已失效")
        assertFalse(unmatched.mediaMatched)
        assertEquals("2 项媒体的元数据未匹配 · 部分媒体已失效", unmatched.mediaNotice)
        val invalid = post(mediaJson(key = "bad"))
        assertEquals("1 项媒体的元数据未匹配", invalid.mediaNotice)
    }

    @Test
    fun targetsAreOnlyBuiltForLoadableMedia() {
        val p = post(mediaJson(original = false), mediaCount = 1)
        assertNull(MomentsMedia.target(p, p.media.single(), preview = false))
        assertNotNull(MomentsMedia.target(p, p.media.single(), preview = true))
        val item = MomentViewerItem.of(p, p.media.single())
        assertNull(item.target)
        assertEquals("[SRC] 域名/地址未获准：mmbiz.qpic.cn", item.issue)
        val comment = JSONObject().put("username", "wxid_b").put("nickname", "乙").put("content", "").put("created_at", 2)
            .put("images", JSONArray().put(mediaJson(index = 1, key = "zz")))
            .put("emojis", JSONArray().put(JSONObject().put("index", 2).put("md5", "m").put("desc", "微笑").put("available", true)))
        val json = JSONObject().put("id", "123456789").put("publisher", "wxid_a").put("nickname", "作者").put("created_at", 1).put("content", "")
            .put("media_count", 0).put("version", version).put("likes", JSONArray())
            .put("comments", JSONArray().put(comment)).put("media", JSONArray())
        val withComment = parseMoment(json)
        val image = MomentViewerItem.commentImage(withComment, 0, withComment.comments.single().images.single())
        assertNull(image.target)
        assertEquals("comment|123456789|$version|0|image|1", image.key)
        val emoji = MomentViewerItem.commentEmoji(withComment, 0, withComment.comments.single().emojis.single())
        assertNotNull(emoji.target)
        assertEquals("emoji", emoji.target!!.commentKind)
        assertEquals(2, emoji.target!!.index)
    }

    @Test
    fun displayPolicyMatchesTheIosGrid() {
        assertEquals(9, MomentDisplayPolicy.visibleCount(40, expanded = false))
        assertEquals(128, MomentDisplayPolicy.visibleCount(200, expanded = true))
        assertEquals(3, MomentDisplayPolicy.visibleCount(3, expanded = true))
        assertEquals(1, MomentDisplayPolicy.columns(1))
        assertEquals(2, MomentDisplayPolicy.columns(4))
        assertEquals(3, MomentDisplayPolicy.columns(9))
        assertEquals(228, MomentDisplayPolicy.maxGridWidth(1))
        assertEquals(182, MomentDisplayPolicy.maxGridWidth(4))
        assertEquals(272, MomentDisplayPolicy.maxGridWidth(6))
    }

    @Test
    fun albumHelpersChooseContainerTypes() {
        assertEquals("video/mp4", MomentAlbumSave.mimeTypeFor(video = true))
        assertEquals("image/jpeg", MomentAlbumSave.mimeTypeFor(video = false))
        val png = File.createTempFile("moments", ".part")
        try {
            png.writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0))
            assertEquals("png", MomentAlbumSave.extensionFor("image", png))
            assertEquals("mp4", MomentAlbumSave.extensionFor("video", png))
            png.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0))
            assertEquals("jpg", MomentAlbumSave.extensionFor("image", png))
            png.writeBytes("GIF89a.....".toByteArray())
            assertEquals("gif", MomentAlbumSave.extensionFor("image", png))
        } finally {
            png.delete()
        }
    }
}
