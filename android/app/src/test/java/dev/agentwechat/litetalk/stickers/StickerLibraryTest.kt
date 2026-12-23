package dev.agentwechat.litetalk.stickers

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val OPERATION = "0f1e2d3c-4b5a-4968-8776-655443332211"
private const val OTHER_OPERATION = "1a2b3c4d-5e6f-4071-8283-94a5b6c7d8e9"
private const val DIGEST_A = "0123456789abcdef0123456789abcdef"
private const val DIGEST_B = "fedcba9876543210fedcba9876543210"
private const val DIGEST_C = "00112233445566778899aabbccddeeff"
private const val PACK = "pack_alpha"

private fun digest(index: Int): String = "%032x".format(index)

private fun library(body: JSONObject): JSONObject = JSONObject().put("kind", "library").put("library", body)

private fun packRow(id: String, name: String = "Pack", eligible: Boolean = true, hasIcon: Boolean = true) =
    JSONObject().put("id", id).put("name", name).put("caption", "caption").put("eligible", eligible).put("hasIcon", hasIcon)

private fun result(
    saved: List<String>? = null,
    packs: List<JSONObject>? = null,
    addedFeed: Boolean? = null,
    complete: Boolean? = null,
    detail: JSONObject? = null,
    isAdded: Boolean? = null,
    entries: List<JSONObject>? = null,
    mutation: String? = null,
): StickerLibraryResult = StickerLibraryResult(
    saved,
    packs?.map { StickerPackRow(it.getString("id"), it.optString("name"), it.optString("caption"), it.optBoolean("eligible"), it.optBoolean("hasIcon")) },
    addedFeed,
    complete,
    detail?.let { StickerPackRow(it.getString("id"), it.optString("name"), it.optString("caption"), it.optBoolean("eligible"), it.optBoolean("hasIcon")) },
    isAdded,
    entries?.map { StickerPackEntry(it.getString("id"), it.optBoolean("isLoadable"), it.optString("caption")) },
    mutation,
)

/**
 * 表情库请求/回执/编辑语义的宿主单测：StickerLibrary 与 StickerLibraryReplies 是纯 JVM 代码，
 * 命令名与回执形状必须与 rust/crates/protocol-bridge/src/sticker_library.rs 逐字一致。
 */
class StickerLibraryTest {
    @Test
    fun readCommandsUseTheRustCommandNames() {
        assertEquals("saved", StickerLibrary.saved().getString("command"))
        assertEquals("reconcile", StickerLibrary.reconcile().getString("command"))

        val packs = StickerLibrary.packs(added = true)
        assertEquals("packs", packs.getString("command"))
        assertTrue(packs.getBoolean("added"))
        assertFalse(packs.getBoolean("more"))
        assertTrue(StickerLibrary.packs(added = false, more = true).getBoolean("more"))

        val detail = StickerLibrary.detail(PACK)
        assertEquals("detail", detail.getString("command"))
        assertEquals(PACK, detail.getString("pack"))

        val reconcile = StickerLibrary.reconcile()
        assertEquals(1, reconcile.length())
    }

    @Test
    fun writeCommandsCarryOperationAndOmitAbsentOptionals() {
        val move = StickerLibrary.moveSaved(OPERATION, DIGEST_A, anchor = null, expectedOrder = null)
        assertEquals("move_saved", move.getString("command"))
        assertEquals(OPERATION, move.getString("operation"))
        assertEquals(DIGEST_A, move.getString("id"))
        assertFalse(move.has("anchor"))
        assertFalse(move.has("expected_order"))

        val anchored = StickerLibrary.moveSaved(OPERATION, DIGEST_A, anchor = DIGEST_B, expectedOrder = listOf(DIGEST_B, DIGEST_A))
        assertEquals(DIGEST_B, anchored.getString("anchor"))
        val order = anchored.getJSONArray("expected_order")
        assertEquals(2, order.length())
        assertEquals(DIGEST_B, order.getString(0))
        assertEquals(DIGEST_A, order.getString(1))

        val remove = StickerLibrary.removeSaved(OPERATION, DIGEST_A, expectedOrder = null)
        assertEquals("remove_saved", remove.getString("command"))
        assertFalse(remove.has("expected_order"))
        assertEquals(3, remove.length())

        val setPack = StickerLibrary.setPack(OPERATION, PACK, added = true)
        assertEquals("set_pack", setPack.getString("command"))
        assertEquals(OPERATION, setPack.getString("operation"))
        assertEquals(PACK, setPack.getString("pack"))
        assertTrue(setPack.getBoolean("added"))

        val received = StickerLibrary.saveReceived(OPERATION, DIGEST_A, thread = "wxid_peer", serverId = "42", packet = "packet")
        assertEquals("save_received", received.getString("command"))
        assertEquals("wxid_peer", received.getString("thread"))
        assertEquals("42", received.getString("server_id"))
        assertEquals("packet", received.getString("packet"))

        val prepared = StickerLibrary.preparedSave(OPERATION, DIGEST_A)
        assertEquals(OPERATION, prepared.getString("operation"))
        assertEquals(DIGEST_A, prepared.getString("id"))
    }

