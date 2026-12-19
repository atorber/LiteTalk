package dev.agentwechat.litetalk.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** batch2 的转发卡片、媒体、收藏写入与资格探测纯构造测试。 */
class ChatActionRequestsBatch2Test {
    private fun row(
        id: String = "1001",
        body: String = "hello",
        outgoing: Boolean = false,
        timestamp: Long = 1_700_000_000L,
        payload: String = "{}",
    ) = ChatRow(id = id, body = body, outgoing = outgoing, timestamp = timestamp, payload = payload)

    private fun payload(vararg entries: Pair<String, Any>): String {
        val json = JSONObject()
        entries.forEach { (key, value) -> json.put(key, value) }
        return json.toString()
    }

    private fun location(): JSONObject = JSONObject()
        .put("latitude", 31.23)
        .put("longitude", 121.47)
        .put("name", "外滩")
        .put("address", "上海市黄浦区")
        .put("mapType", "roadmap")
        .put("poiId", "poi-1")
        .put("scale", 15)

    private fun forwardCard(payload: String, now: Long = 1_700_000_000_000L): JSONObject =
        ChatRequests.forwardPlan(
            rows = listOf(row(payload = payload)),
            ownAccount = "wxid_me",
            sourceThread = "wxid_peer",
            recipient = "wxid_dest",
            threadTitle = "老友",
            now = now,
        )!!.single()

    @Test
    fun forwardPlanLocationCardUsesSavedCardAction() {
        val request = forwardCard(payload("attachedLocation" to location()))
        assertEquals("send_saved_card_forward", request.getString("action"))
        val draft = request.getJSONObject("draft")
        assertEquals("wxid_me", draft.getString("account"))
        assertEquals("wxid_peer", draft.getString("source"))
        assertEquals("wxid_dest", draft.getString("recipient"))
        assertEquals("转发", draft.getString("title"))
        assertEquals(1_700_000_000L, draft.getLong("created_at"))
        assertEquals(36, draft.getString("operation").length)
        assertFalse(draft.has("confirmed_recipient"))
        val item = draft.getJSONArray("items").getJSONObject(0)
        assertEquals("位置", item.getString("text"))
        assertEquals("wxid_peer", item.getString("sender"))
        assertEquals("老友", item.getString("name"))
        val wire = item.getJSONObject("card").getJSONObject("location")
        assertEquals(31.23, wire.getDouble("lat"), 0.000001)
        assertEquals(121.47, wire.getDouble("lng"), 0.000001)
        assertEquals("外滩", wire.getString("name"))
        assertEquals("上海市黄浦区", wire.getString("address"))
        assertEquals("roadmap", wire.getString("map_type"))
        assertEquals("poi-1", wire.getString("poi_id"))
        assertEquals(15, wire.getInt("scale"))
        assertFalse(wire.has("latitude"))
        assertFalse(wire.has("mapType"))
        assertFalse(item.has("media"))
    }

    @Test
    fun forwardPlanWebLinkCardMapsCamelCaseThumbnail() {
        val link = JSONObject()
            .put("kind", "link")
            .put("title", "一篇文章")
            .put("url", "https://example.com/a")
            .put("summary", "摘要")
            .put("thumbnailURL", "https://example.com/t.jpg")
        val request = forwardCard(payload("forwardAppType" to 5, "attachedLink" to link))
        assertEquals("send_saved_card_forward", request.getString("action"))
        val item = request.getJSONObject("draft").getJSONArray("items").getJSONObject(0)
        assertEquals("链接卡片", item.getString("text"))
        val web = item.getJSONObject("card").getJSONObject("web")
        assertEquals("一篇文章", web.getString("title"))
        assertEquals("https://example.com/a", web.getString("url"))
        assertEquals("摘要", web.getString("summary"))
        assertEquals("https://example.com/t.jpg", web.getString("thumbnail_url"))
        assertFalse(web.has("thumbnailURL"))
    }

    @Test
    fun forwardPlanContactCardKeepsForwardInfoAndCannotCombine() {
        val info = JSONObject()
            .put("messageType", 42)
            .put("username", "wxid_contact")
            .put("nickname", "张三")
        val contact = JSONObject().put("cardKind", "personal").put("forwardInfo", info)
        val contactRow = row(id = "1001", payload = payload("attachedContact" to contact))
        val request = ChatRequests.forwardPlan(
            listOf(contactRow), "wxid_me", "wxid_peer", "wxid_dest", "老友", 1_700_000_000_000L,
        )!!.single()
        assertEquals("send_saved_card_forward", request.getString("action"))
        val item = request.getJSONObject("draft").getJSONArray("items").getJSONObject(0)
        assertEquals("联系人名片", item.getString("text"))
        val wire = item.getJSONObject("card").getJSONObject("contact")
        assertEquals(42, wire.getInt("messageType"))
        assertEquals("wxid_contact", wire.getString("username"))
        assertEquals("张三", wire.getString("nickname"))
        // 名片只能单独转发，合并记录一律拒绝。
        assertNull(
            ChatRequests.forwardPlan(
                listOf(contactRow, row(id = "1002")), "wxid_me", "wxid_peer", "wxid_dest", "老友", 1_700_000_000_000L,
            ),
        )
    }

