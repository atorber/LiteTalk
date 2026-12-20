package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.moments.MomentsSnapshot
import dev.agentwechat.litetalk.moments.MomentsAuthorPage
import dev.agentwechat.litetalk.moments.MomentsAuthorState
import dev.agentwechat.litetalk.moments.checkMomentsReply
import dev.agentwechat.litetalk.moments.parseMoment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Wire-contract examples from Rust Moments State::view/view_post and moments_detail.
 * No session is opened and no network or mutation request is submitted.
 */
@RunWith(AndroidJUnit4::class)
class MomentsModelTest {
    private val account = "wxid_reader"

    @Test fun feedSuccessUsesNestedAccountAndContainsTheAccumulatedWindow() {
        // moments_feed success has no top-level account, unlike moments_detail.
        val first = feed(post("30"), more = true)
        checkMomentsReply(first, account, "moments_snapshot")
        assertFalse(first.has("account"))
        assertEquals(listOf("30"), MomentsSnapshot.parse(first.getJSONObject("moments"), account).posts.map { it.id })

        // A continuation snapshot repeats existing posts and incorporates refreshed metadata.
        // Treating this as an incremental page would duplicate 30 and retain its stale text.
        val next = feed(post("30").put("content", "已更新的正文"), post("20"), more = false)
        checkMomentsReply(next, account, "moments_snapshot")
        val snapshot = MomentsSnapshot.parse(next.getJSONObject("moments"), account)
        assertEquals(listOf("30", "20"), snapshot.posts.map { it.id })
        assertEquals("已更新的正文", snapshot.posts.first().content)
        assertFalse(snapshot.more)
        assertFalse(snapshot.limited)
    }

    @Test fun emptySnapshotAndLimitedWindowAreDistinctFromUnknownOrMalformedReplies() {
        val empty = MomentsSnapshot.parse(feed(more = false).getJSONObject("moments"), account)
        assertTrue(empty.posts.isEmpty())
        assertFalse(empty.more)
        val limited = feed(post("1"), more = false).getJSONObject("moments").put("limited", true)
        assertTrue(MomentsSnapshot.parse(limited, account).limited)
        rejects { MomentsSnapshot.parse(JSONObject(limited.toString()).also { it.remove("canLoadMore") }, account) }
        rejects { MomentsSnapshot.parse(feed(post("1"), post("1")).getJSONObject("moments"), account) }
    }

    @Test fun accountsAreCheckedAtTheEnvelopeAndNestedSnapshotBoundaries() {
        rejects {
            checkMomentsReply(feed().put("account", "wxid_other"), account, "moments_snapshot")
        }
        rejects {
            MomentsSnapshot.parse(feed().getJSONObject("moments").put("account", "wxid_other"), account)
        }
        val detail = detail(post("9")).put("account", "wxid_other")
        rejects { checkMomentsReply(detail, account, "moments_detail") }
        rejects { checkMomentsReply(feed(), account, "moments_detail") }
    }

    @Test fun unsignedIdsRemainExactBeyondSignedLongAndRejectNoncanonicalValues() {
        for (id in listOf("1", "9223372036854775808", "18446744073709551615")) {
            assertEquals(id, parseMoment(post(id)).id)
        }
        for (id in listOf("0", "01", "+1", "-1", "1.0", "1e3", " 1", "18446744073709551616")) {
            rejects { parseMoment(post(id)) }
        }
        rejects { parseMoment(post("1").put("created_at", -1)) }
        rejects { parseMoment(post("1").put("created_at", 4294967296L)) }
        assertEquals(4294967295L, parseMoment(post("1").put("created_at", 4294967295L)).createdAt)
    }

    @Test fun unknownCountsDifferFromZeroAndOptionalFieldsCanBeOmittedOrNull() {
        val omitted = post("1").also { it.remove("like_count"); it.remove("comment_count"); it.remove("share") }
        val parsed = parseMoment(omitted)
        assertNull(parsed.likeCount)
        assertNull(parsed.commentCount)
        assertEquals("wxid_author", parsed.author)
        assertEquals("", parsed.location)
        assertEquals("", parsed.shareTitle)
        assertFalse(parsed.deleted)
        assertNull(parseMoment(post("1").put("like_count", JSONObject.NULL)).likeCount)
        assertEquals(0L, parseMoment(post("1").put("like_count", 0)).likeCount)
        rejects { parseMoment(post("1").put("comment_count", -1)) }
    }