    @Test
    fun requestEnvelopeOnlyCarriesGenerationWhenGiven() {
        val query = StickerLibrary.saved()
        val plain = StickerLibrary.request(query)
        assertEquals("sticker_library", plain.getString("action"))
        assertEquals(query.toString(), plain.getJSONObject("query").toString())
        assertFalse(plain.has("generation"))

        val bound = StickerLibrary.request(StickerLibrary.reconcile(), generation = 7L)
        assertEquals(7L, bound.getLong("generation"))
    }

    @Test
    fun assetAndMakerOptionsFollowTheRustShapes() {
        val saved = StickerLibrary.asset(DIGEST_A)
        assertEquals(DIGEST_A, saved.getString("id"))
        assertFalse(saved.has("pack"))
        assertFalse(saved.getBoolean("pack_icon"))

        val entry = StickerLibrary.asset(DIGEST_A, pack = PACK, packIcon = true)
        assertEquals(PACK, entry.getString("pack"))
        assertTrue(entry.getBoolean("pack_icon"))

        for (edge in listOf(160, 240, 320, 512)) {
            assertEquals(edge, StickerLibrary.makerOptions(edge)?.getInt("edge"))
        }
        for (edge in listOf(0, 100, 161, 500, 1024)) {
            assertNull(StickerLibrary.makerOptions(edge))
        }
    }

    @Test
    fun identifiersMirrorTheRustParsers() {
        assertTrue(StickerLibrary.validOperation(OPERATION))
        assertTrue(StickerLibrary.validOperation(StickerLibrary.newOperation()))
        assertFalse(StickerLibrary.validOperation(OPERATION.uppercase()))
        assertFalse(StickerLibrary.validOperation("0f1e2d3c4b5a4968877665544332211"))
        assertFalse(StickerLibrary.validOperation(""))
        assertFalse(StickerLibrary.validOperation(OPERATION + " "))

        assertTrue(StickerLibrary.validDigest(DIGEST_A))
        assertFalse(StickerLibrary.validDigest(DIGEST_A.uppercase()))
        assertFalse(StickerLibrary.validDigest(DIGEST_A.dropLast(1)))
        assertFalse(StickerLibrary.validDigest(DIGEST_A + "0"))
        assertFalse(StickerLibrary.validDigest(""))

        assertTrue(StickerLibrary.validPack(PACK))
        assertTrue(StickerLibrary.validPack("a b"))
        assertFalse(StickerLibrary.validPack(""))
        assertFalse(StickerLibrary.validPack(" "))
        assertFalse(StickerLibrary.validPack(" leading"))
        assertFalse(StickerLibrary.validPack("trailing "))
        assertFalse(StickerLibrary.validPack("tab\tinside"))
        assertFalse(StickerLibrary.validPack("x".repeat(StickerLibrary.MAX_PACK_BYTES + 1)))
        assertTrue(StickerLibrary.validPack("x".repeat(StickerLibrary.MAX_PACK_BYTES)))
    }