    @Test
    fun forwardPlanSeparateRichCardUsesSavedRichAction() {
        val rich = JSONObject()
            .put("kind", 4)
            .put("fields", JSONObject().put("title", "视频").put("url", "https://example.com/v"))
            .put("identity", JSONObject())
            .put("separate", true)
        val request = forwardCard(payload("forwardRich" to rich))
        assertEquals("send_saved_rich_forward", request.getString("action"))
        val item = request.getJSONObject("draft").getJSONArray("items").getJSONObject(0)
        assertTrue(item.getString("text").startsWith("视频链接 · "))
        val wire = item.getJSONObject("card").getJSONObject("rich")
        assertEquals(4, wire.getInt("kind"))
        assertTrue(wire.getBoolean("separate"))
        assertEquals("视频", wire.getJSONObject("fields").getString("title"))
    }

    @Test
    fun forwardPlanAnnouncementNeedsPreviewToCombine() {
        val bare = JSONObject()
            .put("kind", 87)
            .put("fields", JSONObject().put("textannouncement", "公告"))
            .put("identity", JSONObject())
            .put("separate", false)
        assertNull(
            ChatRequests.forwardPlan(
                listOf(row(payload = payload("forwardRich" to bare))), "wxid_me", "wxid_peer", "wxid_dest", "老友", 1_700_000_000_000L,
            ),
        )
        // 带 title 预览的群公告可以合并；single + separate=false 走 send_combined_forward。
        bare.getJSONObject("fields").put("title", "群公告")
        val request = forwardCard(payload("forwardRich" to bare))
        assertEquals("send_combined_forward", request.getString("action"))
    }

    @Test
    fun forwardPlanRecordCarriesXmlTranscript() {
        val record = JSONObject()
            .put("title", "聊天记录")
            .put("summary", "摘要")
            .put("transcript", "甲: hi")
            .put("shareRecord", "<recordinfo>x</recordinfo>")
            .put("truncated", false)
        val request = forwardCard(payload("forwardAppType" to 19, "attachedForward" to record))
        assertEquals("send_saved_record_forward", request.getString("action"))
        val item = request.getJSONObject("draft").getJSONArray("items").getJSONObject(0)
        assertEquals("合并转发", item.getString("text"))
        val wire = item.getJSONObject("card").getJSONObject("record")
        assertEquals("聊天记录", wire.getString("title"))
        assertEquals("<recordinfo>x</recordinfo>", wire.getString("xml"))
        assertEquals("甲: hi", wire.getString("transcript"))
        assertEquals("摘要", wire.getString("summary"))
    }

    @Test
    fun forwardPlanPhotoUsesCombinedRecordEvenForSingleRow() {
        val photo = JSONObject().put("protectedPacket", "cGFja2V0")
        val now = 1_700_000_000_000L
        val request = ChatRequests.forwardPlan(
            listOf(row(payload = payload("attachedImage" to photo))),
            "wxid_me", "wxid_peer", "wxid_dest", "老友", now,
        )!!.single()
        assertEquals("send_combined_forward", request.getString("action"))
        val draft = request.getJSONObject("draft")
        assertEquals("老友", draft.getString("title"))
        assertEquals(now / 1000, draft.getLong("created_at"))
        val item = draft.getJSONArray("items").getJSONObject(0)
        assertEquals("图片 · #1001", item.getString("text"))
        assertFalse(item.has("card"))
        val media = item.getJSONObject("media")
        assertEquals("photo", media.getString("kind"))
        assertEquals("cGFja2V0", media.getString("packet"))
        assertFalse(media.has("name"))
        assertFalse(media.has("digest"))
    }

