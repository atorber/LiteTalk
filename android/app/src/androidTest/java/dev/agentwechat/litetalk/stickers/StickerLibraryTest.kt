package dev.agentwechat.litetalk.stickers

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 表情库控制面测试：请求构造（Rust deny_unknown_fields / Option 语义）、回执严格解析、
 * 编辑兑现判定与错误文案。不触任何 JNI。
 */
class StickerLibraryTest {
    private val digest = "0123456789abcdef0123456789abcdef"
    private val other = "fedcba9876543210fedcba9876543210"
    private val operation = "11111111-2222-3333-4444-555555555555"

    private fun result(
        saved: List<String>? = null,
        packs: List<StickerPackRow>? = null,
        addedFeed: Boolean? = null,
        complete: Boolean? = null,
        mutation: String? = null,
    ) = StickerLibraryResult(saved, packs, addedFeed, complete, null, null, null, mutation)

    private fun reply(library: JSONObject): JSONObject =
        JSONObject().put("kind", "library").put("library", library)

    // ---- 标识与请求构造 ----

    @Test
    fun digestMustBeCanonicalLowercaseHex() {
        assertTrue(StickerLibrary.validDigest(digest))
        assertFalse(StickerLibrary.validDigest(digest.uppercase()))
        assertFalse(StickerLibrary.validDigest(digest.dropLast(1)))
        assertFalse(StickerLibrary.validDigest(digest + "0"))
        assertFalse(StickerLibrary.validDigest(""))
    }

    @Test
    fun packIdRejectsPaddingControlAndOversize() {
        assertTrue(StickerLibrary.validPack("com.example.pack"))
        assertFalse(StickerLibrary.validPack(""))
        assertFalse(StickerLibrary.validPack(" com.example.pack"))
        assertFalse(StickerLibrary.validPack("com.example.pack\n"))
        assertFalse(StickerLibrary.validPack("a".repeat(StickerLibrary.MAX_PACK_BYTES + 1)))
    }

    @Test
    fun newOperationIsCanonicalUuid() {
        val first = StickerLibrary.newOperation()
        val second = StickerLibrary.newOperation()
        assertTrue(StickerLibrary.validOperation(first))
        assertTrue(StickerLibrary.validOperation(second))
        assertFalse(first == second)
    }

    @Test
    fun requestOnlyCarriesGenerationForReconcile() {
        val plain = StickerLibrary.request(StickerLibrary.saved())
        assertEquals("sticker_library", plain.getString("action"))
        assertFalse(plain.has("generation"))
        assertEquals("saved", plain.getJSONObject("query").getString("command"))

        val reconcile = StickerLibrary.request(StickerLibrary.reconcile(), generation = 42L)
        assertEquals(42L, reconcile.getLong("generation"))
        assertEquals("reconcile", reconcile.getJSONObject("query").getString("command"))
    }

    @Test
    fun optionalCommandFieldsAreOmittedRatherThanNulled() {
        val move = StickerLibrary.moveSaved(operation, digest, anchor = null, expectedOrder = null)
        assertEquals("move_saved", move.getString("command"))
        assertFalse(move.has("anchor"))
        assertFalse(move.has("expected_order"))

        val ordered = StickerLibrary.moveSaved(operation, digest, anchor = other, expectedOrder = listOf(digest, other))
        assertEquals(other, ordered.getString("anchor"))
        assertEquals(2, ordered.getJSONArray("expected_order").length())

        val remove = StickerLibrary.removeSaved(operation, digest, expectedOrder = listOf(digest))
        assertTrue(remove.getJSONArray("expected_order").length() == 1)
        val bare = StickerLibrary.removeSaved(operation, digest, expectedOrder = null)
        assertFalse(bare.has("expected_order"))
    }

    @Test
    fun packsDetailAndAssetShapesMatchRust() {
        val added = StickerLibrary.packs(added = true)
        assertEquals("packs", added.getString("command"))
        assertTrue(added.getBoolean("added"))
        assertFalse(added.getBoolean("more"))
        assertTrue(StickerLibrary.packs(added = false, more = true).getBoolean("more"))

        assertEquals("pack-1", StickerLibrary.detail("pack-1").getString("pack"))

        val asset = StickerLibrary.asset(digest)
        assertEquals(digest, asset.getString("id"))
        assertFalse(asset.has("pack"))
        assertFalse(asset.getBoolean("pack_icon"))
        val icon = StickerLibrary.asset(digest, pack = "pack-1", packIcon = true)
        assertEquals("pack-1", icon.getString("pack"))
        assertTrue(icon.getBoolean("pack_icon"))

        val received = StickerLibrary.saveReceived(operation, digest, "wxid_peer", "123", "cGFja2V0")
        assertEquals("save_received", received.getString("command"))
        assertEquals("wxid_peer", received.getString("thread"))
        assertEquals("123", received.getString("server_id"))
    }

