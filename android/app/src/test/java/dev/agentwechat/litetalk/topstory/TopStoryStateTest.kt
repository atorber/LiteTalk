package dev.agentwechat.litetalk.topstory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 看一看纯状态机：分页、在看、稍后看、隐私名单、评论逻辑。 */
class TopStoryStateTest {
    private fun item(id: String, wow: Int = 0, comments: Int = 0, isWow: Boolean = false): TopStoryItem =
        TopStoryItem(docId = id, title = "T-" + id, wowCount = wow, commentCount = comments, isWow = isWow)

    @Test
    fun initialStateHasFourEmptyTabs() {
        val state = TopStoryUiState()
        assertEquals(TopStoryFeedTab.Friends, state.selectedTab)
        assertEquals(4, state.feeds.size)
        for (tab in TopStoryFeedTab.entries) {
            val feed = TopStoryTransitions.feed(state, tab)
            assertTrue(feed.items.isEmpty())
            assertFalse(feed.loaded)
            assertFalse(feed.loading)
            assertFalse(feed.hasMore)
        }
        assertTrue(state.watchLater.isEmpty())
        assertTrue(state.myWow.isEmpty())
    }

    @Test
    fun selectTabOnlyChangesSelection() {
        val state = TopStoryUiState()
        val next = TopStoryTransitions.selectTab(state, TopStoryFeedTab.Video)
        assertEquals(TopStoryFeedTab.Video, next.selectedTab)
        assertSame(next, TopStoryTransitions.selectTab(next, TopStoryFeedTab.Video))
    }

    @Test
    fun beginLoadResetSetsLoadingAndIgnoresDuplicates() {
        val state = TopStoryUiState()
        val loading = TopStoryTransitions.beginLoad(state, TopStoryFeedTab.Friends, true)
        assertTrue(TopStoryTransitions.feed(loading, TopStoryFeedTab.Friends).loading)
        assertFalse(TopStoryTransitions.feed(loading, TopStoryFeedTab.Friends).loaded)
        assertSame(loading, TopStoryTransitions.beginLoad(loading, TopStoryFeedTab.Friends, true))
        // 未加载过 / hasMore=false 时不允许 load more
        assertSame(state, TopStoryTransitions.beginLoad(state, TopStoryFeedTab.Recommend, false))
    }

    @Test
    fun finishLoadResetThenAppendMergesAndAdvancesCursor() {
        var state = TopStoryTransitions.beginLoad(TopStoryUiState(), TopStoryFeedTab.Friends, true)
        state = TopStoryTransitions.finishLoad(
            state,
            TopStoryFeedTab.Friends,
            true,
            TopStoryReply(
                items = listOf(item("a"), item("b")),
                nextOffset = 2,
                lastBufferBase64 = "buf-1",
                hasMore = true,
            ),
        )
        var feed = TopStoryTransitions.feed(state, TopStoryFeedTab.Friends)
        assertEquals(listOf("a", "b"), feed.items.map { it.id })
        assertEquals(2, feed.nextOffset)
        assertEquals("buf-1", feed.lastBufferBase64)
        assertTrue(feed.hasMore)
        assertTrue(feed.loaded)
        assertFalse(feed.loading)

        state = TopStoryTransitions.beginLoad(state, TopStoryFeedTab.Friends, false)
        feed = TopStoryTransitions.feed(state, TopStoryFeedTab.Friends)
        assertTrue(feed.loadingMore)
        assertFalse(feed.loading)
        state = TopStoryTransitions.finishLoad(
            state,
            TopStoryFeedTab.Friends,
            false,
            TopStoryReply(
                items = listOf(item("b"), item("c")),
                nextOffset = 4,
                lastBufferBase64 = null,
                hasMore = false,
            ),
        )
        feed = TopStoryTransitions.feed(state, TopStoryFeedTab.Friends)
        assertEquals(listOf("a", "b", "c"), feed.items.map { it.id })
        assertEquals(4, feed.nextOffset)
        assertEquals("buf-1", feed.lastBufferBase64)
        assertFalse(feed.hasMore)
        assertFalse(feed.loadingMore)
        assertFalse(feed.loading)
        // 别的频道未被碰
        assertTrue(TopStoryTransitions.feed(state, TopStoryFeedTab.Video).items.isEmpty())
    }