    @Test fun detailProjectsRealAuthorsRepliesSharesLocationAndPartialInteractionLists() {
        val comment = JSONObject("""{"id":-123,"username":"wxid_commenter","nickname":"小明","content":"回复正文","created_at":1700000001,"reply_username":"wxid_author","reply_comment_id":7,"images":[{"index":0}],"emojis":[{"index":0,"desc":"微笑"}]}""")
        val wire = post("18446744073709551615")
            .put("nickname", "作者")
            .put("location", JSONObject("""{"city":"上海","poi_name":"公园","poi_address":""}"""))
            .put("share", JSONObject("""{"kind":"article","title":"真实文章","source":"公众号","public_url":null}"""))
            .put("like_count", 100)
            .put("likes", JSONArray("""[{"username":"wxid_friend","nickname":"好友"},{"username":"wxid_fallback","nickname":""}]"""))
            .put("comment_count", 10)
            .put("comments", JSONArray().put(comment))
        val reply = detail(wire)
        checkMomentsReply(reply, account, "moments_detail")
        val parsed = parseMoment(reply.getJSONObject("momentPost"))
        assertEquals("18446744073709551615", parsed.id)
        assertEquals("作者", parsed.author)
        assertEquals("上海 · 公园", parsed.location)
        assertEquals("真实文章", parsed.shareTitle)
        assertEquals("公众号", parsed.shareSource)
        assertEquals(100L, parsed.likeCount)
        assertEquals(listOf("好友", "wxid_fallback"), parsed.likes)
        assertEquals(10L, parsed.commentCount)
        assertEquals(1, parsed.comments.size) // Counts are totals, not returned-array lengths.
        val displayed = parsed.comments.single()
        assertEquals("小明", displayed.author)
        assertEquals("wxid_author", displayed.replyUsername)
        assertEquals(1, displayed.imageCount)
        assertEquals(listOf("微笑"), displayed.emojiDescriptions)
    }

    @Test fun oldCommentsWithoutMediaOrReplyFieldsStillParse() {
        val comment = JSONObject("""{"id":null,"username":"wxid_friend","nickname":"","content":"普通评论","created_at":0}""")
        val parsed = parseMoment(post("1").put("comments", JSONArray().put(comment))).comments.single()
        assertEquals("wxid_friend", parsed.author)
        assertEquals("", parsed.replyUsername)
        assertEquals(0, parsed.imageCount)
        assertTrue(parsed.emojiDescriptions.isEmpty())
    }

