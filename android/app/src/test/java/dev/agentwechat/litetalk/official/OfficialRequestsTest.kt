package dev.agentwechat.litetalk.official

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 请求构造的形状测试：action / feature / params 的键与类型必须与 Rust 变体完全一致。 */
class OfficialRequestsTest {
    @Test
    fun profileRequestCarriesUsernameAndPageSize() {
        val request = OfficialRequests.profile("gh_abc", pageSize = 5)
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("biz_profile_v2", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(setOf("action", "feature", "params"), keysOf(request))
        assertEquals(setOf("biz_username", "page_size"), keysOf(params))
        assertEquals("gh_abc", params.getString("biz_username"))
        assertEquals(5, params.getInt("page_size"))
    }

    @Test
    fun profileRequestDefaultsToTenPerPage() {
        assertEquals(10, OfficialRequests.profile("gh_abc").getJSONObject("params").getInt("page_size"))
    }

    @Test
    fun profileRequestOmitsBlankOffset() {
        assertFalse(OfficialRequests.profile("gh_abc", null).getJSONObject("params").has("offset_base64"))
        assertFalse(OfficialRequests.profile("gh_abc", "   ").getJSONObject("params").has("offset_base64"))
    }

    @Test
    fun profileRequestIncludesOffset() {
        val params = OfficialRequests.profile("gh_abc", "b2Zmc2V0").getJSONObject("params")
        assertEquals("b2Zmc2V0", params.getString("offset_base64"))
    }

    @Test
    fun profileRequestRejectsBlankUsernameAndNonPositivePageSize() {
        assertRejected { OfficialRequests.profile(" ") }
        assertRejected { OfficialRequests.profile("gh_abc", pageSize = 0) }
    }

    @Test
    fun searchRequestShape() {
        val request = OfficialRequests.search("测试号", 20)
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("biz_search", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(setOf("query", "offset"), keysOf(params))
        assertEquals("测试号", params.getString("query"))
        assertEquals(20, params.getInt("offset"))
        assertEquals(0, OfficialRequests.search("abc").getJSONObject("params").getInt("offset"))
    }

    @Test
    fun searchRequestRejectsBlankQueryAndNegativeOffset() {
        assertRejected { OfficialRequests.search("") }
        assertRejected { OfficialRequests.search("abc", -1) }
    }

    @Test
    fun globalSearchRequestDefaults() {
        val request = OfficialRequests.globalSearch("abc")
        assertEquals("global_web_search", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(setOf("query", "category", "offset"), keysOf(params))
        assertEquals("abc", params.getString("query"))
        assertEquals("suggest", params.getString("category"))
        assertEquals(0, params.getInt("offset"))
    }

    @Test
    fun globalSearchRequestIncludesCursorAndFilter() {
        val params = OfficialRequests.globalSearch(
            query = "abc",
            category = OfficialSearchCategories.MOMENTS,
            offset = 30,
            cursor = "cursor-1",
            filter = "filter-1",
        ).getJSONObject("params")
        assertEquals(setOf("query", "category", "offset", "cursor", "filter"), keysOf(params))
        assertEquals("moments", params.getString("category"))
        assertEquals(30, params.getInt("offset"))
        assertEquals("cursor-1", params.getString("cursor"))
        assertEquals("filter-1", params.getString("filter"))
    }

    @Test
    fun globalSearchRequestOmitsBlankCursorAndFilter() {
        val params = OfficialRequests.globalSearch("abc", cursor = " ", filter = "").getJSONObject("params")
        assertFalse(params.has("cursor"))
        assertFalse(params.has("filter"))
        assertRejected { OfficialRequests.globalSearch("abc", category = " ") }
        assertRejected { OfficialRequests.globalSearch("abc", offset = -1) }
    }

    @Test
    fun globalSearchCategoryHelpers() {
        assertEquals("suggest", OfficialSearchCategories.suggest("all"))
        assertEquals("suggest", OfficialSearchCategories.suggest(""))
        assertEquals("suggest:moments", OfficialSearchCategories.suggest("moments"))
        assertEquals("guide", OfficialSearchCategories.GUIDE)
        assertTrue(OfficialSearchCategories.VERTICALS.containsAll(listOf("all", "officialAccounts", "serviceAccounts", "wxIndex")))
        assertEquals(18, OfficialSearchCategories.VERTICALS.size)
    }

    @Test
    fun followRequestShape() {
        val follow = OfficialRequests.follow("gh_abc", true)
        assertEquals("biz_follow", follow.getString("feature"))
        assertEquals(setOf("biz_username", "follow"), keysOf(follow.getJSONObject("params")))
        assertTrue(follow.getJSONObject("params").getBoolean("follow"))
        assertFalse(OfficialRequests.follow("gh_abc", false).getJSONObject("params").getBoolean("follow"))
        assertRejected { OfficialRequests.follow("", true) }
    }

    @Test
    fun listenArticleRequestShape() {
        val request = OfficialRequests.listenArticle("https://mp.weixin.qq.com/s/abc")
        assertEquals("biz_listen_article", request.getString("feature"))
        assertEquals(setOf("url"), keysOf(request.getJSONObject("params")))
        assertEquals("https://mp.weixin.qq.com/s/abc", request.getJSONObject("params").getString("url"))
        assertRejected { OfficialRequests.listenArticle(" ") }
    }

    @Test
    fun directoryRequestShape() {
        val request = OfficialRequests.directory(12, 3)
        assertEquals("directory", request.getString("action"))
        assertEquals(setOf("action", "contacts", "rooms"), keysOf(request))
        assertEquals(12, request.getInt("contacts"))
        assertEquals(3, request.getInt("rooms"))
        assertRejected { OfficialRequests.directory(-1, 0) }
    }

    @Test
    fun directoryNamesRequestShape() {
        val request = OfficialRequests.directoryNames(listOf("gh_a", "gh_b"))
        assertEquals("directory_names", request.getString("action"))
        assertEquals(setOf("action", "peers"), keysOf(request))
        val peers = request.getJSONArray("peers")
        assertEquals(2, peers.length())
        assertEquals("gh_a", peers.getString(0))
        assertEquals("gh_b", peers.getString(1))
    }

    @Test
    fun directoryNamesRequestRejectsInvalidBatches() {
        assertRejected { OfficialRequests.directoryNames(emptyList()) }
        assertRejected { OfficialRequests.directoryNames(listOf("gh_a", "gh_b", "gh_c")) }
        assertRejected { OfficialRequests.directoryNames(listOf("gh_a", "gh_a")) }
        assertRejected { OfficialRequests.directoryNames(listOf(" ")) }
    }

    @Test
    fun nameBatchesChunkByTwoAndDedupe() {
        assertEquals(
            listOf(listOf("gh_a", "gh_b"), listOf("gh_c", "gh_d")),
            OfficialRequests.nameBatches(listOf("gh_a", "gh_b", "gh_a", "gh_c", " ", "gh_d")),
        )
        assertEquals(emptyList<List<String>>(), OfficialRequests.nameBatches(emptyList()))
    }

    @Test
    fun noRequestInjectsGenerationOrAccount() {
        val requests = listOf(
            OfficialRequests.profile("gh_abc", "b2Zmc2V0"),
            OfficialRequests.search("abc", 10),
            OfficialRequests.globalSearch("abc", cursor = "c"),
            OfficialRequests.follow("gh_abc", true),
            OfficialRequests.listenArticle("https://example.com/a"),
            OfficialRequests.directory(0, 0),
            OfficialRequests.directoryNames(listOf("gh_abc")),
        )
        for (request in requests) {
            assertFalse(request.has("generation"))
            assertFalse(request.has("account"))
            val params = request.optJSONObject("params")
            if (params != null) {
                assertFalse(params.has("generation"))
                assertFalse(params.has("account"))
            }
        }
    }

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // 预期：参数不合法时拒绝构造请求。
        }
    }

    /** 收集 JSON 对象的全部键（不依赖 keySet，单测与各版本 org.json 兼容）。 */
    private fun keysOf(json: JSONObject): Set<String> {
        val keys = LinkedHashSet<String>()
        val iterator = json.keys()
        while (iterator.hasNext()) keys.add(iterator.next())
        return keys
    }
}