    @Test
    fun resetReplacesItemsAndClearsOldBufferWhenServerSendsNone() {
        var state = TopStoryTransitions.finishLoad(
            TopStoryUiState(),
            TopStoryFeedTab.Recommend,
            true,
            TopStoryReply(items = listOf(item("old")), nextOffset = 1, lastBufferBase64 = "old-buf", hasMore = true),
        )
        state = TopStoryTransitions.finishLoad(
            state,
            TopStoryFeedTab.Recommend,
            true,
            TopStoryReply(items = listOf(item("new")), nextOffset = 1, lastBufferBase64 = null, hasMore = false),
        )
        val feed = TopStoryTransitions.feed(state, TopStoryFeedTab.Recommend)
        assertEquals(listOf("new"), feed.items.map { it.id })
        assertNull(feed.lastBufferBase64)
        assertFalse(feed.hasMore)
    }

    @Test
    fun beginLoadMoreRequiresHasMoreAndNotAlreadyLoading() {
        var state = TopStoryTransitions.finishLoad(
            TopStoryUiState(),
            TopStoryFeedTab.Video,
            true,
            TopStoryReply(items = listOf(item("v")), nextOffset = 1, hasMore = true),
        )
        val loading = TopStoryTransitions.beginLoad(state, TopStoryFeedTab.Video, false)
        assertTrue(TopStoryTransitions.feed(loading, TopStoryFeedTab.Video).loadingMore)
        assertSame(loading, TopStoryTransitions.beginLoad(loading, TopStoryFeedTab.Video, false))
        // 与 iOS loadTab(reset:true) 一致：reset 不受 loadingMore 阻挡，走独立的 loading 标记
        val reset = TopStoryTransitions.beginLoad(loading, TopStoryFeedTab.Video, true)
        assertTrue(TopStoryTransitions.feed(reset, TopStoryFeedTab.Video).loading)
        assertFalse(TopStoryTransitions.feed(reset, TopStoryFeedTab.Video).loadingMore)
        assertSame(reset, TopStoryTransitions.beginLoad(reset, TopStoryFeedTab.Video, false))
        val done = TopStoryTransitions.finishLoad(loading, TopStoryFeedTab.Video, false, TopStoryReply(hasMore = false))
        assertSame(done, TopStoryTransitions.beginLoad(done, TopStoryFeedTab.Video, false))
    }

    @Test
    fun failLoadClearsLoadingAndKeepsExistingItems() {
        val initial = TopStoryTransitions.finishLoad(
            TopStoryUiState(),
            TopStoryFeedTab.Friends,
            true,
            TopStoryReply(items = listOf(item("a")), hasMore = true),
        )
        val loading = TopStoryTransitions.beginLoad(initial, TopStoryFeedTab.Friends, false)
        val failed = TopStoryTransitions.failLoad(loading, TopStoryFeedTab.Friends, "网络异常")
        val feed = TopStoryTransitions.feed(failed, TopStoryFeedTab.Friends)
        assertEquals("网络异常", feed.error)
        assertFalse(feed.loadingMore)
        assertFalse(feed.loading)
        assertTrue(feed.loaded)
        assertEquals(listOf("a"), feed.items.map { it.id })
    }

