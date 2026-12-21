package dev.agentwechat.litetalk.calls

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CallNoticesTest {

    private fun event(
        id: String,
        kind: String,
        caller: String? = "peer",
        expiresAt: Long = 530,
        extra: JSONObject.() -> Unit = {},
    ): JSONObject {
        val value = JSONObject().put("id", id).put("kind", kind).put("expiresAt", expiresAt)
        if (caller != null) value.put("caller", caller)
        value.extra()
        return value
    }

    @Test
    fun voiceNoticeTakesOverWhenIdle() {
        val notices = CallNotices()
        val ringtone = notices.apply(
            JSONArray().put(event("a".repeat(64), "voice") { put("canDecline", true) }),
            nowSeconds = 500,
        )
        assertNotNull(ringtone)
        assertEquals("a".repeat(64), notices.state().active!!.id)
        assertTrue(notices.state().active!!.canAnswer)
    }

    @Test
    fun conferenceNoticeRequiresValidRoom() {
        val notices = CallNotices()
        val bad = event("b".repeat(64), "conference") { put("groupId", "no-room") }
        assertNull(notices.apply(JSONArray().put(bad), nowSeconds = 500))
        val good = event("c".repeat(64), "conference") {
            put("groupId", "room@chatroom")
            put("canJoin", true)
        }
        assertNotNull(notices.apply(JSONArray().put(good), nowSeconds = 500))
        assertEquals("room@chatroom", notices.state().conferences.first().groupId)
    }

    @Test
    fun cancelledClearsMatchingDirectNotice() {
        val notices = CallNotices()
        notices.apply(JSONArray().put(event("d".repeat(64), "voice")), nowSeconds = 500)
        notices.apply(JSONArray().put(event("d".repeat(64), "cancelled", caller = null)), nowSeconds = 500)
        assertNull(notices.state().active)
    }

    @Test
    fun secondVoiceIsIgnoredWhileActive() {
        val notices = CallNotices()
        notices.apply(JSONArray().put(event("e".repeat(64), "voice")), nowSeconds = 500)
        val ringtone = notices.apply(JSONArray().put(event("f".repeat(64), "voice")), nowSeconds = 500)
        assertNull(ringtone)
        assertEquals("e".repeat(64), notices.state().active!!.id)
    }

    @Test
    fun expiredNoticeIsDropped() {
        val notices = CallNotices()
        notices.apply(JSONArray().put(event("g".repeat(64), "voice", expiresAt = 560)), nowSeconds = 500)
        notices.expire(nowSeconds = 600)
        assertNull(notices.state().active)
    }

    @Test
    fun consumedNoticeNeverReturns() {
        val notices = CallNotices()
        notices.apply(JSONArray().put(event("h".repeat(64), "voice")), nowSeconds = 500)
        notices.hide("h".repeat(64))
        val again = notices.apply(JSONArray().put(event("h".repeat(64), "voice")), nowSeconds = 500)
        assertNull(again)
        assertNull(notices.state().active)
    }

    @Test
    fun validRoomAndCallerRules() {
        assertTrue(CallNotices.validRoom("room@chatroom"))
        assertFalse(CallNotices.validRoom("room"))
        assertFalse(CallNotices.validRoom(""))
        assertTrue(CallNotices.validCaller("peer"))
        assertFalse(CallNotices.validCaller(""))
        assertFalse(CallNotices.validCaller("a".repeat(129)))
    }
}