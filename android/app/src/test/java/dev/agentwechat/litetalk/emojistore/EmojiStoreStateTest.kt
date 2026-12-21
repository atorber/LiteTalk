package dev.agentwechat.litetalk.emojistore

import dev.agentwechat.litetalk.i18n.tr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiStoreStateTest {
    private fun pack(id: String, name: String = "name-$id") = EmojiStorePack(productId = id, packName = name)
    private fun item(md5: String, meaning: String = "m-$md5") = EmojiStoreItem(md5 = md5, meaning = meaning)

    @Test
    fun listResetLoadsAndReplacesItems() {
        val pending = EmojiStoreListState().beginStoreLoad(reset = true)
        assertTrue(pending.loading)
        assertFalse(pending.loadingMore)
        val loaded = pending.applyStoreReply(
            reset = true,
            reply = EmojiStoreReply(packs = listOf(pack("a"), pack("b")), hasMore = true, nextCursorBase64 = "c1"),
        )
        assertFalse(loaded.loading)
        assertEquals(listOf("a", "b"), loaded.packs.map { it.productId })
        assertEquals("c1", loaded.cursor)
        assertTrue(loaded.hasMore)
        assertTrue(loaded.canLoadMore)
    }

    @Test
    fun listHasMoreRequiresNonEmptyCursor() {
        val loaded = EmojiStoreListState().applyStoreReply(
            reset = true,
            reply = EmojiStoreReply(packs = listOf(pack("a")), hasMore = true, nextCursorBase64 = null),
        )
        assertFalse(loaded.hasMore)
        assertFalse(loaded.canLoadMore)
        assertFalse(loaded.beginStoreLoad(reset = false).loadingMore)
    }

    @Test
    fun listLoadMoreAppendsDedupedPacksAndMovesCursor() {
        val first = EmojiStoreListState().applyStoreReply(
            reset = true,
            reply = EmojiStoreReply(packs = listOf(pack("a"), pack("b")), hasMore = true, nextCursorBase64 = "c1"),
        )
        val pendingMore = first.beginStoreLoad(reset = false)
        assertTrue(pendingMore.loadingMore)
        val second = pendingMore.applyStoreReply(
            reset = false,
            reply = EmojiStoreReply(packs = listOf(pack("b"), pack("c")), hasMore = false, nextCursorBase64 = null),
        )
        assertEquals(listOf("a", "b", "c"), second.packs.map { it.productId })
        assertEquals("name-c", second.packs.last().packName)
        assertFalse(second.loadingMore)
        assertNull(second.cursor)
        assertFalse(second.hasMore)
    }

    @Test
    fun listFailureKeepsOldDataAndReportsError() {
        val loaded = EmojiStoreListState(packs = listOf(pack("a")))
        val failed = loaded.failStoreLoad("boom")
        assertEquals(listOf("a"), failed.packs.map { it.productId })
        assertEquals("boom", failed.error)
        assertFalse(failed.loading)
        val retried = failed.beginStoreLoad(reset = true)
        assertEquals("boom", retried.error)
        val cleared = retried.applyStoreReply(reset = true, reply = EmojiStoreReply())
        assertNull(cleared.error)
        assertTrue(cleared.packs.isEmpty())
    }

    @Test
    fun recommendResetEmptyReplySetsNotFoundError() {
        val pending = EmojiRecommendState(items = listOf(item("old"))).beginSearch(reset = true)
        assertTrue(pending.loading)
        assertNull(pending.cursor)
        assertNull(pending.sessionId)
        val empty = pending.applyRecommendReply(reset = true, reply = EmojiStoreReply(items = emptyList()))
        assertEquals(tr("没有找到相关表情，换个关键词试试。"), empty.error)
        assertTrue(empty.items.isEmpty())
        assertFalse(empty.loading)
    }

    @Test
    fun recommendAppendDedupesByIdAndKeepsSession() {
        val first = EmojiRecommendState().applyRecommendReply(
            reset = true,
            reply = EmojiStoreReply(
                items = listOf(item("a"), item("b")),
                hasMore = true,
                nextCursorBase64 = "c1",
                sessionId = "s1",
            ),
        )
        assertNull(first.error)
        val morePending = first.beginSearch(reset = false)
        assertTrue(morePending.loadingMore)
        val more = morePending.applyRecommendReply(
            reset = false,
            reply = EmojiStoreReply(
                items = listOf(item("b"), item("c")),
                hasMore = true,
                nextCursorBase64 = "c2",
                sessionId = null,
            ),
        )
        assertEquals(listOf("a", "b", "c"), more.items.map { it.id })
        assertEquals("s1", more.sessionId)
        assertEquals("c2", more.cursor)
        assertTrue(more.hasMore)
        assertFalse(more.loadingMore)
    }

    @Test
    fun recommendFailureOnResetClearsItemsButLoadMoreFailureKeepsThem() {
        val some = EmojiRecommendState(items = listOf(item("a")), hasMore = true, cursor = "c")
        val resetFailed = some.failRecommendSearch(reset = true, message = "x")
        assertTrue(resetFailed.items.isEmpty())
        assertEquals("x", resetFailed.error)
        val moreFailed = some.failRecommendSearch(reset = false, message = "y")
        assertEquals(listOf("a"), moreFailed.items.map { it.id })
        assertEquals("y", moreFailed.error)
        assertFalse(moreFailed.loadingMore)
    }

    @Test
    fun recommendCanLoadMoreRequiresCursorAndIdle() {
        assertFalse(EmojiRecommendState(hasMore = true, cursor = null).canLoadMore)
        assertFalse(EmojiRecommendState(hasMore = true, cursor = "", loading = false).canLoadMore)
        assertTrue(EmojiRecommendState(hasMore = true, cursor = "c").canLoadMore)
        assertFalse(EmojiRecommendState(hasMore = true, cursor = "c", loading = true).canLoadMore)
        assertFalse(EmojiRecommendState(hasMore = true, cursor = "c", loadingMore = true).canLoadMore)
    }

    @Test
    fun detailLoadTransitionsAndDescriptionPreference() {
        val initial = EmojiStoreDetailState()
        assertTrue(initial.loading)
        assertFalse(initial.canInstall)
        val loaded = initial.applyDetailReply(
            EmojiStoreReply(
                detailPack = EmojiStorePack(productId = "a", packName = "detail-name", packDesc = "detail-desc"),
                items = listOf(item("m1")),
            ),
        )
        assertFalse(loaded.loading)
        val listPack = EmojiStorePack(productId = "a", packName = "list-name", packDesc = "list-desc")
        assertEquals("detail-desc", loaded.description(listPack))
        assertEquals("list-desc", loaded.copy(detail = null).description(listPack))
        assertTrue(loaded.canInstall)
        assertFalse(initial.failDetail().loading)
    }

    @Test
    fun installLifecycleSetsProgressNoticeAndInstalled() {
        val loaded = EmojiStoreDetailState(loading = false, items = listOf(item("m1"), item("m2")))
        val installing = loaded.beginInstall()
        assertTrue(installing.install.installing)
        assertEquals(2, installing.install.totalCount)
        assertFalse(installing.canInstall)
        assertEquals(installing, installing.beginInstall())
        val progress = installing.applyInstallProgress(1, 2)
        assertEquals(1, progress.install.downloadedCount)
        val finished = progress.finishInstall(
            EmojiStoreInstallResult(
                preparedCount = 2,
                downloadedCount = 2,
                totalCount = 2,
                notice = "ok",
                saved = true,
            ),
        )
        assertFalse(finished.install.installing)
        assertTrue(finished.installed)
        assertEquals("ok", finished.install.notice)
        assertNull(finished.install.error)
        val removed = finished.afterRemove()
        assertFalse(removed.installed)
        assertEquals(tr("已从本地表情库移除"), removed.install.notice)
        assertFalse(removed.install.installing)
    }

    @Test
    fun failedInstallDoesNotMarkInstalled() {
        val loaded = EmojiStoreDetailState(loading = false, items = listOf(item("m1"))).beginInstall()
        val finished = loaded.finishInstall(EmojiStoreInstallResult(error = "nope", saved = false))
        assertFalse(finished.installed)
        assertEquals("nope", finished.install.error)
        assertFalse(finished.install.installing)
    }

    @Test
    fun canInstallRequiresLoadedItemsAndIdle() {
        assertFalse(EmojiStoreDetailState(loading = true, items = listOf(item("a"))).canInstall)
        assertFalse(EmojiStoreDetailState(loading = false, items = emptyList()).canInstall)
        assertTrue(EmojiStoreDetailState(loading = false, items = listOf(item("a"))).canInstall)
    }

    @Test
    fun appendDistinctHelpersKeepOrderAndPreferExisting() {
        val packs = appendDistinctPacks(listOf(pack("a", "old")), listOf(pack("a", "new"), pack("b")))
        assertEquals(listOf("a", "b"), packs.map { it.productId })
        assertEquals("old", packs.first().packName)
        val items = appendDistinctItems(listOf(item("x", "old")), listOf(item("x", "new"), item("y")))
        assertEquals(listOf("x", "y"), items.map { it.id })
        assertEquals("old", items.first().meaning)
        assertEquals(emptyList<String>(), appendDistinctItems(emptyList(), emptyList()).map { it.id })
    }
}