    @Test
    fun toggleWowUpdatesCountsAndMaintainsMyWow() {
        var state = TopStoryUiState(
            feeds = TopStoryTransitions.initialFeeds() +
                (TopStoryFeedTab.Friends to TopStoryFeedState(items = listOf(item("a", wow = 2, isWow = false)), loaded = true)),
        )
        state = TopStoryTransitions.toggleWow(state, "a")
        var current = TopStoryTransitions.findItem(state, "a")!!
        assertTrue(current.isWow)
        assertEquals(3, current.wowCount)
        assertEquals(listOf("a"), state.myWow.map { it.id })
        assertTrue(state.myWow[0].isWow)
        assertEquals(3, state.myWow[0].wowCount)

        state = TopStoryTransitions.toggleWow(state, "a")
        current = TopStoryTransitions.findItem(state, "a")!!
        assertFalse(current.isWow)
        assertEquals(2, current.wowCount)
        assertTrue(state.myWow.isEmpty())
    }

    @Test
    fun toggleWowCapsMyWowAt100AndDeduplicates() {
        val state = TopStoryUiState(
            feeds = TopStoryTransitions.initialFeeds() +
                (TopStoryFeedTab.Friends to TopStoryFeedState(items = listOf(item("new")), loaded = true)),
            myWow = (1..100).map { item("w" + it, isWow = true) },
        )
        val next = TopStoryTransitions.toggleWow(state, "new")
        assertEquals(100, next.myWow.size)
        assertEquals("new", next.myWow.first().id)
        assertFalse(next.myWow.any { it.id == "w100" })
        // 已在 myWow 的条目再次 toggle：只改状态，不重复插入
        val back = TopStoryTransitions.toggleWow(state, "w1")
        assertFalse(back.myWow.any { it.id == "w1" })
        assertEquals(99, back.myWow.size)
    }

    @Test
    fun watchLaterAddsToFrontDeduplicatesAndRemoves() {
        var state = TopStoryUiState(watchLater = listOf(item("a"), item("b")))
        state = TopStoryTransitions.addWatchLater(state, item("b"))
        assertEquals(listOf("b", "a"), state.watchLater.map { it.id })
        state = TopStoryTransitions.removeWatchLater(state, "b")
        assertEquals(listOf("a"), state.watchLater.map { it.id })
        state = TopStoryTransitions.addWatchLater(TopStoryUiState(), item("x"))
        assertEquals(listOf("x"), state.watchLater.map { it.id })
    }

    @Test
    fun removeFromFeedsRemovesInEveryTabButLeavesSavedLists() {
        val state = TopStoryUiState(
            feeds = mapOf(
                TopStoryFeedTab.Friends to TopStoryFeedState(items = listOf(item("a"), item("b"))),
                TopStoryFeedTab.Recommend to TopStoryFeedState(items = listOf(item("a"))),
                TopStoryFeedTab.BizRecommend to TopStoryFeedState(),
                TopStoryFeedTab.Video to TopStoryFeedState(items = listOf(item("v"))),
            ),
            watchLater = listOf(item("a")),
            myWow = listOf(item("a")),
        )
        val next = TopStoryTransitions.removeFromFeeds(state, "a")
        assertEquals(listOf("b"), TopStoryTransitions.feed(next, TopStoryFeedTab.Friends).items.map { it.id })
        assertTrue(TopStoryTransitions.feed(next, TopStoryFeedTab.Recommend).items.isEmpty())
        assertEquals(listOf("v"), TopStoryTransitions.feed(next, TopStoryFeedTab.Video).items.map { it.id })
        assertEquals(listOf("a"), next.watchLater.map { it.id })
        assertEquals(listOf("a"), next.myWow.map { it.id })
    }

