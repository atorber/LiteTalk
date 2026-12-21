package dev.agentwechat.litetalk.official

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 关注与朗读状态机测试（纯函数，无 Android 依赖）。 */
class OfficialStateTest {
    @Test
    fun followStartClearsNoticeAndFailure() {
        val state = OfficialFollowState(
            subscribed = false,
            notice = OfficialFollowNotice.FOLLOWED,
            failure = OfficialFailure("busy"),
        )
        val started = OfficialFollowReducer.start(state)
        assertTrue(started.pending)
        assertFalse(started.subscribed)
        assertNull(started.notice)
        assertNull(started.failure)
    }

    @Test
    fun followFinishUsesReplyFlag() {
        val state = OfficialFollowState(subscribed = false, pending = true)
        val followed = OfficialFollowReducer.finish(
            state,
            requested = true,
            outcome = OfficialOutcome.Success(OfficialFollowResult("gh_a", isSubscribed = true)),
        )
        assertTrue(followed.subscribed)
        assertFalse(followed.pending)
        assertEquals(OfficialFollowNotice.FOLLOWED, followed.notice)
        assertNull(followed.failure)
        val unfollowed = OfficialFollowReducer.finish(
            followed.copy(subscribed = true, pending = true),
            requested = true,
            outcome = OfficialOutcome.Success(OfficialFollowResult("gh_a", isSubscribed = false)),
        )
        assertFalse(unfollowed.subscribed)
        assertEquals(OfficialFollowNotice.UNFOLLOWED, unfollowed.notice)
    }

    @Test
    fun followFinishFallsBackToRequestedWhenFlagMissing() {
        val state = OfficialFollowState(subscribed = false, pending = true)
        val followed = OfficialFollowReducer.finish(
            state,
            requested = true,
            outcome = OfficialOutcome.Success(OfficialFollowResult("gh_a", isSubscribed = null)),
        )
        assertTrue(followed.subscribed)
        assertEquals(OfficialFollowNotice.FOLLOWED, followed.notice)
        val unfollowed = OfficialFollowReducer.finish(
            followed.copy(pending = true),
            requested = false,
            outcome = OfficialOutcome.Success(OfficialFollowResult("gh_a", isSubscribed = null)),
        )
        assertFalse(unfollowed.subscribed)
        assertEquals(OfficialFollowNotice.UNFOLLOWED, unfollowed.notice)
    }

    @Test
    fun followFinishFailureKeepsSubscription() {
        val state = OfficialFollowState(
            subscribed = true,
            pending = true,
            notice = OfficialFollowNotice.FOLLOWED,
        )
        val failed = OfficialFollowReducer.finish(
            state,
            requested = false,
            outcome = OfficialOutcome.Failure(OfficialFailure("busy", "忙")),
        )
        assertTrue(failed.subscribed)
        assertFalse(failed.pending)
        assertEquals(OfficialFollowNotice.FOLLOWED, failed.notice)
        assertEquals("busy", failed.failure?.code)
        assertEquals("忙", failed.failure?.message)
    }

    @Test
    fun followDismissClearsNoticeAndFailure() {
        val state = OfficialFollowState(
            subscribed = true,
            notice = OfficialFollowNotice.FOLLOWED,
            failure = OfficialFailure("busy"),
        )
        val dismissed = OfficialFollowReducer.dismiss(state)
        assertTrue(dismissed.subscribed)
        assertNull(dismissed.notice)
        assertNull(dismissed.failure)
    }

    @Test
    fun listenStartRequests() {
        val started = OfficialListenReducer.start()
        assertEquals(OfficialListenPhase.REQUESTING, started.phase)
        assertNull(started.audioUrl)
        assertNull(started.failure)
        assertEquals(OfficialListenPhase.IDLE, OfficialListenState().phase)
    }

    @Test
    fun listenReadyWhenPlayable() {
        val ready = OfficialListenReducer.finish(
            OfficialOutcome.Success(
                OfficialListenArticle(
                    ok = true,
                    fallbackTts = false,
                    audioUrl = "https://cdn/audio.mp3",
                    title = "标题",
                ),
            ),
        )
        assertEquals(OfficialListenPhase.READY, ready.phase)
        assertEquals("https://cdn/audio.mp3", ready.audioUrl)
        assertEquals("标题", ready.title)
        assertNull(ready.failure)
    }

    @Test
    fun listenFallbackTts() {
        val fallback = OfficialListenReducer.finish(
            OfficialOutcome.Success(
                OfficialListenArticle(ok = true, fallbackTts = true, audioUrl = "https://cdn/audio.mp3"),
            ),
        )
        assertEquals(OfficialListenPhase.FALLBACK_TTS, fallback.phase)
        assertNull(fallback.audioUrl)
        assertNull(fallback.failure)
    }

    @Test
    fun listenUnavailableWhenNeither() {
        val unavailable = OfficialListenReducer.finish(
            OfficialOutcome.Success(OfficialListenArticle(ok = false, fallbackTts = false)),
        )
        assertEquals(OfficialListenPhase.FAILED, unavailable.phase)
        assertEquals(OfficialOutcome.CODE_LISTEN_UNAVAILABLE, unavailable.failure?.code)
    }

    @Test
    fun listenFailureCarriesCode() {
        val failed = OfficialListenReducer.finish(OfficialOutcome.Failure(OfficialFailure("cancelled")))
        assertEquals(OfficialListenPhase.FAILED, failed.phase)
        assertEquals("cancelled", failed.failure?.code)
        assertNull(failed.audioUrl)
    }

    @Test
    fun listenRejectsNonWebAudioUrl() {
        val failed = OfficialListenReducer.finish(
            OfficialOutcome.Success(
                OfficialListenArticle(ok = true, fallbackTts = false, audioUrl = "weixin://audio"),
            ),
        )
        assertEquals(OfficialListenPhase.FAILED, failed.phase)
        assertEquals(OfficialOutcome.CODE_LISTEN_UNAVAILABLE, failed.failure?.code)
    }
}
