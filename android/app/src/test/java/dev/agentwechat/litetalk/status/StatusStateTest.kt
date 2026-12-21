package dev.agentwechat.litetalk.status

import dev.agentwechat.litetalk.i18n.tr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TextStatusTransitions 状态机测试。 */
class StatusStateTest {
    private val icon = TextStatusIcon("1010", "美滋滋", "心情")

    private fun record(id: String = "h1", createTime: Long = 100L) =
        TextStatusRecord(id, "1010", "美滋滋", "d", createTime, 0)

    private fun snapshot(id: String = "s1", expireTime: Long = 200L) =
        TextStatusSnapshot(id, "1010", "美滋滋", "d", 100L, expireTime)

    private fun friend(username: String, statusId: String = "fs", expireTime: Long = 0L) =
        FriendTextStatus(username, statusId, "1010", null, "d", 1L, expireTime)

    private fun reply(
        icons: List<TextStatusIcon> = emptyList(),
        histories: List<TextStatusRecord> = emptyList(),
        publishedStatusId: String? = null,
    ) = TextStatusReply(icons, histories, publishedStatusId)

    private val busyText = tr("微信正忙，请稍后重试。")

    @Test
    fun startLoadClearsPreviousMessageAndKeepsData() {
        val state = TextStatusUiState(
            icons = listOf(icon),
            histories = listOf(record()),
            statusMessage = "old",
            activeStatusId = "s1",
        )
        val next = TextStatusTransitions.startLoad(state)
        assertTrue(next.loading)
        assertNull(next.statusMessage)
        assertEquals(listOf(icon), next.icons)
        assertEquals(listOf(record()), next.histories)
        assertEquals("s1", next.activeStatusId)
    }

    @Test
    fun finishLoadMergesIconsHistoriesAndProfileSuccess() {
        val state = TextStatusUiState(loading = true)
        val next = TextStatusTransitions.finishLoad(
            state = state,
            nowSeconds = 10_000L,
            iconsResult = TextStatusOutcome.Success(reply(icons = listOf(icon))),
            historiesResult = TextStatusOutcome.Success(reply(histories = listOf(record(createTime = 9_000L)))),
            profileResult = TextStatusOutcome.Success(OwnTextStatus("prof-1", snapshot(expireTime = 9_999L))),
        )
        assertFalse(next.loading)
        assertNull(next.statusMessage)
        assertEquals(listOf(icon), next.icons)
        assertEquals(listOf(record(createTime = 9_000L)), next.histories)
        assertEquals("prof-1", next.activeStatusId)
        assertEquals(snapshot(expireTime = 9_999L), next.currentOwnStatus)
    }

    @Test
    fun finishLoadEmptyIconsFallBackToBuiltinList() {
        val next = TextStatusTransitions.finishLoad(
            state = TextStatusUiState(loading = true),
            nowSeconds = 10L,
            iconsResult = TextStatusOutcome.Success(reply(icons = emptyList())),
        )
        assertEquals(fallbackTextStatusIcons(), next.icons)
        assertNull(next.statusMessage)
    }

    @Test
    fun finishLoadIconsFailureSetsFallbackAndMessage() {
        val next = TextStatusTransitions.finishLoad(
            state = TextStatusUiState(icons = listOf(icon), loading = true),
            nowSeconds = 10L,
            iconsResult = TextStatusOutcome.Failure(TextStatusFailure("busy")),
        )
        assertEquals(fallbackTextStatusIcons(), next.icons)
        assertEquals(busyText, next.statusMessage)
        assertFalse(next.loading)
    }

    @Test
    fun finishLoadHistoriesFailureKeepsOldHistoriesAndShowsMessageWhenUnset() {
        val old = listOf(record("old"))
        val next = TextStatusTransitions.finishLoad(
            state = TextStatusUiState(histories = old, loading = true),
            nowSeconds = 10L,
            historiesResult = TextStatusOutcome.Failure(TextStatusFailure("expired")),
        )
        assertEquals(old, next.histories)
        assertEquals(tr("操作已过期，请返回后重新进入。"), next.statusMessage)
        assertFalse(next.loading)
    }