    @Test
    fun updateCommentCountClampsAtZeroAndUpdatesCopies() {
        val state = TopStoryUiState(
            feeds = mapOf(
                TopStoryFeedTab.Friends to TopStoryFeedState(items = listOf(item("a", comments = 2))),
                TopStoryFeedTab.Recommend to TopStoryFeedState(),
                TopStoryFeedTab.BizRecommend to TopStoryFeedState(),
                TopStoryFeedTab.Video to TopStoryFeedState(),
            ),
            watchLater = listOf(item("a", comments = 2)),
        )
        val plus = TopStoryTransitions.updateCommentCount(state, "a", 1)
        assertEquals(3, TopStoryTransitions.findItem(plus, "a")!!.commentCount)
        assertEquals(3, plus.watchLater[0].commentCount)
        val clamped = TopStoryTransitions.updateCommentCount(state, "a", -9)
        assertEquals(0, TopStoryTransitions.findItem(clamped, "a")!!.commentCount)
        assertSame(state, TopStoryTransitions.updateCommentCount(state, "missing", 1))
    }

    @Test
    fun findItemSearchesFeedsThenMyWowThenWatchLater() {
        val state = TopStoryUiState(
            feeds = TopStoryTransitions.initialFeeds() +
                (TopStoryFeedTab.Video to TopStoryFeedState(items = listOf(item("v")))),
            myWow = listOf(item("m")),
            watchLater = listOf(item("w")),
        )
        assertEquals("v", TopStoryTransitions.findItem(state, "v")!!.id)
        assertEquals("m", TopStoryTransitions.findItem(state, "m")!!.id)
        assertEquals("w", TopStoryTransitions.findItem(state, "w")!!.id)
        assertNull(TopStoryTransitions.findItem(state, "none"))
    }

    @Test
    fun blockListTransitions() {
        var state = TopStoryUiState()
        state = TopStoryBlockTransitions.beginLoad(state, TopStoryBlockKind.Hide)
        assertTrue(TopStoryBlockTransitions.bucket(state, TopStoryBlockKind.Hide).loading)
        assertFalse(TopStoryBlockTransitions.bucket(state, TopStoryBlockKind.Block).loading)

        state = TopStoryBlockTransitions.applyList(
            state,
            TopStoryBlockKind.Hide,
            listOf("a", "", "b", "a"),
            9L,
        )
        val hide = TopStoryBlockTransitions.bucket(state, TopStoryBlockKind.Hide)
        assertEquals(listOf("a", "b"), hide.usernames)
        assertEquals(9L, hide.version)
        assertTrue(hide.loaded)
        assertFalse(hide.loading)

        state = TopStoryBlockTransitions.applySet(state, TopStoryBlockKind.Hide, true, "c")
        assertEquals(listOf("a", "b", "c"), TopStoryBlockTransitions.bucket(state, TopStoryBlockKind.Hide).usernames)
        state = TopStoryBlockTransitions.applySet(state, TopStoryBlockKind.Hide, false, "b")
        assertEquals(listOf("a", "c"), TopStoryBlockTransitions.bucket(state, TopStoryBlockKind.Hide).usernames)
        // 另一种名单不受影响
        assertTrue(TopStoryBlockTransitions.bucket(state, TopStoryBlockKind.Block).usernames.isEmpty())

        state = TopStoryBlockTransitions.beginLoad(state, TopStoryBlockKind.Block)
        state = TopStoryBlockTransitions.fail(state, TopStoryBlockKind.Block, "加载失败")
        val block = TopStoryBlockTransitions.bucket(state, TopStoryBlockKind.Block)
        assertEquals("加载失败", block.error)
        assertFalse(block.loading)
        assertTrue(block.loaded)
    }

    @Test
    fun commentSeedPrependsFriendQuoteOnlyOnce() {
        val base = TopStoryItem(
            docId = "doc",
            friendComment = "这句话不错",
            friendNames = listOf("小红"),
            friendAvatars = listOf("https://img/f"),
            comments = listOf(TopStoryComment(commentId = "c1", nickname = "n", content = "原评论")),
        )
        val seeded = TopStoryCommentLogic.seed(base)
        assertEquals(2, seeded.size)
        assertEquals(TopStoryCommentLogic.friendQuoteId("doc"), seeded[0].commentId)
        assertEquals("小红", seeded[0].nickname)
        assertEquals("这句话不错", seeded[0].content)
        assertEquals("https://img/f", seeded[0].avatarUrl)
        assertEquals("c1", seeded[1].commentId)

        val already = base.copy(comments = listOf(TopStoryComment(commentId = "c1", nickname = "n", content = "这句话不错")))
        assertEquals(1, TopStoryCommentLogic.seed(already).size)

        val noName = TopStoryItem(docId = "d", friendComment = "q")
        assertEquals("朋友", TopStoryCommentLogic.seed(noName)[0].nickname)
        assertTrue(TopStoryCommentLogic.seed(TopStoryItem(docId = "d")).isEmpty())
    }