    @Test
    fun makerOptionsOnlyAcceptsKnownEdges() {
        for (edge in StickerMedia.EDGES) {
            assertNotNull(StickerLibrary.makerOptions(edge))
            assertEquals(edge, StickerLibrary.makerOptions(edge)!!.getInt("edge"))
        }
        assertNull(StickerLibrary.makerOptions(200))
        assertNull(StickerLibrary.makerOptions(0))
    }

    // ---- 回执解析 ----

    @Test
    fun savedReplyParsesIntoOrderedIds() {
        val reply = StickerLibraryReplies.parse(
            reply(JSONObject().put("saved", JSONArray().put(digest).put(other))),
        )
        val ok = reply as StickerLibraryReply.Ok
        assertEquals(listOf(digest, other), ok.result.saved)
        assertNull(ok.result.packs)
        assertNull(ok.result.mutation)
    }

    @Test
    fun packsReplyRequiresCanonicalPackIds() {
        val row = JSONObject()
            .put("id", "pack-1")
            .put("name", "表情包")
            .put("caption", "说明")
            .put("eligible", true)
            .put("hasIcon", false)
        val ok = StickerLibraryReplies.parse(
            reply(JSONObject().put("packs", JSONArray().put(row)).put("addedFeed", true).put("complete", true)),
        ) as StickerLibraryReply.Ok
        assertEquals(1, ok.result.packs!!.size)
        assertEquals("pack-1", ok.result.packs!![0].id)
        assertEquals(true, ok.result.addedFeed)
        assertEquals(true, ok.result.complete)

        val broken = JSONObject().put("id", " pack-1").put("name", "x")
        val failed = StickerLibraryReplies.parse(
            reply(JSONObject().put("packs", JSONArray().put(broken))),
        )
        assertTrue(failed is StickerLibraryReply.Failed)
    }

    @Test
    fun detailReplyCarriesEntriesAndAddedFlag() {
        val detail = JSONObject().put("id", "pack-1").put("name", "表情包")
        val entry = JSONObject().put("id", digest).put("isLoadable", true)
        val ok = StickerLibraryReplies.parse(
            reply(
                JSONObject()
                    .put("detail", detail)
                    .put("isAdded", true)
                    .put("entries", JSONArray().put(entry)),
            ),
        ) as StickerLibraryReply.Ok
        assertEquals("pack-1", ok.result.detail!!.id)
        assertEquals(true, ok.result.isAdded)
        assertEquals(digest, ok.result.entries!![0].id)
        assertTrue(ok.result.entries!![0].isLoadable)
    }

    @Test
    fun mutationReplyOnlyAcceptsFourStates() {
        for (state in listOf("accepted", "rejected", "not_submitted", "needs_review")) {
            val ok = StickerLibraryReplies.parse(reply(JSONObject().put("mutation", state)))
            assertTrue(ok is StickerLibraryReply.Ok)
            assertEquals(state, (ok as StickerLibraryReply.Ok).result.mutation)
        }
        val unknown = StickerLibraryReplies.parse(reply(JSONObject().put("mutation", "pending")))
        assertTrue(unknown is StickerLibraryReply.Failed)
    }

    @Test
    fun emptyOrForeignRepliesAreRejected() {
        assertTrue(StickerLibraryReplies.parse(JSONObject()) is StickerLibraryReply.Failed)
        assertTrue(
            StickerLibraryReplies.parse(reply(JSONObject())) is StickerLibraryReply.Failed,
        )
        assertTrue(
            StickerLibraryReplies.parse(JSONObject().put("kind", "library")) is StickerLibraryReply.Failed,
        )
        assertTrue(
            StickerLibraryReplies.parse(
                reply(JSONObject().put("saved", JSONArray().put("not-a-digest"))),
            ) is StickerLibraryReply.Failed,
        )
    }

    @Test
    fun serviceRejectionKeepsCode() {
        val reply = StickerLibraryReplies.parse(
            JSONObject()
                .put("kind", "error")
                .put("error", "sticker_library_rejected")
                .put("stickerServiceCode", 7),
        ) as StickerLibraryReply.Rejected
        assertEquals(7, reply.code)
        assertTrue(StickerLibraryReplies.guaranteesNotSubmitted(reply))
    }

    @Test
    fun failureReasonsMapToNotSubmittedOrUnknown() {
        for (reason in listOf("cancelled", "invalid_request", "invalid_state", "busy", "expired")) {
            assertTrue(StickerLibraryReplies.guaranteesNotSubmitted(StickerLibraryReply.Failed(reason)))
        }
        assertFalse(StickerLibraryReplies.guaranteesNotSubmitted(StickerLibraryReply.Failed("timeout")))
        assertFalse(StickerLibraryReplies.guaranteesNotSubmitted(StickerLibraryReply.Failed("invalid_reply")))
        assertFalse(
            StickerLibraryReplies.guaranteesNotSubmitted(
                StickerLibraryReply.Ok(result(mutation = "needs_review")),
            ),
        )
        assertTrue(
            StickerLibraryReplies.guaranteesNotSubmitted(
                StickerLibraryReply.Ok(result(mutation = "not_submitted")),
            ),
        )
    }