    @Test
    fun parserProjectsRowsAndKeepsAbsentKeysNull() {
        val reply = StickerLibraryReplies.parse(
            library(
                JSONObject()
                    .put("saved", JSONArray(listOf(DIGEST_A, DIGEST_B)))
                    .put("packs", JSONArray(listOf(packRow(PACK, name = "Alpha"))))
                    .put("addedFeed", true)
                    .put("complete", false)
                    .put("detail", packRow(PACK, name = "Detail", eligible = false, hasIcon = false))
                    .put("isAdded", true)
                    .put("entries", JSONArray(listOf(JSONObject().put("id", DIGEST_C).put("isLoadable", true).put("caption", "cap"))))
                    .put("mutation", "accepted"),
            ),
        )
        assertTrue(reply is StickerLibraryReply.Ok)
        val body = (reply as StickerLibraryReply.Ok).result
        assertEquals(listOf(DIGEST_A, DIGEST_B), body.saved)
        assertEquals(1, body.packs?.size)
        assertEquals("Alpha", body.packs?.first()?.name)
        assertEquals(true, body.addedFeed)
        assertEquals(false, body.complete)
        assertEquals(false, body.detail?.eligible)
        assertEquals(false, body.detail?.hasIcon)
        assertEquals(true, body.isAdded)
        assertEquals(StickerPackEntry(DIGEST_C, true, "cap"), body.entries?.first())
        assertEquals("accepted", body.mutation)

        val minimal = StickerLibraryReplies.parse(library(JSONObject().put("saved", JSONArray())))
        val absent = (minimal as StickerLibraryReply.Ok).result
        assertEquals(emptyList<String>(), absent.saved)
        assertNull(absent.packs)
        assertNull(absent.addedFeed)
        assertNull(absent.complete)
        assertNull(absent.detail)
        assertNull(absent.isAdded)
        assertNull(absent.entries)
        assertNull(absent.mutation)

        val explicitNull = StickerLibraryReplies.parse(
            library(JSONObject().put("saved", JSONArray()).put("addedFeed", JSONObject.NULL).put("mutation", JSONObject.NULL)),
        )
        val nulled = (explicitNull as StickerLibraryReply.Ok).result
        assertNull(nulled.addedFeed)
        assertNull(nulled.mutation)
    }

    @Test
    fun parserRejectsEveryMalformedShape() {
        val rejected = StickerLibraryReplies.parse(
            JSONObject().put("kind", "error").put("error", "sticker_library_rejected").put("stickerServiceCode", -3),
        )
        assertEquals(StickerLibraryReply.Rejected(-3), rejected)

        assertEquals(
            StickerLibraryReply.Failed("busy"),
            StickerLibraryReplies.parse(JSONObject().put("kind", "error").put("error", "busy")),
        )
        assertEquals(
            StickerLibraryReply.Failed("invalid_reply"),
            StickerLibraryReplies.parse(JSONObject().put("kind", "error")),
        )
        assertEquals(
            StickerLibraryReply.Failed("invalid_reply"),
            StickerLibraryReplies.parse(JSONObject().put("kind", "library")),
        )
        assertEquals(
            StickerLibraryReply.Failed("invalid_reply"),
            StickerLibraryReplies.parse(JSONObject().put("kind", "something_else").put("library", JSONObject())),
        )
        assertEquals(
            StickerLibraryReply.Failed("invalid_reply"),
            StickerLibraryReplies.parse(library(JSONObject().put("addedFeed", true))),
        )

        val badDigest = library(JSONObject().put("saved", JSONArray(listOf(DIGEST_A.uppercase()))))
        assertEquals(StickerLibraryReply.Failed("invalid_reply"), StickerLibraryReplies.parse(badDigest))
        val badPack = library(JSONObject().put("packs", JSONArray(listOf(packRow(" padded ")))))
        assertEquals(StickerLibraryReply.Failed("invalid_reply"), StickerLibraryReplies.parse(badPack))
        val badDetail = library(JSONObject().put("detail", packRow("")))
        assertEquals(StickerLibraryReply.Failed("invalid_reply"), StickerLibraryReplies.parse(badDetail))
        val badEntry = library(JSONObject().put("entries", JSONArray(listOf(JSONObject().put("id", "nope")))))
        assertEquals(StickerLibraryReply.Failed("invalid_reply"), StickerLibraryReplies.parse(badEntry))
        val badMutation = library(JSONObject().put("saved", JSONArray()).put("mutation", "maybe"))
        assertEquals(StickerLibraryReply.Failed("invalid_reply"), StickerLibraryReplies.parse(badMutation))

        val tooMany = library(JSONObject().put("saved", JSONArray((0..StickerLibrary.MAX_ITEMS).map { digest(it) })))
        assertEquals(StickerLibraryReply.Failed("invalid_reply"), StickerLibraryReplies.parse(tooMany))
        val atLimit = library(JSONObject().put("saved", JSONArray((0 until StickerLibrary.MAX_ITEMS).map { digest(it) })))
        assertTrue(StickerLibraryReplies.parse(atLimit) is StickerLibraryReply.Ok)
    }