    @Test fun deletedPostFlagsAndReadErrorsHaveDifferentWireShapes() {
    @Test fun writeFieldsCarryCommentIdentifiersVersionAndLikeState() {
        val comment = JSONObject("""{"id":-123,"id2":"18446744073709551615","username":"wxid_commenter","nickname":"小明","content":"回复正文","created_at":1700000001,"reply_username":"wxid_author","reply_comment_id":7,"reply_comment_id2":"9"}""")
        val parsed = parseMoment(post("1").put("liked", true).put("comments", JSONArray().put(comment)))
        assertEquals("a".repeat(64), parsed.version)
        assertEquals(true, parsed.liked)
        val only = parsed.comments.single()
        assertEquals(-123, only.id)
        assertEquals("18446744073709551615", only.id2)
        assertEquals(7, only.replyCommentId)
        assertEquals("9", only.replyCommentId2)
    }

    @Test fun legacyCommentsCarryNoWriteIdentifiersAndUnknownLikeStateStaysNull() {
        val legacy = JSONObject("""{"id":null,"username":"wxid_friend","nickname":"","content":"普通评论","created_at":0}""")
        val only = parseMoment(post("1").put("comments", JSONArray().put(legacy))).comments.single()
        assertNull(only.id)
        assertNull(only.id2)
        assertNull(only.replyCommentId)
        assertNull(only.replyCommentId2)
        assertNull(parseMoment(post("1")).liked)
        assertNull(parseMoment(post("1").put("liked", JSONObject.NULL)).liked)
        assertFalse(parseMoment(post("1").put("liked", false)).liked!!)
    }

    @Test fun versionMustBeALowercaseHexDigestOfSixtyFourCharacters() {
        rejects { parseMoment(post("1").put("version", "z".repeat(64))) }
        rejects { parseMoment(post("1").put("version", "A".repeat(64))) }
        rejects { parseMoment(post("1").put("version", "a".repeat(63))) }
        rejects { parseMoment(post("1").also { it.remove("version") }) }
    }

        val cachedDeleted = detail(post("7").put("remote_deleted", true)).put("momentDeleted", true)
        checkMomentsReply(cachedDeleted, account, "moments_detail")
        assertTrue(parseMoment(cachedDeleted.getJSONObject("momentPost")).deleted)
        assertTrue(parseMoment(post("7").put("delete_accepted", true)).deleted)

        // Deleted own posts can have no momentPost at all; the caller handles momentDeleted
        // before normal detail validation, retaining the already-read display content.
        val missing = JSONObject().put("kind", "moments_error").put("account", account)
            .put("momentDeleted", true)
            .put("momentsReadError", JSONObject().put("reason", "post_deleted").put("code", JSONObject.NULL))
        assertFalse(missing.has("momentPost"))
        assertTrue(rejects { checkMomentsReply(missing, account, "moments_detail") }.message.orEmpty().contains("删除"))

        val rejected = JSONObject().put("kind", "moments_error").put("account", account)
            .put("momentsReadError", JSONObject().put("reason", "service_rejected").put("code", -2))
        assertTrue(rejects { checkMomentsReply(rejected, account, "moments_snapshot") }.message.orEmpty().contains("-2"))
        assertTrue(rejects {
            checkMomentsReply(JSONObject("""{"kind":"error","error":"invalid_page"}"""), account, "moments_snapshot")
        }.message.orEmpty().contains("游标"))
    }

    @Test fun authorPageChecksAccountAuthorAndExactUnsignedCursor() {
        val fixture = authorPage("18446744073709551615", post("18446744073709551615"))
        val page = MomentsAuthorPage.parse(fixture, account, "wxid_author")
        assertEquals("18446744073709551615", page.next)
        assertTrue(page.more)
        rejects { MomentsAuthorPage.parse(JSONObject(fixture.toString()).put("account", "other"), account, "wxid_author") }
        rejects { MomentsAuthorPage.parse(fixture, account, "different_author") }
        rejects { MomentsAuthorPage.parse(authorPage("9", post("10").put("publisher", "other")), account, "wxid_author") }
        val invalid = authorPage("18446744073709551616")
        rejects { MomentsAuthorPage.parse(invalid, account, "wxid_author") }
    }