    @Test
    fun messageAndStatusLabelsAreHumanReadable() {
        assertEquals("已同步。", StickerLibraryReplies.mutationLabel("accepted"))
        assertNull(StickerLibraryReplies.mutationLabel(null))
        assertEquals(
            "服务端拒绝了此操作（7）。",
            StickerLibraryReplies.message(StickerLibraryReply.Rejected(7)),
        )
        assertEquals("操作已取消。", StickerLibraryReplies.message(StickerLibraryReply.Failed("cancelled")))
        assertEquals("连接尚未就绪。", StickerLibraryReplies.message(StickerLibraryReply.Failed("invalid_state")))
        assertEquals("已读取。", StickerLibraryReplies.message(StickerLibraryReply.Ok(result(saved = emptyList()))))
        assertEquals("读取超时。", StickerLibraryReplies.readStatusLabel(9))
        assertEquals("未能读取表情。", StickerLibraryReplies.readStatusLabel(0))
    }

    // ---- 编辑兑现判定 ----

    @Test
    fun saveAndRemoveUseListPresence() {
        val save = StickerEdit.Save(digest)
        assertEquals("saved:" + digest, save.key)
        assertTrue(save.verified(result(saved = listOf(digest))))
        assertFalse(save.verified(result(saved = listOf(other))))
        assertFalse(save.verified(result(saved = null)))

        val remove = StickerEdit.Remove(digest)
        assertTrue(remove.verified(result(saved = listOf(other))))
        assertFalse(remove.verified(result(saved = listOf(digest))))
        assertFalse(remove.verified(result(saved = null)))
    }

    @Test
    fun moveRequiresNeighbourOrFirstPosition() {
        val first = StickerEdit.Move(digest, anchor = null)
        assertTrue(first.verified(result(saved = listOf(digest, other))))
        assertFalse(first.verified(result(saved = listOf(other, digest))))
        assertFalse(first.verified(result(saved = emptyList())))

        val after = StickerEdit.Move(digest, anchor = other)
        assertTrue(after.verified(result(saved = listOf(other, digest))))
        assertFalse(after.verified(result(saved = listOf(digest, other))))
        assertFalse(after.verified(result(saved = listOf(other))))
        assertFalse(after.isValid() && after.anchor == digest)
        assertFalse(StickerEdit.Move(digest, digest).isValid())
        assertFalse(StickerEdit.Move("bad", null).isValid())
    }

    @Test
    fun packEditNeedsCompleteAddedFeed() {
        val pack = StickerEdit.Pack("pack-1", added = true)
        val rows = listOf(StickerPackRow("pack-1", "名称", "", eligible = true, hasIcon = false))
        assertTrue(pack.verified(result(packs = rows, addedFeed = true, complete = true)))
        assertFalse(pack.verified(result(packs = rows, addedFeed = true, complete = false)))
        assertFalse(pack.verified(result(packs = rows, addedFeed = null, complete = true)))
        assertFalse(pack.verified(result(packs = emptyList(), addedFeed = true, complete = true)))
        assertTrue(
            StickerEdit.Pack("pack-1", added = false)
                .verified(result(packs = emptyList(), addedFeed = true, complete = true)),
        )
    }

    @Test
    fun editJsonRoundTripsThroughJournalFormat() {
        for (edit in listOf(
            StickerEdit.Save(digest),
            StickerEdit.Remove(digest),
            StickerEdit.Move(digest, other),
            StickerEdit.Move(digest, null),
            StickerEdit.Pack("pack-1", true),
            StickerEdit.Pack("pack-1", false),
        )) {
            assertEquals(edit, StickerEdit.fromJson(edit.toJson()))
        }
        assertNull(StickerEdit.fromJson(JSONObject().put("kind", "unknown")))
        assertNull(StickerEdit.fromJson(JSONObject().put("kind", "save").put("id", "bad")))
    }

    @Test
    fun mediaBudgetsMirrorRustLimits() {
        assertEquals(16 * 1024 * 1024, StickerMedia.MAX_SEND_BYTES.let { StickerMedia.MAX_SEND_BYTES })
        assertEquals("表情为空。", StickerMedia.sizeReason(ByteArray(0)))
        assertNull(StickerMedia.sizeReason(ByteArray(1024)))
        assertEquals("表情超过 16 MiB 上限。", StickerMedia.sizeReason(ByteArray(StickerMedia.MAX_SEND_BYTES + 1)))
        assertEquals(1024 * 1024, StickerMedia.MAX_GIF_BYTES)
    }

    @Test
    fun digestIsLowercaseMd5Hex() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", StickerMedia.digest(ByteArray(0)))
        assertEquals("0cc175b9c0f1b6a831c399e269772661", StickerMedia.digest("a".toByteArray()))
        assertTrue(StickerLibrary.validDigest(StickerMedia.digest("hello".toByteArray())))
    }
}