    @Test
    fun commentMergeToggleLikeRemoveLocalComment() {
        val existing = listOf(TopStoryComment(commentId = "a", nickname = "n", content = "x", likeCount = 2))
        val fetched = listOf(
            TopStoryComment(commentId = "a", nickname = "n", content = "x", likeCount = 9),
            TopStoryComment(commentId = "a", nickname = "n", content = "y", likeCount = 0),
            TopStoryComment(commentId = "b", nickname = "n", content = "z", likeCount = 0),
        )
        val merged = TopStoryCommentLogic.merge(existing, fetched)
        assertEquals(listOf("a", "a", "b"), merged.map { it.commentId })
        assertEquals("x", merged[0].content)

        val liked = TopStoryCommentLogic.toggleLike(existing, "a")
        assertTrue(liked[0].isLiked)
        assertEquals(3, liked[0].likeCount)
        val unliked = TopStoryCommentLogic.toggleLike(liked, "a")
        assertFalse(unliked[0].isLiked)
        assertEquals(2, unliked[0].likeCount)
        // 0 赞取消不会变负
        val zero = listOf(TopStoryComment(commentId = "z", nickname = "n", content = "c", likeCount = 0, isLiked = true))
        assertEquals(0, TopStoryCommentLogic.toggleLike(zero, "z")[0].likeCount)

        assertTrue(TopStoryCommentLogic.remove(existing, "a").isEmpty())

        val local = TopStoryCommentLogic.localComment("cid", "我的评论", "小红", 42L)
        assertEquals("cid", local.commentId)
        assertEquals("我", local.nickname)
        assertEquals("我的评论", local.content)
        assertEquals("小红", local.replyTo)
        assertTrue(local.isMine)
        assertEquals(42L, local.createTime)
        assertEquals(0, local.likeCount)

        assertEquals("cid-2", TopStoryCommentLogic.newCommentId(" cid-2 ", 1L))
        assertEquals("local_7", TopStoryCommentLogic.newCommentId(null, 7L))
        assertEquals("local_8", TopStoryCommentLogic.newCommentId("   ", 8L))
    }

    @Test
    fun pagingRoundTripThroughParsedEnvelope() {
        val envelope = org.json.JSONObject()
            .put("kind", "mobileFeature")
            .put(
                "mobileFeature",
                org.json.JSONObject().put(
                    "topStory",
                    org.json.JSONObject()
                        .put("items", org.json.JSONArray().put(org.json.JSONObject().put("docId", "p1").put("title", "第一页")))
                        .put("nextOffset", 1)
                        .put("lastBufferBase64", "b1")
                        .put("hasMore", true),
                ),
            )
        val reply = (TopStoryResponses.topStoryReply(envelope) as TopStoryOutcome.Success).value
        var state = TopStoryTransitions.beginLoad(TopStoryUiState(), TopStoryFeedTab.Recommend, true)
        state = TopStoryTransitions.finishLoad(state, TopStoryFeedTab.Recommend, true, reply)
        val feed = TopStoryTransitions.feed(state, TopStoryFeedTab.Recommend)
        assertEquals("p1", feed.items[0].docId)
        assertEquals("b1", feed.lastBufferBase64)
        assertTrue(feed.hasMore)
        assertNotNull(TopStoryTransitions.findItem(state, "p1"))
    }
}