    @Test
    fun labelsAndNotSubmittedGuaranteesFollowTheWireValues() {
        assertEquals("已同步。", StickerLibraryReplies.mutationLabel("accepted"))
        assertEquals("服务端拒绝了此操作。", StickerLibraryReplies.mutationLabel("rejected"))
        assertEquals("未提交。请刷新列表后检查。", StickerLibraryReplies.mutationLabel("not_submitted"))
        assertEquals("结果待确认。请刷新列表，勿重复操作。", StickerLibraryReplies.mutationLabel("needs_review"))
        assertNull(StickerLibraryReplies.mutationLabel("maybe"))
        assertNull(StickerLibraryReplies.mutationLabel(null))

        assertEquals("已读取。", StickerLibraryReplies.message(StickerLibraryReply.Ok(result(saved = emptyList()))))
        assertEquals("服务端拒绝了此操作（-3）。", StickerLibraryReplies.message(StickerLibraryReply.Rejected(-3)))
        assertEquals("操作已取消。", StickerLibraryReplies.message(StickerLibraryReply.Failed("cancelled")))
        assertEquals("连接尚未就绪。", StickerLibraryReplies.message(StickerLibraryReply.Failed("invalid_state")))
        assertEquals("上一个操作仍在进行，请稍后再试。", StickerLibraryReplies.message(StickerLibraryReply.Failed("busy")))
        assertEquals("登录已过期，请重新登录。", StickerLibraryReplies.message(StickerLibraryReply.Failed("expired")))
        assertEquals("未能读取微信表情库，可稍后重试。", StickerLibraryReplies.message(StickerLibraryReply.Failed("transport")))

        assertFalse(StickerLibraryReplies.guaranteesNotSubmitted(StickerLibraryReply.Ok(result(saved = emptyList(), mutation = "accepted"))))
        assertTrue(StickerLibraryReplies.guaranteesNotSubmitted(StickerLibraryReply.Ok(result(saved = emptyList(), mutation = "not_submitted"))))
        assertTrue(StickerLibraryReplies.guaranteesNotSubmitted(StickerLibraryReply.Ok(result(saved = emptyList(), mutation = "rejected"))))
        assertFalse(StickerLibraryReplies.guaranteesNotSubmitted(StickerLibraryReply.Ok(result(saved = emptyList(), mutation = "needs_review"))))
        assertTrue(StickerLibraryReplies.guaranteesNotSubmitted(StickerLibraryReply.Rejected(0)))
        for (error in listOf("cancelled", "invalid_request", "invalid_state", "busy", "expired")) {
            assertTrue(error, StickerLibraryReplies.guaranteesNotSubmitted(StickerLibraryReply.Failed(error)))
        }
        assertFalse(StickerLibraryReplies.guaranteesNotSubmitted(StickerLibraryReply.Failed("transport")))

        val labels = (1..9).map { StickerLibraryReplies.readStatusLabel(it) }
        assertEquals(9, labels.toSet().size)
        assertTrue(labels.none { it.isBlank() })
        assertEquals("未能读取表情。", StickerLibraryReplies.readStatusLabel(0))
        assertEquals("未能读取表情。", StickerLibraryReplies.readStatusLabel(10))
    }

