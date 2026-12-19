package dev.agentwechat.litetalk.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「正在输入」支持判定 + 节流/空闲停止状态机的确定性测试。 */
class TypingIndicatorControllerTest {
    private class FakeScheduler {
        var now = 0L
        private val tasks = mutableListOf<Task>()

        private data class Task(val at: Long, val action: () -> Unit, var cancelled: Boolean = false)

        fun schedule(delayMs: Long, action: () -> Unit): Cancellable {
            val task = Task(now + delayMs, action)
            tasks += task
            return Cancellable { task.cancelled = true }
        }

        fun advance(ms: Long) {
            now += ms
            while (true) {
                val due = tasks.filter { !it.cancelled && it.at <= now }.minByOrNull { it.at } ?: break
                due.cancelled = true
                due.action()
            }
        }
    }

    @Test
    fun typingOnlyAllowedForPersonalDirectThreads() {
        assertTrue(isTypingSupportedThread("wxid_peer", "wxid_me"))
        assertFalse(isTypingSupportedThread("wxid_me", "wxid_me"))
        assertFalse(isTypingSupportedThread("12345@chatroom", "wxid_me"))
        assertFalse(isTypingSupportedThread("gh_123", "wxid_me"))
        assertFalse(isTypingSupportedThread("filehelper", "wxid_me"))
        assertFalse(isTypingSupportedThread("wxid bad", "wxid_me"))
        assertFalse(isTypingSupportedThread("", "wxid_me"))
        assertFalse(isTypingSupportedThread(null, "wxid_me"))
        assertFalse(isTypingSupportedThread("wxid_" + "a".repeat(252), "wxid_me"))
    }

    @Test
    fun typingSendsAndThrottlesWithinFiveSeconds() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<Pair<String, Boolean>>()
        val controller = TypingIndicatorController(
            send = { thread, active -> sent += thread to active },
            now = { scheduler.now },
            schedule = scheduler::schedule,
        )
        controller.updateContext("acc", "wxid_peer", "acc", true)

        controller.onDraftInput("a")
        assertEquals(listOf("wxid_peer" to true), sent)

        scheduler.advance(4_999)
        controller.onDraftInput("ab")
        assertEquals(1, sent.size) // 5 秒窗口内不重发

        scheduler.advance(1)
        controller.onDraftInput("abc")
        assertEquals(listOf("wxid_peer" to true, "wxid_peer" to true), sent)
    }

    @Test
    fun idleTimerStopsAfterSixSecondsAndRefreshesOnInput() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<Pair<String, Boolean>>()
        val controller = TypingIndicatorController(
            send = { thread, active -> sent += thread to active },
            now = { scheduler.now },
            schedule = scheduler::schedule,
        )
        controller.updateContext("acc", "wxid_peer", "acc", true)
        controller.onDraftInput("a")
        scheduler.advance(5_999)
        assertEquals(1, sent.size)

        controller.onDraftInput("ab") // 节流窗口已过再次发出 typing，并重置空闲计时
        assertEquals(2, sent.size)
        scheduler.advance(5_999)
        assertEquals(2, sent.size)
        scheduler.advance(1)
        assertEquals(listOf("wxid_peer" to true, "wxid_peer" to true, "wxid_peer" to false), sent)
        scheduler.advance(60_000)
        assertEquals(3, sent.size)
    }

    @Test
    fun blankInputStopsAndCancelsIdleTimer() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<Pair<String, Boolean>>()
        val controller = TypingIndicatorController(
            send = { thread, active -> sent += thread to active },
            now = { scheduler.now },
            schedule = scheduler::schedule,
        )
        controller.updateContext("acc", "wxid_peer", "acc", true)
        controller.onDraftInput(" ")
        assertEquals(0, sent.size) // 没有活动目标时不发 stop

        controller.onDraftInput("x")
        controller.onDraftInput("   ")
        assertEquals(listOf("wxid_peer" to true, "wxid_peer" to false), sent)
        scheduler.advance(60_000)
        assertEquals(2, sent.size)
    }

    @Test
    fun changingThreadOrAccountStopsPreviousTarget() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<Pair<String, Boolean>>()
        val controller = TypingIndicatorController(
            send = { thread, active -> sent += thread to active },
            now = { scheduler.now },
            schedule = scheduler::schedule,
        )
        controller.updateContext("acc", "wxid_peer", "acc", true)
        controller.onDraftInput("a")
        controller.updateContext("acc", "wxid_other", "acc", true)
        assertEquals(listOf("wxid_peer" to true, "wxid_peer" to false), sent)

        controller.onDraftInput("b")
        controller.updateContext("acc2", "wxid_other", "acc2", true)
        assertEquals(
            listOf("wxid_peer" to true, "wxid_peer" to false, "wxid_other" to true, "wxid_other" to false),
            sent,
        )
        scheduler.advance(60_000)
        assertEquals(4, sent.size)
    }

    @Test
    fun unsupportedOrDisabledThreadDoesNotSendAndDisablingStops() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<Pair<String, Boolean>>()
        val controller = TypingIndicatorController(
            send = { thread, active -> sent += thread to active },
            now = { scheduler.now },
            schedule = scheduler::schedule,
        )
        controller.updateContext("acc", "12345@chatroom", "acc", true)
        controller.onDraftInput("a")
        assertTrue(sent.isEmpty())

        controller.updateContext("acc", "wxid_peer", "acc", false)
        controller.onDraftInput("a")
        assertTrue(sent.isEmpty())

        controller.updateContext("acc", "wxid_peer", "acc", true)
        controller.onDraftInput("a")
        assertEquals(listOf("wxid_peer" to true), sent)
        controller.updateContext("acc", "wxid_peer", "acc", false)
        assertEquals(listOf("wxid_peer" to true, "wxid_peer" to false), sent)
    }

    @Test
    fun sentTextSkipsStopWhileNonTextSendsStop() {
        val scheduler = FakeScheduler()
        val sent = mutableListOf<Pair<String, Boolean>>()
        val controller = TypingIndicatorController(
            send = { thread, active -> sent += thread to active },
            now = { scheduler.now },
            schedule = scheduler::schedule,
        )
        controller.updateContext("acc", "wxid_peer", "acc", true)
        controller.onDraftInput("hi")
        controller.onMessageSent(sentText = true)
        assertEquals(listOf("wxid_peer" to true), sent)
        scheduler.advance(60_000)
        assertEquals(1, sent.size) // 空闲定时器已取消

        controller.onDraftInput("again")
        assertEquals(2, sent.size) // 发送后节流重置，马上可以再发
        controller.onMessageSent(sentText = false)
        assertEquals(
            listOf("wxid_peer" to true, "wxid_peer" to true, "wxid_peer" to false),
            sent,
        )
    }

    @Test
    fun sendFailureIsSwallowedAndDisposeStops() {
        val scheduler = FakeScheduler()
        var attempts = 0
        val controller = TypingIndicatorController(
            send = { _, _ ->
                attempts += 1
                error("network down")
            },
            now = { scheduler.now },
            schedule = scheduler::schedule,
        )
        controller.updateContext("acc", "wxid_peer", "acc", true)
        controller.onDraftInput("a")
        controller.dispose()
        assertEquals(2, attempts) // typing + stop 各尝试一次，异常均被吞掉
    }
}