    @Test
    fun forwardPlanVideoFileAndStickerUseMediaWire() {
        val video = JSONObject()
            .put("protectedPacket", "dmlkZW8=")
            .put("seconds", 12)
            .put("copies", JSONArray().put(JSONObject().put("byteCount", 1234)))
        val file = JSONObject().put("name", "报告.pdf").put("protectedPacket", "ZmlsZQ==")
        val sticker = JSONObject().put("protectedPacket", "c3RpY2tlcg==").put("digest", "abc123")
        val rows = listOf(
            row(id = "1001", payload = payload("attachedVideo" to video), timestamp = 1_700_000_001L),
            row(id = "1002", payload = payload("attachedFile" to file), timestamp = 1_700_000_002L),
            row(id = "1003", payload = payload("attachedSticker" to sticker), timestamp = 1_700_000_003L),
        )
        val request = ChatRequests.forwardPlan(rows, "wxid_me", "wxid_peer", "wxid_dest", "老友", 1_700_000_000_000L)!!.single()
        assertEquals("send_combined_forward", request.getString("action"))
        val items = request.getJSONObject("draft").getJSONArray("items")
        assertEquals(3, items.length())
        assertEquals("video", items.getJSONObject(0).getJSONObject("media").getString("kind"))
        val fileMedia = items.getJSONObject(1).getJSONObject("media")
        assertEquals("file", fileMedia.getString("kind"))
        assertEquals("报告.pdf", fileMedia.getString("name"))
        val stickerMedia = items.getJSONObject(2).getJSONObject("media")
        assertEquals("sticker", stickerMedia.getString("kind"))
        assertEquals("abc123", stickerMedia.getString("digest"))
    }

    @Test
    fun forwardSourceLookupCarriesCombinedAndGroupSender() {
        val media = ForwardMedia(ForwardEntry.File, "cGFja2V0", "a.pdf")
        val lookup = ChatRequests.forwardSourceLookup(
            row(id = "77", payload = payload("groupSenderID" to "wxid_member")),
            media, "12345@chatroom", "wxid_me",
        )
        assertTrue(lookup.getBoolean("combined"))
        assertEquals("wxid_me", lookup.getString("account"))
        assertEquals("12345@chatroom", lookup.getString("source"))
        assertEquals("77", lookup.getString("id"))
        assertEquals("wxid_member", lookup.getString("sender"))
        val wire = lookup.getJSONObject("media")
        assertEquals("file", wire.getString("kind"))
        assertEquals("cGFja2V0", wire.getString("packet"))
        assertEquals("a.pdf", wire.getString("name"))
        assertFalse(ChatRequests.forwardSourceLookup(row(), media, "wxid_peer", "wxid_me", combined = false).getBoolean("combined"))
    }

    @Test
    fun favoriteLocationCommandUsesRustFieldNames() {
        val request = ChatRequests.saveFavoriteLocation(
            "op-location",
            row(id = "77", payload = payload("attachedLocation" to location())),
            "wxid_peer",
            "wxid_me",
        )
        assertNotNull(request)
        assertEquals("cloud_favorite_write", request!!.getString("action"))
        val command = request.getJSONObject("command")
        assertEquals("save_location", command.getString("kind"))
        assertEquals("op-location", command.getString("operation"))
        assertEquals("wxid_peer", command.getString("thread"))
        assertEquals("77", command.getString("server_id"))
        assertEquals("", command.getString("sender"))
        assertFalse(command.getBoolean("outgoing"))
        assertEquals(1_700_000_000L, command.getLong("created_at"))
        assertEquals(31.23, command.getDouble("lat"), 0.000001)
        assertEquals(121.47, command.getDouble("lng"), 0.000001)
        assertEquals("外滩", command.getString("poiname"))
        assertEquals("上海市黄浦区", command.getString("label"))
        assertEquals("poi-1", command.getString("poiid"))
        assertEquals(15, command.getInt("scale"))
        assertFalse(command.has("mapType"))
    }

    @Test
    fun favoriteChatMediaCommandCarriesProtocolFields() {
        val photo = row(id = "88", payload = payload("attachedImage" to JSONObject().put("protectedPacket", "cGFja2V0")))
        val image = ChatRequests.saveFavoriteChatMedia("op-image", photo, "wxid_peer", "wxid_me", FavoriteKind.Image)
        val imageCommand = image!!.getJSONObject("command")
        assertEquals("save_chat_media", imageCommand.getString("kind"))
        assertEquals("image", imageCommand.getString("media_kind"))
        assertEquals("cGFja2V0", imageCommand.getString("packet"))
        assertEquals("88", imageCommand.getString("server_id"))
        assertFalse(imageCommand.has("seconds"))

        val videoPayload = JSONObject()
            .put("protectedPacket", "dmlkZW8=")
            .put("seconds", 12)
            .put("copies", JSONArray().put(JSONObject().put("byteCount", 1234)))
        val video = ChatRequests.saveFavoriteChatMedia(
            "op-video", row(id = "89", payload = payload("attachedVideo" to videoPayload)), "wxid_peer", "wxid_me", FavoriteKind.Video,
        )
        val videoCommand = video!!.getJSONObject("command")
        assertEquals("video", videoCommand.getString("media_kind"))
        assertEquals(12L, videoCommand.getLong("seconds"))
        assertNull(ChatRequests.saveFavoriteChatMedia("op-none", photo, "wxid_peer", "wxid_me", FavoriteKind.Text))
    }