    @Test
    fun finishLoadFirstErrorMessageWins() {
        val next = TextStatusTransitions.finishLoad(
            state = TextStatusUiState(loading = true),
            nowSeconds = 10L,
            iconsResult = TextStatusOutcome.Failure(TextStatusFailure("busy")),
            historiesResult = TextStatusOutcome.Failure(TextStatusFailure("expired")),
        )
        assertEquals(busyText, next.statusMessage)
    }

    @Test
    fun finishLoadIgnoresProfileFailureAndDoesNotClearExistingActiveId() {
        val state = TextStatusUiState(loading = true, activeStatusId = "keep", currentOwnStatus = snapshot("keep"))
        val next = TextStatusTransitions.finishLoad(
            state = state,
            nowSeconds = 10L,
            iconsResult = TextStatusOutcome.Success(reply(icons = listOf(icon))),
            historiesResult = TextStatusOutcome.Success(reply()),
            profileResult = TextStatusOutcome.Failure(TextStatusFailure("busy")),
        )
        assertEquals("keep", next.activeStatusId)
        assertEquals(snapshot("keep"), next.currentOwnStatus)
        assertNull(next.statusMessage)
    }

    @Test
    fun finishLoadProfileEmptyTextStatusIdDoesNotOverrideActiveId() {
        val state = TextStatusUiState(loading = true, activeStatusId = "keep")
        val next = TextStatusTransitions.finishLoad(
            state = state,
            nowSeconds = 10L,
            profileResult = TextStatusOutcome.Success(OwnTextStatus("", null)),
        )
        assertEquals("keep", next.activeStatusId)
        assertNull(next.currentOwnStatus)
    }

    @Test
    fun finishLoadUsesLatestFreshHistoryAsActiveIdWhenMissing() {
        val fresh = record("fresh", createTime = 9_000L)
        val next = TextStatusTransitions.finishLoad(
            state = TextStatusUiState(loading = true),
            nowSeconds = 10_000L,
            historiesResult = TextStatusOutcome.Success(reply(histories = listOf(fresh))),
        )
        assertEquals("fresh", next.activeStatusId)
    }

    @Test
    fun finishLoadDoesNotPromoteStaleHistory() {
        val stale = record("stale", createTime = 10_000L - STATUS_ACTIVE_SECONDS)
        val next = TextStatusTransitions.finishLoad(
            state = TextStatusUiState(loading = true),
            nowSeconds = 10_000L,
            historiesResult = TextStatusOutcome.Success(reply(histories = listOf(stale))),
        )
        assertNull(next.activeStatusId)
    }

    @Test
    fun applyFriendsSuccessKeepsOnlyActiveAndFailureLeavesStateUnchanged() {
        val state = TextStatusUiState(friendStatuses = listOf(friend("old")))
        val friends = listOf(friend("a", expireTime = 0L), friend("b", expireTime = 101L), friend("c", expireTime = 100L))
        val success = TextStatusTransitions.applyFriends(state, TextStatusOutcome.Success(friends), 100L)
        assertEquals(listOf("a", "b"), success.friendStatuses.map { it.username })
        val failure = TextStatusTransitions.applyFriends(success, TextStatusOutcome.Failure(TextStatusFailure("busy")), 100L)
        assertEquals(success, failure)
    }

    @Test
    fun beginBusySetsBusyFlag() {
        assertTrue(TextStatusTransitions.beginBusy(TextStatusUiState()).busy)
    }

