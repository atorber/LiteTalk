package dev.agentwechat.litetalk.emojistore

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EmojiStoreFlowsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun mobile(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    private fun store(payload: JSONObject): JSONObject = mobile(JSONObject().put("emojiStore", payload))

    private fun errorReply(code: String): JSONObject =
        JSONObject().put("kind", "error").put("error", code)

    private fun prepared(path: String): JSONObject =
        mobile(JSONObject().put("preparedEmoji", JSONObject().put("localPath", path)))

    private fun packJson(id: String, name: String): JSONObject =
        JSONObject().put("productId", id).put("packName", name).put("packDesc", "d-$id")

    private fun itemJson(md5: String, meaning: String = md5): JSONObject =
        JSONObject().put("md5", md5).put("meaning", meaning).put("url", "https://img/$md5")

    @Test
    fun loadEmojiStoreFirstPageShapeAndState() = runBlocking {
        val calls = mutableListOf<JSONObject>()
        val call: suspend (JSONObject) -> JSONObject = { req ->
            calls += req
            store(
                JSONObject()
                    .put("packs", JSONArray().put(packJson("p1", "开心集")))
                    .put("hasMore", true)
                    .put("nextCursorBase64", "next-cursor"),
            )
        }
        val out = loadEmojiStore(call, EmojiStoreListState(), reset = true)
        assertEquals(1, calls.size)
        val params = calls[0].getJSONObject("params")
        assertEquals("list", params.getString("op"))
        assertEquals(5, params.getInt("req_type"))
        assertFalse(params.has("cursor_base64"))
        assertEquals(listOf("p1"), out.packs.map { it.productId })
        assertEquals("next-cursor", out.cursor)
        assertTrue(out.hasMore)
        assertFalse(out.loading)
        assertNull(out.error)
    }

    @Test
    fun loadEmojiStoreSecondPageSendsCursorAndAppends() = runBlocking {
        val calls = mutableListOf<JSONObject>()
        val call: suspend (JSONObject) -> JSONObject = { req ->
            calls += req
            if (calls.size == 1) {
                store(
                    JSONObject()
                        .put("packs", JSONArray().put(packJson("p1", "one")))
                        .put("hasMore", true)
                        .put("nextCursorBase64", "c1"),
                )
            } else {
                store(
                    JSONObject()
                        .put("packs", JSONArray().put(packJson("p1", "again")).put(packJson("p2", "two")))
                        .put("hasMore", false),
                )
            }
        }
        val first = loadEmojiStore(call, EmojiStoreListState(), reset = true)
        val second = loadEmojiStore(call, first, reset = false)
        assertEquals("c1", calls[1].getJSONObject("params").getString("cursor_base64"))
        assertEquals(listOf("p1", "p2"), second.packs.map { it.productId })
        assertEquals("one", second.packs.first().packName)
        assertFalse(second.hasMore)
        assertNull(second.cursor)
        // 没有可加载游标时直接返回，不再发请求。
        val unchanged = loadEmojiStore(call, second, reset = false)
        assertEquals(2, calls.size)
        assertTrue(unchanged === second)
    }

    @Test
    fun loadEmojiStoreFailureMapsFriendlyError() = runBlocking {
        val call: suspend (JSONObject) -> JSONObject = { errorReply("invalid_page") }
        val out = loadEmojiStore(call, EmojiStoreListState(), reset = true)
        assertFalse(out.loading)
        assertNotNull(out.error)
        assertTrue(out.error != "invalid_page")
    }

    @Test
    fun loadEmojiStoreExceptionBecomesError() = runBlocking {
        val call: suspend (JSONObject) -> JSONObject = { throw RuntimeException("network boom") }
        val out = loadEmojiStore(call, EmojiStoreListState(), reset = true)
        assertEquals("network boom", out.error)
        assertFalse(out.loading)
    }

    @Test
    fun searchEmojiStoreResetAndMoreUseCursorAndSession() = runBlocking {
        val calls = mutableListOf<JSONObject>()
        val call: suspend (JSONObject) -> JSONObject = { req ->
            calls += req
            if (calls.size == 1) {
                store(
                    JSONObject()
                        .put("items", JSONArray().put(itemJson("m1", "笑")).put(itemJson("m2", "哭")))
                        .put("hasMore", true)
                        .put("nextCursorBase64", "c1")
                        .put("sessionId", "s1"),
                )
            } else {
                store(
                    JSONObject()
                        .put("items", JSONArray().put(itemJson("m2", "哭")).put(itemJson("m3", "赞")))
                        .put("hasMore", false)
                        .put("sessionId", "s2"),
                )
            }
        }
        val first = searchEmojiStore(call, EmojiRecommendState(), query = "  开心 ", chatId = "chat-1", reset = true)
        val firstParams = calls[0].getJSONObject("params")
        assertEquals("recommend", firstParams.getString("op"))
        assertEquals("开心", firstParams.getString("query"))
        assertEquals("chat-1", firstParams.getString("chat_id"))
        assertFalse(firstParams.has("cursor_base64"))
        assertFalse(firstParams.has("session_id"))
        assertEquals(listOf("m1", "m2"), first.items.map { it.id })
        assertEquals("s1", first.sessionId)
        val second = searchEmojiStore(call, first, query = "  开心 ", chatId = "chat-1", reset = false)
        val moreParams = calls[1].getJSONObject("params")
        assertEquals("c1", moreParams.getString("cursor_base64"))
        assertEquals("s1", moreParams.getString("session_id"))
        assertEquals("chat-1", moreParams.getString("chat_id"))
        assertEquals(listOf("m1", "m2", "m3"), second.items.map { it.id })
        assertEquals("s2", second.sessionId)
        assertFalse(second.hasMore)
    }

    @Test
    fun searchEmptyQueryAndNoMoreDoNotCall() = runBlocking {
        var called = 0
        val call: suspend (JSONObject) -> JSONObject = { called++; errorReply("x") }
        val unchanged = searchEmojiStore(call, EmojiRecommendState(), query = "  ", reset = true)
        assertEquals(0, unchanged.items.size)
        assertFalse(unchanged.loading)
        assertEquals(0, called)
        val exhausted = EmojiRecommendState(items = listOf(EmojiStoreItem(md5 = "a")), hasMore = false)
        val same = searchEmojiStore(call, exhausted, query = "x", reset = false)
        assertTrue(same === exhausted)
        assertEquals(0, called)
    }

    @Test
    fun searchEmptyReplySetsNotFoundAndFailureClearsOnReset() = runBlocking {
        val call: suspend (JSONObject) -> JSONObject = { store(JSONObject().put("items", JSONArray())) }
        val out = searchEmojiStore(call, EmojiRecommendState(), query = "zzz", reset = true)
        assertTrue(out.items.isEmpty())
        assertNotNull(out.error)
        val failCall: suspend (JSONObject) -> JSONObject = { errorReply("invalid_page") }
        val failed = searchEmojiStore(failCall, EmojiRecommendState(items = listOf(EmojiStoreItem(md5 = "a"))), query = "x", reset = true)
        assertTrue(failed.items.isEmpty())
        assertNotNull(failed.error)
        assertFalse(failed.loading)
    }

    @Test
    fun loadDetailSuccessAndFailure() = runBlocking {
        val calls = mutableListOf<JSONObject>()
        val call: suspend (JSONObject) -> JSONObject = { req ->
            calls += req
            store(
                JSONObject()
                    .put("detailPack", packJson("p1", "详情名"))
                    .put("items", JSONArray().put(itemJson("m1")).put(itemJson("m2"))),
            )
        }
        val out = loadEmojiStoreDetail(call, EmojiStorePack("p1", "列表名"), EmojiStoreDetailState(installed = true))
        assertEquals("detail", calls[0].getJSONObject("params").getString("op"))
        assertEquals("p1", calls[0].getJSONObject("params").getString("product_id"))
        assertFalse(out.loading)
        assertTrue(out.installed)
        assertEquals("详情名", out.detail?.packName)
        assertEquals(2, out.items.size)
        val failCall: suspend (JSONObject) -> JSONObject = { errorReply("invalid_page") }
        val failed = loadEmojiStoreDetail(failCall, EmojiStorePack("p1"), EmojiStoreDetailState(loading = true))
        assertFalse(failed.loading)
        assertTrue(failed.items.isEmpty())
        assertNull(failed.detail)
    }

    @Test
    fun installPackPreparesEveryItemSavesAndReportsProgress() = runBlocking {
        val calls = mutableListOf<JSONObject>()
        val call: suspend (JSONObject) -> JSONObject = { req ->
            calls += req
            if (req.getString("feature") == "prepare_emoji_sticker") {
                when (req.getJSONObject("params").getString("md5")) {
                    "aaa" -> prepared("/x/a")
                    else -> errorReply("invalid_page")
                }
            } else {
                errorReply("unexpected")
            }
        }
        val library = EmojiStoreLibrary(temp.root, "alice")
        val pack = EmojiStorePack("p1", "ListName", "ListDesc")
        val detail = EmojiStorePack("p1", "DetailName", "DetailDesc")
        val items = listOf(
            EmojiStoreItem(md5 = "aaa", url = "https://a", meaning = "笑"),
            EmojiStoreItem(md5 = "bbb", meaning = "哭"),
        )
        val progress = mutableListOf<Pair<Int, Int>>()
        val result = installEmojiStorePack(
            call = call,
            library = library,
            pack = pack,
            items = items,
            detail = detail,
            onProgress = { d, t -> progress += d to t },
            readBytes = { path -> if (path == "/x/a") "bytes-a".toByteArray() else null },
        )
        assertEquals(2, calls.size)
        assertTrue(calls.all { it.getString("feature") == "prepare_emoji_sticker" })
        assertEquals(setOf("md5", "url"), calls[0].getJSONObject("params").keys().asSequence().toSet())
        assertEquals(setOf("md5"), calls[1].getJSONObject("params").keys().asSequence().toSet())
        assertEquals(listOf(1 to 2, 2 to 2), progress)
        assertEquals(1, result.preparedCount)
        assertEquals(1, result.failedCount)
        assertEquals(2, result.downloadedCount)
        assertEquals(2, result.totalCount)
        assertTrue(result.saved)
        assertNotNull(result.notice)
        assertNull(result.error)
        val saved = library.packs().single()
        assertEquals("DetailName", saved.packName)
        assertEquals("DetailDesc", saved.packDesc)
        assertEquals(listOf("aaa"), saved.items.map { it.md5 })
        assertArrayEquals("bytes-a".toByteArray(), library.itemFile(saved, saved.items.single()).readBytes())
    }

    @Test
    fun installPackAllFailedDoesNotSave() = runBlocking {
        var called = 0
        val call: suspend (JSONObject) -> JSONObject = { called++; errorReply("invalid_page") }
        val library = EmojiStoreLibrary(temp.root, "alice")
        val result = installEmojiStorePack(
            call = call,
            library = library,
            pack = EmojiStorePack("p1"),
            items = listOf(EmojiStoreItem(md5 = "a"), EmojiStoreItem(md5 = "b")),
        )
        assertEquals(2, called)
        assertFalse(result.saved)
        assertEquals(0, result.preparedCount)
        assertEquals(2, result.failedCount)
        assertNotNull(result.error)
        assertTrue(library.packs().isEmpty())
    }

    @Test
    fun installPackCountsExceptionAndMissingBytesAsFailures() = runBlocking {
        val call: suspend (JSONObject) -> JSONObject = { req ->
            when (req.getJSONObject("params").getString("md5")) {
                "a" -> prepared("/a")
                "b" -> throw RuntimeException("prepare crashed")
                else -> prepared("/c")
            }
        }
        val library = EmojiStoreLibrary(temp.root, "alice")
        val result = installEmojiStorePack(
            call = call,
            library = library,
            pack = EmojiStorePack("p1"),
            items = listOf(EmojiStoreItem(md5 = "a"), EmojiStoreItem(md5 = "b"), EmojiStoreItem(md5 = "c")),
            readBytes = { path -> if (path == "/a") byteArrayOf(1) else null },
            normalize = { if (it.size == 1) it else null },
        )
        // a succeeds; b throws; c returns a missing file → both counted as failures.
        assertEquals(3, result.downloadedCount)
        assertTrue(result.saved)
        assertEquals(1, result.preparedCount)
        assertEquals(2, result.failedCount)
    }

    @Test
    fun installPackWithNoItemsDoesNothing() = runBlocking {
        var called = 0
        val call: suspend (JSONObject) -> JSONObject = { called++; errorReply("x") }
        val result = installEmojiStorePack(call, EmojiStoreLibrary(temp.root, "alice"), EmojiStorePack("p1"), emptyList())
        assertEquals(0, called)
        assertEquals(0, result.totalCount)
        assertFalse(result.saved)
        assertNull(result.notice)
    }

    @Test
    fun readLocalBytesEnforcesBoundsAndMissingFile() = runBlocking {
        val file = temp.newFile("sticker.sticker")
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2, 3), readEmojiStoreLocalBytes(file.absolutePath))
        assertNull(readEmojiStoreLocalBytes(file.absolutePath, maxBytes = 2))
        assertNull(readEmojiStoreLocalBytes(File(temp.root, "missing").absolutePath))
        val empty = temp.newFile("empty.sticker")
        assertNull(readEmojiStoreLocalBytes(empty.absolutePath))
    }
}