    @Test
    fun favoriteManagementCommandsCarryTargetsAndSortBatch() {
        val delete = ChatRequests.deleteFavorite("op-del", 12L, 3L)
        assertEquals("delete", delete.getJSONObject("command").getString("kind"))
        assertEquals(12L, delete.getJSONObject("command").getLong("id"))
        assertEquals(3L, delete.getJSONObject("command").getLong("sequence"))
        assertEquals("new text", ChatRequests.editFavoriteText("op-ed", 12L, 3L, "new text").getJSONObject("command").getString("text"))
        val link = ChatRequests.editFavoriteLink("op-link", 12L, 3L, "T", "https://e.com").getJSONObject("command")
        assertEquals("edit_link", link.getString("kind"))
        assertEquals("https://e.com", link.getString("address"))
        val tags = ChatRequests.setFavoriteTags("op-tags", 12L, 3L, listOf("a", "b")).getJSONObject("command")
        assertEquals("tags", tags.getString("kind"))
        assertEquals(2, tags.getJSONArray("tags").length())
        val batch = ChatRequests.deleteFavorites("op-batch", listOf(FavoriteTarget(9L, 2L), FavoriteTarget(3L, 1L)))
        val targets = batch.getJSONObject("command").getJSONArray("targets")
        assertEquals("delete_batch", batch.getJSONObject("command").getString("kind"))
        assertEquals(3L, targets.getJSONObject(0).getLong("id"))
        assertEquals(9L, targets.getJSONObject(1).getLong("id"))
        val add = ChatRequests.addFavoriteTagsBatch("op-add", listOf(FavoriteTarget(4L, 5L)), listOf("x"))
        assertEquals("add_tags_batch", add.getJSONObject("command").getString("kind"))
        assertEquals("x", add.getJSONObject("command").getJSONArray("tags").getString(0))
    }

    @Test
    fun favoriteDecisionCoversSupportedAndBlockedKinds() {
        assertEquals(FavoriteKind.Text, favoriteDecision(row(body = "hello"), "wxid_peer").kind)
        val link = JSONObject().put("kind", "link").put("title", "T").put("url", "https://e.com")
        assertEquals(FavoriteKind.Link, favoriteDecision(row(payload = payload("attachedLink" to link)), null).kind)
        val locationRow = row(payload = payload("attachedLocation" to location()))
        assertEquals(FavoriteKind.Location, favoriteDecision(locationRow, "wxid_peer").kind)
        assertNull(favoriteDecision(locationRow, null).kind)
        val imageRow = row(payload = payload("attachedImage" to JSONObject().put("protectedPacket", "cGFja2V0")))
        assertEquals(FavoriteKind.Image, favoriteDecision(imageRow, "wxid_peer").kind)
        val video = JSONObject()
            .put("protectedPacket", "dmlkZW8=")
            .put("copies", JSONArray().put(JSONObject().put("byteCount", 1234)))
        assertEquals(FavoriteKind.Video, favoriteDecision(row(payload = payload("attachedVideo" to video)), "wxid_peer").kind)
        assertNull(favoriteDecision(row(payload = payload("attachedVoice" to JSONObject())), "wxid_peer").kind)
        assertNull(favoriteDecision(row(payload = payload("attachedFile" to JSONObject())), "wxid_peer").kind)
        assertNull(favoriteDecision(row(payload = payload("attachedSticker" to JSONObject())), "wxid_peer").kind)
        assertNull(favoriteDecision(row(payload = "{\"recalled\":true}"), "wxid_peer").kind)
    }

    @Test
    fun canForwardMediaNeedsEligibleLookupWithCombinedFlag() {
        val image = row(payload = payload("attachedImage" to JSONObject().put("protectedPacket", "cGFja2V0")))
        assertFalse(MessageActionRules.canForward(image, "wxid_peer").enabled)
        val lookups = mutableListOf<JSONObject>()
        val verdict = MessageActionRules.canForward(image, "wxid_peer", "wxid_me") { lookup ->
            val json = JSONObject(lookup)
            lookups += json
            json.getBoolean("combined") && json.getJSONObject("media").getString("kind") == "photo"
        }
        assertTrue(verdict.enabled)
        assertEquals(1, lookups.size)
        assertEquals("wxid_me", lookups.single().getString("account"))
        assertEquals("wxid_peer", lookups.single().getString("source"))
        assertFalse(MessageActionRules.canForward(image, "wxid_peer", "wxid_me") { false }.enabled)
        assertFalse(MessageActionRules.canForward(image, "wxid_peer", "wxid_me") { error("probe failed") }.enabled)
        // 纯文本不触达资格探测。
        assertTrue(MessageActionRules.canForward(row(), "wxid_peer", "wxid_me") { error("unexpected") }.enabled)
    }
}