    @Test
    fun publishSucceededCreatesSnapshotAndPrependsHistory() {
        val old = record("old")
        val state = TextStatusUiState(
            histories = listOf(old),
            busy = true,
            selectedBackgroundId = DEFAULT_BACKGROUND_ID,
            showLikesDetail = true,
            loadingLikes = true,
            likedUsers = listOf(TextStatusLikedUser("小明", null, "h", 1L)),
        )
        val next = TextStatusTransitions.publishSucceeded(
            state = state,
            icon = icon,
            description = "  hello  ",
            poiName = "  外滩  ",
            returnedStatusId = "  new-1  ",
            nowSeconds = 5_000L,
            newStatusId = "fallback-uuid",
            backgroundId = "text_state_default_image_3",
        )
        assertFalse(next.busy)
        assertEquals("new-1", next.activeStatusId)
        val snap = next.currentOwnStatus!!
        assertEquals("new-1", snap.statusId)
        assertEquals("1010", snap.iconId)
        assertEquals("美滋滋", snap.topicTitle)
        assertEquals("hello", snap.description)
        assertEquals(5_000L, snap.createTime)
        assertEquals(5_000L + STATUS_ACTIVE_SECONDS, snap.expireTime)
        assertEquals("外滩", next.activePoiName)
        assertEquals("text_state_default_image_3", next.selectedBackgroundId)
        assertEquals(emptyList<TextStatusLikedUser>(), next.likedUsers)
        assertFalse(next.loadingLikes)
        assertFalse(next.showLikesDetail)
        assertEquals(2, next.histories.size)
        assertEquals("new-1", next.histories[0].statusId)
        assertEquals("hello", next.histories[0].description)
        assertEquals(0, next.histories[0].likedCount)
        assertEquals("old", next.histories[1].statusId)
        assertEquals(tr("微信状态已更新"), next.statusMessage)
    }

    @Test
    fun publishSucceededFallsBackWhenReturnedIdOrBackgroundBlank() {
        val state = TextStatusUiState(selectedBackgroundId = "text_state_default_image_4")
        val next = TextStatusTransitions.publishSucceeded(
            state = state,
            icon = icon,
            description = "",
            poiName = "",
            returnedStatusId = "   ",
            nowSeconds = 42L,
            newStatusId = "uuid-new",
            backgroundId = " ",
        )
        assertEquals("uuid-new", next.activeStatusId)
        assertEquals("uuid-new", next.currentOwnStatus!!.statusId)
        assertEquals("text_state_default_image_4", next.selectedBackgroundId)
        assertEquals("", next.activePoiName)
    }

    @Test
    fun publishSucceededNullReturnedIdUsesNewStatusId() {
        val next = TextStatusTransitions.publishSucceeded(
            TextStatusUiState(), icon, "d", "p", null, 100L, "uuid-x", "bg",
        )
        assertEquals("uuid-x", next.activeStatusId)
        assertEquals("bg", next.selectedBackgroundId)
    }

    @Test
    fun publishFailedClearsBusyAndShowsMessage() {
        val next = TextStatusTransitions.publishFailed(TextStatusUiState(busy = true), TextStatusFailure("busy"))
        assertFalse(next.busy)
        assertEquals(busyText, next.statusMessage)
    }

    @Test
    fun clearSucceededResetsCurrentStateButKeepsHistory() {
        val old = listOf(record("old"))
        val state = TextStatusUiState(
            histories = old,
            busy = true,
            activeStatusId = "s1",
            currentOwnStatus = snapshot(),
            activePoiName = "外滩",
            likedUsers = listOf(TextStatusLikedUser("n", null, "h", 0L)),
            loadingLikes = true,
            showLikesDetail = true,
        )
        val next = TextStatusTransitions.clearSucceeded(state)
        assertFalse(next.busy)
        assertNull(next.activeStatusId)
        assertNull(next.currentOwnStatus)
        assertEquals("", next.activePoiName)
        assertEquals(emptyList<TextStatusLikedUser>(), next.likedUsers)
        assertFalse(next.loadingLikes)
        assertFalse(next.showLikesDetail)
        assertEquals(old, next.histories)
        assertEquals(tr("已结束当前状态"), next.statusMessage)
    }