    @Test fun authorCursorIsExplicitAndSeparateFromFeedAndUnchangedKeepsPagination() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = MomentsAuthorState(account, "wxid_author", "作者")
        val requests = mutableListOf<JSONObject>()
        val responses = ArrayDeque(listOf(
            authorPage("18446744073709551615", post("18446744073709551615")),
            authorPage("0", unchanged = true),
            authorPage("10", post("10"), more = false),
        ))
        val call: suspend (JSONObject) -> JSONObject = { requests.add(it); responses.removeFirst() }
        state.load(scope, call)
        state.load(scope, call) // conditional refresh, not an append
        assertEquals(listOf("18446744073709551615"), state.posts.map { it.id })
        assertTrue(state.more)
        state.load(scope, call, append = true)
        assertEquals(listOf("18446744073709551615", "10"), state.posts.map { it.id })
        assertFalse(state.more)
        assertEquals(listOf("moments_user_page", "moments_user_page", "moments_user_page"), requests.map { it.getString("action") })
        assertEquals("0", requests[0].get("maxId").toString())
        assertEquals("", requests[0].getString("md5"))
        assertEquals("fixture-md5", requests[1].getString("md5"))
        assertEquals("18446744073709551615", requests[2].get("maxId").toString())
        assertFalse(requests[2].toString().contains("\"maxId\":\"")) // JSON u64 number, no quotes or Double.
        assertEquals("", requests[2].getString("md5"))
        assertTrue(requests.all { !it.has("mode") && !it.has("cursor") })
    }

    @Test fun authorRefreshMayRepeatItsOwnFirstPageCursorAndReplaceRows() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = MomentsAuthorState(account, "wxid_author", "作者")
        state.load(scope, { authorPage("30", post("40")) })
        state.load(scope, { authorPage("30", post("41")) })
        assertFalse(state.blocked)
        assertEquals(listOf("41"), state.posts.map { it.id })
        assertTrue(state.more)
    }

    @Test fun authorRepeatedCursorBlocksAppendAndRefreshRecovers() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = MomentsAuthorState(account, "wxid_author", "作者")
        state.load(scope, { authorPage("30", post("40")) })
        state.load(scope, { authorPage("30", post("20")) }, append = true)
        assertTrue(state.blocked)
        assertNotNull(state.error)
        assertEquals(listOf("40"), state.posts.map { it.id })
        var called = false
        state.load(scope, { called = true; authorPage("10") }, append = true)
        assertFalse(called)
        state.load(scope, { authorPage("10", post("20"), more = false) })
        assertFalse(state.blocked)
        assertEquals(listOf("20"), state.posts.map { it.id })
    }

    @Test fun cancelledOrBackgroundedAuthorReadCannotApplyLateResponse() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = MomentsAuthorState(account, "wxid_author", "作者")
        val late = CompletableDeferred<JSONObject>()
        state.load(scope, { withContext(NonCancellable) { late.await() } })
        assertTrue(state.busy)
        state.setActive(false)
        var backgroundCalled = false
        state.load(scope, { backgroundCalled = true; authorPage("10") })
        assertFalse(backgroundCalled)
        state.setActive(true)
        state.load(scope, { authorPage("10", post("20"), more = false) })
        late.complete(authorPage("30", post("40")))
        yield()
        assertEquals(listOf("20"), state.posts.map { it.id })
        assertFalse(state.busy)
        assertNull(state.error)
    }

    @Test fun authorWrongAccountDoesNotReplacePreviouslyReadRows() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = MomentsAuthorState(account, "wxid_author", "作者")
        state.load(scope, { authorPage("30", post("40")) })
        state.load(scope, { authorPage("10", post("20")).put("account", "different_account") })
        assertEquals(listOf("40"), state.posts.map { it.id })
        assertNotNull(state.error)
    }

    private fun authorPage(next: String, vararg posts: JSONObject, more: Boolean = true, unchanged: Boolean = false): JSONObject =
        JSONObject().put("kind", "moments_user_page").put("account", account).put("username", "wxid_author")
            .put("momentsUserPage", JSONObject().put("username", "wxid_author").put("posts", JSONArray(posts.toList()))
                .put("canLoadMore", more && !unchanged).put("nextMaxId", next).put("md5", "fixture-md5")
                .put("retTips", JSONObject.NULL).put("unchanged", unchanged))

    private fun post(id: String): JSONObject = JSONObject()
        .put("id", id).put("publisher", "wxid_author").put("nickname", "")
        .put("created_at", 1700000000L).put("content", "真实正文").put("media_count", 0)
        .put("media", JSONArray()).put("media_issue", JSONObject.NULL).put("share", JSONObject.NULL)
        .put("liked", JSONObject.NULL).put("like_count", JSONObject.NULL).put("comment_count", JSONObject.NULL)
        .put("likes", JSONArray()).put("comments", JSONArray()).put("version", "a".repeat(64))

    private fun feed(vararg posts: JSONObject, more: Boolean = true): JSONObject = JSONObject()
        .put("kind", "moments_snapshot")
        .put("moments", JSONObject().put("account", account).put("posts", JSONArray(posts.toList()))
            .put("canLoadMore", more).put("limited", false))

    private fun detail(post: JSONObject): JSONObject = JSONObject()
        .put("kind", "moments_detail").put("account", account).put("momentPost", post)

    private fun rejects(block: () -> Unit): Exception {
        try { block() } catch (failure: Exception) { return failure }
        throw AssertionError("Malformed or mismatched wire data must be rejected")
    }
}
