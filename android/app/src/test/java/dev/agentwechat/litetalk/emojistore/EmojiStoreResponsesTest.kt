package dev.agentwechat.litetalk.emojistore

import dev.agentwechat.litetalk.i18n.tr
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiStoreResponsesTest {
    private fun mobile(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    @Test
    fun envelopeUnwrapsMobileFeature() {
        val payload = JSONObject().put("a", 1)
        val outcome = EmojiStoreResponses.envelope(mobile(payload))
        assertTrue(outcome is EmojiStoreOutcome.Success)
        assertEquals(1, (outcome as EmojiStoreOutcome.Success).value.getInt("a"))
    }

    @Test
    fun envelopeMapsErrorKinds() {
        assertEquals(
            EmojiStoreOutcome.Failure("invalid_page"),
            EmojiStoreResponses.envelope(JSONObject().put("kind", "error").put("error", "invalid_page")),
        )
        assertEquals(
            EmojiStoreOutcome.Failure(EMOJI_STORE_CODE_UNKNOWN),
            EmojiStoreResponses.envelope(JSONObject().put("kind", "error")),
        )
        assertEquals(
            EmojiStoreOutcome.Failure(EMOJI_STORE_CODE_UNEXPECTED_KIND),
            EmojiStoreResponses.envelope(JSONObject().put("kind", "somethingElse")),
        )
        assertEquals(EmojiStoreOutcome.Failure(EMOJI_STORE_CODE_MALFORMED), EmojiStoreResponses.envelope(null))
        assertEquals(
            EmojiStoreOutcome.Failure(EMOJI_STORE_CODE_MALFORMED),
            EmojiStoreResponses.envelope(JSONObject().put("kind", "mobileFeature")),
        )
    }

    @Test
    fun emojiStoreParsesPacksItemsAndPaging() {
        val store = JSONObject()
            .put(
                "packs",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("productId", "p1")
                        .put("packName", "开心集")
                        .put("packDesc", "desc")
                        .put("iconUrl", "https://icon")
                        .put("coverUrl", "https://cover")
                        .put("price", "免费"),
                ),
            )
            .put(
                "items",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("md5", "m1")
                        .put("url", "https://u")
                        .put("thumbUrl", "https://t")
                        .put("encryptUrl", "https://e")
                        .put("aesKey", "k")
                        .put("externUrl", "https://x")
                        .put("productId", "p1")
                        .put("meaning", "笑"),
                ),
            )
            .put("detailPack", JSONObject().put("productId", "p1").put("packName", "Detail"))
            .put("hasMore", true)
            .put("nextCursorBase64", "next")
            .put("sessionId", "s1")
        val outcome = EmojiStoreResponses.emojiStore(mobile(JSONObject().put("emojiStore", store)))
        assertTrue(outcome is EmojiStoreOutcome.Success)
        val reply = (outcome as EmojiStoreOutcome.Success).value
        assertEquals(1, reply.packs.size)
        assertEquals("p1", reply.packs[0].productId)
        assertEquals("开心集", reply.packs[0].packName)
        assertEquals("https://cover", reply.packs[0].coverUrl)
        assertEquals("免费", reply.packs[0].price)
        assertEquals(1, reply.items.size)
        assertEquals("m1", reply.items[0].md5)
        assertEquals("笑", reply.items[0].meaning)
        assertEquals("https://t", reply.items[0].previewUrl)
        assertEquals("k", reply.items[0].aesKey)
        assertEquals("Detail", reply.detailPack?.packName)
        assertTrue(reply.hasMore)
        assertEquals("next", reply.nextCursorBase64)
        assertEquals("s1", reply.sessionId)
    }

    @Test
    fun emojiStoreSkipsMalformedEntriesWithoutFailingWholeReply() {
        val store = JSONObject()
            .put("packs", org.json.JSONArray().put(JSONObject().put("packName", "no id")))
            .put("items", org.json.JSONArray().put(JSONObject().put("meaning", "no md5")))
        val outcome = EmojiStoreResponses.emojiStore(mobile(JSONObject().put("emojiStore", store)))
        assertTrue(outcome is EmojiStoreOutcome.Success)
        val reply = (outcome as EmojiStoreOutcome.Success).value
        assertTrue(reply.packs.isEmpty())
        assertTrue(reply.items.isEmpty())
        assertFalse(reply.hasMore)
        assertNull(reply.nextCursorBase64)
        assertNull(reply.sessionId)
    }

    @Test
    fun emojiStoreRequiresEmojiStoreObject() {
        val outcome = EmojiStoreResponses.emojiStore(mobile(JSONObject()))
        assertEquals(EmojiStoreOutcome.Failure(EMOJI_STORE_CODE_MALFORMED), outcome)
    }

    @Test
    fun preparedStickerRequiresNonEmptyLocalPath() {
        val ok = mobile(JSONObject().put("preparedEmoji", JSONObject().put("localPath", "/tmp/x.sticker")))
        assertEquals(EmojiStoreOutcome.Success("/tmp/x.sticker"), EmojiStoreResponses.preparedSticker(ok))
        assertEquals(
            EmojiStoreOutcome.Failure(EMOJI_STORE_CODE_MALFORMED),
            EmojiStoreResponses.preparedSticker(mobile(JSONObject().put("preparedEmoji", JSONObject().put("localPath", "")))),
        )
        assertEquals(
            EmojiStoreOutcome.Failure(EMOJI_STORE_CODE_MALFORMED),
            EmojiStoreResponses.preparedSticker(mobile(JSONObject())),
        )
    }

    @Test
    fun errorMessageMappingMatchesFriendlyContract() {
        assertNull(emojiStoreErrorMessage(null))
        assertNull(emojiStoreErrorMessage(""))
        assertEquals(tr("功能暂不可用，请更新后重试"), emojiStoreErrorMessage("invalid_page"))
        assertEquals(tr("登录状态已失效，请重新连接微信账号"), emojiStoreErrorMessage("approval_required"))
        assertEquals(tr("登录状态已失效，请重新连接微信账号"), emojiStoreErrorMessage("session_rejected"))
        assertEquals(
            tr("提交的数据格式被微信拒绝，请检查填写内容后重试"),
            emojiStoreErrorMessage("Native envelope returned -2"),
        )
        assertEquals(
            tr("提交的数据格式被微信拒绝，请检查填写内容后重试"),
            emojiStoreErrorMessage("something (ret=-2)"),
        )
        assertEquals(tr("微信服务拒绝了该请求：{0}", "boom (ret=9)"), emojiStoreErrorMessage("boom (ret=9)"))
        assertEquals("weird error", emojiStoreErrorMessage("weird error"))
    }

    @Test
    fun itemIdentityAndPreviewFallbacks() {
        val noMd5 = EmojiStoreItem(url = "https://u", meaning = "x")
        assertEquals("https://u", noMd5.id)
        assertEquals("x", noMd5.displayMeaning)
        assertEquals("https://u", noMd5.previewUrl)
        val both = EmojiStoreItem(md5 = "m", url = "https://u", thumbUrl = "https://t", meaning = "")
        assertEquals("m", both.id)
        assertEquals("m", both.displayMeaning)
        assertEquals("https://t", both.previewUrl)
    }
}