    @Test
    fun clearFailedClearsBusyAndShowsMessage() {
        val next = TextStatusTransitions.clearFailed(TextStatusUiState(busy = true), TextStatusFailure("busy"))
        assertFalse(next.busy)
        assertEquals(busyText, next.statusMessage)
    }

    @Test
    fun applyRefetchedHistoriesOnlyReplacesWhenSuccessAndNonEmpty() {
        val old = listOf(record("old"))
        val state = TextStatusUiState(histories = old)
        val fresh = listOf(record("fresh"))
        assertEquals(fresh, TextStatusTransitions.applyRefetchedHistories(state, TextStatusOutcome.Success(reply(histories = fresh))).histories)
        assertEquals(old, TextStatusTransitions.applyRefetchedHistories(state, TextStatusOutcome.Success(reply(histories = emptyList()))).histories)
        assertEquals(old, TextStatusTransitions.applyRefetchedHistories(state, TextStatusOutcome.Failure(TextStatusFailure("busy"))).histories)
    }

    @Test
    fun afterHistoryLikeSetsSuccessOrFailureMessage() {
        val social = TextStatusSocialReply(0, 0, 0, emptyList(), null)
        val success = TextStatusTransitions.afterHistoryLike(TextStatusUiState(), TextStatusOutcome.Success(social))
        assertEquals(tr("已点赞状态"), success.statusMessage)
        val failure = TextStatusTransitions.afterHistoryLike(TextStatusUiState(), TextStatusOutcome.Failure(TextStatusFailure("busy")))
        assertEquals(busyText, failure.statusMessage)
    }

    @Test
    fun likesDetailTogglesAndLoadSuccessReplacesLikedUsers() {
        val state = TextStatusUiState()
        val opened = TextStatusTransitions.toggleLikesDetail(state)
        assertTrue(opened.showLikesDetail)
        assertFalse(TextStatusTransitions.toggleLikesDetail(opened).showLikesDetail)
        val loading = TextStatusTransitions.beginLikesLoad(opened)
        assertTrue(loading.loadingLikes)
        val users = listOf(TextStatusLikedUser("小明", null, "h", 0L))
        val done = TextStatusTransitions.finishLikesLoad(
            loading,
            TextStatusOutcome.Success(TextStatusSocialReply(1, 0, 0, users, null)),
        )
        assertFalse(done.loadingLikes)
        assertEquals(users, done.likedUsers)
    }

    @Test
    fun likesLoadFailureStopsLoadingAndShowsMessage() {
        val state = TextStatusUiState(loadingLikes = true)
        val next = TextStatusTransitions.finishLikesLoad(state, TextStatusOutcome.Failure(TextStatusFailure("busy")))
        assertFalse(next.loadingLikes)
        assertEquals(busyText, next.statusMessage)
    }

    @Test
    fun setFriendLikedAddsAndRemovesKey() {
        val f = friend("wxid_a", statusId = "s1")
        val state = TextStatusUiState(likedFriendStatusIds = setOf("other:s"))
        val liked = TextStatusTransitions.setFriendLiked(state, f, true)
        assertTrue(liked.likedFriendStatusIds.contains(friendStatusKey(f)))
        assertTrue(liked.likedFriendStatusIds.contains("other:s"))
        val unliked = TextStatusTransitions.setFriendLiked(liked, f, false)
        assertFalse(unliked.likedFriendStatusIds.contains(friendStatusKey(f)))
        assertTrue(unliked.likedFriendStatusIds.contains("other:s"))
        assertFalse(TextStatusTransitions.setFriendLiked(state, f, false).likedFriendStatusIds.contains(friendStatusKey(f)))
    }

    @Test
    fun toggleSameStatusOnlyFlipsFlag() {
        val state = TextStatusUiState()
        assertTrue(TextStatusTransitions.toggleSameStatusOnly(state).filterSameStatusOnly)
        assertFalse(TextStatusTransitions.toggleSameStatusOnly(TextStatusTransitions.toggleSameStatusOnly(state)).filterSameStatusOnly)
    }
}