    @Test
    fun editKeysValidityAndJsonRoundTrip() {
        assertEquals("saved:" + DIGEST_A, StickerEdit.Save(DIGEST_A).key)
        assertEquals("saved:" + DIGEST_A, StickerEdit.Remove(DIGEST_A).key)
        assertEquals("saved:" + DIGEST_A, StickerEdit.Move(DIGEST_A, DIGEST_B).key)
        assertEquals("pack:" + PACK, StickerEdit.Pack(PACK, added = true).key)

        assertTrue(StickerEdit.Save(DIGEST_A).isValid())
        assertFalse(StickerEdit.Save(DIGEST_A.uppercase()).isValid())
        assertFalse(StickerEdit.Remove("").isValid())
        assertTrue(StickerEdit.Move(DIGEST_A, null).isValid())
        assertTrue(StickerEdit.Move(DIGEST_A, DIGEST_B).isValid())
        assertFalse(StickerEdit.Move(DIGEST_A, DIGEST_A).isValid())
        assertFalse(StickerEdit.Move(DIGEST_A, "nope").isValid())
        assertTrue(StickerEdit.Pack(PACK, added = false).isValid())
        assertFalse(StickerEdit.Pack(" padded ", added = false).isValid())

        val edits = listOf(
            StickerEdit.Save(DIGEST_A),
            StickerEdit.Remove(DIGEST_A),
            StickerEdit.Move(DIGEST_A, null),
            StickerEdit.Move(DIGEST_A, DIGEST_B),
            StickerEdit.Pack(PACK, added = true),
        )
        for (edit in edits) {
            assertEquals(edit, StickerEdit.fromJson(edit.toJson()))
        }
        assertEquals("move", StickerEdit.Move(DIGEST_A, null).toJson().getString("kind"))
        assertFalse(StickerEdit.Move(DIGEST_A, null).toJson().has("anchor"))
        assertTrue(StickerEdit.Move(DIGEST_A, DIGEST_B).toJson().has("anchor"))
        assertNull(StickerEdit.fromJson(JSONObject().put("kind", "unknown").put("id", DIGEST_A)))
        assertNull(StickerEdit.fromJson(JSONObject().put("kind", "save").put("id", "nope")))
        assertNull(StickerEdit.fromJson(JSONObject().put("kind", "move").put("id", DIGEST_A).put("anchor", DIGEST_A)))
    }

    @Test
    fun acceptedRepliesOnlySettleWhenTheEditIsVisible() {
        val order = listOf(DIGEST_A, DIGEST_B, DIGEST_C)
        assertTrue(StickerEdit.Save(DIGEST_A).verified(result(saved = order)))
        assertFalse(StickerEdit.Save(DIGEST_A).verified(result(saved = listOf(DIGEST_B))))
        assertFalse(StickerEdit.Save(DIGEST_A).verified(result(packs = emptyList())))

        assertTrue(StickerEdit.Remove(DIGEST_A).verified(result(saved = listOf(DIGEST_B))))
        assertFalse(StickerEdit.Remove(DIGEST_A).verified(result(saved = order)))
        assertFalse(StickerEdit.Remove(DIGEST_A).verified(result(saved = null)))

        assertTrue(StickerEdit.Move(DIGEST_C, null).verified(result(saved = listOf(DIGEST_C, DIGEST_A))))
        assertFalse(StickerEdit.Move(DIGEST_C, null).verified(result(saved = order)))
        assertTrue(StickerEdit.Move(DIGEST_C, DIGEST_B).verified(result(saved = listOf(DIGEST_A, DIGEST_B, DIGEST_C))))
        assertFalse(StickerEdit.Move(DIGEST_C, DIGEST_B).verified(result(saved = listOf(DIGEST_B, DIGEST_A, DIGEST_C))))
        assertFalse(StickerEdit.Move(DIGEST_C, DIGEST_A).verified(result(saved = listOf(DIGEST_A, DIGEST_B))))
        assertFalse(StickerEdit.Move(DIGEST_C, DIGEST_A).verified(result(saved = listOf(DIGEST_A, DIGEST_B, DIGEST_C).reversed())))

        assertTrue(StickerEdit.Pack(PACK, added = true).verified(result(packs = listOf(packRow(PACK)), addedFeed = true, complete = true)))
        assertFalse(StickerEdit.Pack(PACK, added = true).verified(result(packs = listOf(packRow(PACK)), addedFeed = false, complete = true)))
        assertFalse(StickerEdit.Pack(PACK, added = true).verified(result(packs = listOf(packRow(PACK)), addedFeed = true, complete = false)))
        assertFalse(StickerEdit.Pack(PACK, added = true).verified(result(packs = emptyList(), addedFeed = true, complete = true)))
        assertTrue(StickerEdit.Pack(PACK, added = false).verified(result(packs = emptyList(), addedFeed = true, complete = true)))
        assertFalse(StickerEdit.Pack(PACK, added = false).verified(result(packs = listOf(packRow(PACK)), addedFeed = true, complete = true)))
        assertFalse(StickerEdit.Pack(PACK, added = true).verified(result(packs = listOf(packRow(PACK)))))
    }

    @Test
    fun operationsAreFreshLowercaseUuids() {
        val first = StickerLibrary.newOperation()
        val second = StickerLibrary.newOperation()
        assertNotNull(first)
        assertTrue(StickerLibrary.validOperation(first))
        assertTrue(StickerLibrary.validOperation(second))
        assertFalse(first == second)
        assertFalse(first == OTHER_OPERATION)
    }
}
