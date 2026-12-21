package dev.agentwechat.litetalk.wallet

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 回执解析：mobileFeature 信封、error 信封、字段映射与缺省容忍。 */
class WalletResponsesTest {
    private fun feature(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    private fun error(message: String): JSONObject =
        JSONObject().put("kind", "error").put("error", message)

    private fun <T> WalletResult<T>.ok(): T = (this as WalletResult.Ok<T>).value
    private fun WalletResult<*>.error(): String = (this as WalletResult.Error).message

    @Test
    fun payloadUnwrapsMobileFeatureObject() {
        val value = WalletResponses.payload(feature(JSONObject().put("ok", true))).ok()
        assertTrue(value.getBoolean("ok"))
    }

    @Test
    fun payloadReadsErrorText() {
        assertEquals("boom", WalletResponses.payload(error("boom")).error())
    }

    @Test
    fun payloadFallsBackForBlankError() {
        assertEquals("malformed_reply", WalletResponses.payload(error("  ")).error())
    }

    @Test
    fun payloadRejectsUnknownKind() {
        assertEquals("unexpected_kind", WalletResponses.payload(JSONObject().put("kind", "hello")).error())
    }

    @Test
    fun payloadRejectsMissingMobileFeatureObject() {
        assertEquals("malformed_reply", WalletResponses.payload(JSONObject().put("kind", "mobileFeature")).error())
    }

    @Test
    fun werunRankParsesEntriesAndMeta() {
        val payload = JSONObject()
            .put(
                "werunRank",
                JSONArray()
                    .put(JSONObject().put("username", "alice").put("nickname", "Alice").put("steps", 12345).put("rank", 1).put("likeCount", 3).put("likedByMe", true))
                    .put(JSONObject().put("username", "bob").put("nickname", "").put("steps", 500).put("rank", 2).put("likeCount", 0).put("likedByMe", false)),
            )
            .put(
                "werunMeta",
                JSONObject()
                    .put("rankId", "r1")
                    .put("championCoverUrl", "https://c")
                    .put("championMotto", "go")
                    .put("donationUrl", "https://d")
                    .put("myCoverUrl", "https://m"),
            )
        val board = WalletResponses.werunRank(feature(payload)).ok()
        assertEquals(2, board.entries.size)
        assertEquals("alice", board.entries[0].username)
        assertEquals("Alice", board.entries[0].displayName)
        assertEquals(12345, board.entries[0].steps)
        assertEquals(1, board.entries[0].rank)
        assertEquals(3, board.entries[0].likeCount)
        assertTrue(board.entries[0].likedByMe)
        assertEquals("bob", board.entries[1].displayName)
        assertEquals("r1", board.meta?.rankId)
        assertEquals("https://c", board.meta?.championCoverUrl)
        assertEquals("go", board.meta?.championMotto)
        assertEquals("https://d", board.meta?.donationUrl)
        assertEquals("https://m", board.meta?.myCoverUrl)
    }

    @Test
    fun werunRankToleratesMissingMetaAndNullFields() {
        val payload = JSONObject().put("werunRank", JSONArray())
        val board = WalletResponses.werunRank(feature(payload)).ok()
        assertTrue(board.entries.isEmpty())
        assertNull(board.meta)
        val withNulls = JSONObject()
            .put("werunRank", JSONArray())
            .put("werunMeta", JSONObject().put("rankId", JSONObject.NULL).put("championMotto", JSONObject.NULL))
        val meta = WalletResponses.werunRank(feature(withNulls)).ok().meta
        assertNull(meta?.rankId)
        assertNull(meta?.championMotto)
        assertEquals("", meta?.safeRankId)
    }

    @Test
    fun werunRankWithoutArrayIsEmptyBoard() {
        val board = WalletResponses.werunRank(feature(JSONObject())).ok()
        assertTrue(board.entries.isEmpty())
    }

    @Test
    fun werunProfileParsesNestedLists() {
        val p = JSONObject()
            .put("username", "alice")
            .put("coverUrl", "https://cover")
            .put("motto", "hello")
            .put("todaySteps", 8000)
            .put("rank", 5)
            .put("likeCount", 7)
            .put("isLiked", true)
            .put("isLikedCover", true)
            .put("isFollower", true)
            .put("donationUrl", "https://donate")
            .put("buttons", JSONArray().put(JSONObject().put("title", "去捐步").put("url", "https://x").put("iconUrl", "https://i")))
            .put("follows", JSONArray().put("bob").put("carol"))
            .put("recentSteps", JSONArray().put(JSONObject().put("timestamp", 1000L).put("steps", 300)))
            .put("likeList", JSONArray().put(JSONObject().put("username", "bob").put("timestamp", 2000L)))
        val profile = WalletResponses.werunProfile(feature(JSONObject().put("werunProfile", p))).ok()
        assertEquals("alice", profile.username)
        assertEquals("https://cover", profile.coverUrl)
        assertEquals("hello", profile.motto)
        assertEquals(8000, profile.todaySteps)
        assertEquals(5, profile.rank)
        assertEquals(7, profile.likeCount)
        assertTrue(profile.isLiked)
        assertTrue(profile.isLikedCover)
        assertTrue(profile.isFollower)
        assertEquals("https://donate", profile.donationUrl)
        assertEquals(1, profile.buttons.size)
        assertEquals("去捐步", profile.buttons[0].title)
        assertEquals("https://x", profile.buttons[0].url)
        assertEquals("https://i", profile.buttons[0].iconUrl)
        assertEquals(listOf("bob", "carol"), profile.follows)
        assertEquals(1, profile.recentSteps.size)
        assertEquals(1000L, profile.recentSteps[0].timestamp)
        assertEquals(300, profile.recentSteps[0].steps)
        assertEquals(1, profile.likeList.size)
        assertEquals("bob", profile.likeList[0].username)
        assertEquals(2000L, profile.likeList[0].timestamp)
    }

    @Test
    fun werunProfileToleratesMissingOptionalArrays() {
        val profile = WalletResponses.werunProfile(
            feature(JSONObject().put("werunProfile", JSONObject().put("username", "u"))),
        ).ok()
        assertTrue(profile.buttons.isEmpty())
        assertTrue(profile.follows.isEmpty())
        assertTrue(profile.recentSteps.isEmpty())
        assertTrue(profile.likeList.isEmpty())
        assertNull(profile.coverUrl)
        assertNull(profile.motto)
        assertFalse(profile.isLiked)
    }

    @Test
    fun werunProfileMissingObjectIsMalformed() {
        assertEquals("malformed_reply", WalletResponses.werunProfile(feature(JSONObject())).error())
    }

    @Test
    fun werunLikeRequiresOkTrue() {
        assertTrue(WalletResponses.werunLike(feature(JSONObject().put("ok", true))).ok())
        assertEquals("malformed_reply", WalletResponses.werunLike(feature(JSONObject().put("ok", false))).error())
        assertEquals("malformed_reply", WalletResponses.werunLike(feature(JSONObject())).error())
    }

    @Test
    fun cardPackParsesEntriesAndBrandLine() {
        val payload = JSONObject().put(
            "cardPack",
            JSONArray()
                .put(JSONObject().put("cardId", "c1").put("title", "星巴克").put("subtitle", "满减券").put("brandName", "星巴克").put("cardType", "优惠券"))
                .put(JSONObject().put("cardId", "c2").put("title", "会员卡").put("subtitle", "").put("brandName", "").put("cardType", "会员卡")),
        )
        val cards = WalletResponses.cardPack(feature(payload)).ok()
        assertEquals(2, cards.size)
        assertEquals("c1", cards[0].cardId)
        assertEquals("星巴克", cards[0].title)
        assertEquals("优惠券", cards[0].cardType)
        assertEquals("星巴克 · 满减券", cards[0].brandLine)
        assertEquals("", cards[1].brandLine)
    }

    @Test
    fun cardPackMissingArrayIsEmpty() {
        assertTrue(WalletResponses.cardPack(feature(JSONObject())).ok().isEmpty())
    }

    @Test
    fun werunExtParsesHistoryFollowersAndSteps() {
        val ext = JSONObject()
            .put("ok", true)
            .put("followers", JSONArray().put("bob"))
            .put(
                "history",
                JSONArray().put(
                    JSONObject()
                        .put("timestamp", 1700000000L)
                        .put("steps", 12000)
                        .put("rankDesc", "第 1 名")
                        .put("likeCount", 4)
                        .put("sportGoal", 10000)
                        .put("isLike", true)
                        .put("likeList", JSONArray().put(JSONObject().put("username", "bob").put("timestamp", 1700000100L))),
                ),
            )
            .put("stepItems", JSONArray().put(JSONObject().put("timestamp", 1700000000L).put("step", 12000)))
        val value = WalletResponses.werunExt(feature(JSONObject().put("werunExt", ext).put("ok", true))).ok()
        assertTrue(value.ok)
        assertEquals(listOf("bob"), value.followers)
        assertEquals(1, value.history.size)
        val day = value.history[0]
        assertEquals(1700000000L, day.timestamp)
        assertEquals(12000, day.steps)
        assertEquals("第 1 名", day.rankDesc)
        assertEquals(4, day.likeCount)
        assertEquals(10000, day.sportGoal)
        assertTrue(day.isLike)
        assertEquals("bob", day.likeList[0].username)
        assertEquals(1, value.stepItems.size)
        assertEquals(1700000000L, value.stepItems[0].timestamp)
        assertEquals(12000, value.stepItems[0].step)
    }

    @Test
    fun werunExtMissingObjectIsMalformed() {
        assertEquals("malformed_reply", WalletResponses.werunExt(feature(JSONObject())).error())
    }

    @Test
    fun featureErrorsPropagateThroughParsers() {
        assertEquals("fail", WalletResponses.werunRank(error("fail")).error())
        assertEquals("fail", WalletResponses.cardPack(error("fail")).error())
        assertEquals("unexpected_kind", WalletResponses.werunExt(JSONObject()).error())
    }

    @Test
    fun jsonHelpersIgnoreNullsAndBadItems() {
        val o = JSONObject().put("a", JSONObject.NULL).put("b", "x")
        assertNull(o.optStringOrNull("a"))
        assertNull(o.optStringOrNull("missing"))
        assertEquals("x", o.optStringOrNull("b"))
        val arr = JSONArray().put("a").put(JSONObject.NULL).put(3).put(JSONObject().put("k", 1))
        assertEquals(1, arr.objects().size)
        assertEquals(listOf("a"), arr.strings())
        assertTrue((null as JSONArray?).objects().isEmpty())
        assertTrue((null as JSONArray?).strings().isEmpty())
    }
}
