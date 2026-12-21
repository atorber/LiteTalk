package dev.agentwechat.litetalk.emojistore

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** emoji_store_action / prepare_emoji_sticker 请求形状：字段必须与 Rust 变体一致，且不能多键。 */
class EmojiStoreRequestsTest {
    private fun keysOf(json: JSONObject): Set<String> = json.keys().asSequence().toSet()

    @Test
    fun storeListEnvelopeAndParams() {
        val request = EmojiStoreRequests.storeList()
        assertEquals(setOf("action", "feature", "params"), keysOf(request))
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("emoji_store_action", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(setOf("op", "req_type"), keysOf(params))
        assertEquals("list", params.getString("op"))
        assertEquals(5, params.getInt("req_type"))
        assertFalse(request.has("generation"))
        assertFalse(request.has("account"))
    }

    @Test
    fun storeListCursorIsOptionalAndBlankOmitted() {
        assertEquals(
            "cursor-1",
            EmojiStoreRequests.storeList("cursor-1").getJSONObject("params").getString("cursor_base64"),
        )
        assertFalse(EmojiStoreRequests.storeList("").getJSONObject("params").has("cursor_base64"))
        assertFalse(EmojiStoreRequests.storeList(null).getJSONObject("params").has("cursor_base64"))
    }

    @Test
    fun storeDetailParamsOnlyOpAndProductId() {
        val request = EmojiStoreRequests.storeDetail("pack-1")
        assertEquals("emoji_store_action", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(setOf("op", "product_id"), keysOf(params))
        assertEquals("detail", params.getString("op"))
        assertEquals("pack-1", params.getString("product_id"))
    }

    @Test
    fun storeDetailRejectsBlankProductId() {
        assertRejected { EmojiStoreRequests.storeDetail("") }
        assertRejected { EmojiStoreRequests.storeDetail("   ") }
    }

    @Test
    fun recommendMinimalRequestTrimsQuery() {
        val request = EmojiStoreRequests.recommend("  开心  ")
        assertEquals("emoji_store_action", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(setOf("op", "query"), keysOf(params))
        assertEquals("recommend", params.getString("op"))
        assertEquals("开心", params.getString("query"))
    }

    @Test
    fun recommendIncludesOptionalFieldsOnlyWhenPresent() {
        val full = EmojiStoreRequests.recommend(
            query = "hi",
            chatId = "chat-1",
            cursorBase64 = "cur",
            sessionId = "sid",
        ).getJSONObject("params")
        assertEquals(setOf("op", "query", "chat_id", "cursor_base64", "session_id"), keysOf(full))
        assertEquals("chat-1", full.getString("chat_id"))
        assertEquals("cur", full.getString("cursor_base64"))
        assertEquals("sid", full.getString("session_id"))

        val minimal = EmojiStoreRequests.recommend("hi", "", "", "").getJSONObject("params")
        assertEquals(setOf("op", "query"), keysOf(minimal))
    }

    @Test
    fun recommendRejectsBlankQuery() {
        assertRejected { EmojiStoreRequests.recommend(" ") }
        assertRejected { EmojiStoreRequests.recommend("\n\t") }
    }

    @Test
    fun prepareStickerSendsMd5AndEveryProvidedField() {
        val item = EmojiStoreItem(
            md5 = "0123456789abcdef0123456789abcdef",
            url = "https://u",
            thumbUrl = "https://t",
            encryptUrl = "https://e",
            aesKey = "key",
            externUrl = "https://x",
            productId = "pack",
            meaning = "笑",
        )
        val request = EmojiStoreRequests.prepareSticker(item)
        assertEquals("prepare_emoji_sticker", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(
            setOf("md5", "url", "encrypt_url", "aes_key", "thumb_url", "extern_url"),
            keysOf(params),
        )
        assertEquals(item.md5, params.getString("md5"))
        assertEquals("https://u", params.getString("url"))
        assertEquals("https://e", params.getString("encrypt_url"))
        assertEquals("key", params.getString("aes_key"))
        assertEquals("https://t", params.getString("thumb_url"))
        assertEquals("https://x", params.getString("extern_url"))
        assertFalse(params.has("product_id"))
        assertFalse(params.has("meaning"))
    }

    @Test
    fun prepareStickerOmitsNullOptionals() {
        val params = EmojiStoreRequests.prepareSticker(EmojiStoreItem(md5 = "abc")).getJSONObject("params")
        assertEquals(setOf("md5"), keysOf(params))
        assertTrue(params.getString("md5") == "abc")
    }

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}