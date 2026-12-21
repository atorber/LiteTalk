package dev.agentwechat.litetalk.status

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** mobileFeature 信封与 text_status_* 回执解析测试。 */
class StatusResponsesTest {
    private fun <T> ok(outcome: TextStatusOutcome<T>): T {
        assertTrue("expected Success, got " + outcome, outcome is TextStatusOutcome.Success)
        return (outcome as TextStatusOutcome.Success).value
    }

    private fun failure(outcome: TextStatusOutcome<*>): TextStatusFailure {
        assertTrue("expected Failure, got " + outcome, outcome is TextStatusOutcome.Failure)
        return (outcome as TextStatusOutcome.Failure).failure
    }

    private fun envelope(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    private fun icon(id: String = "1010", label: String = "美滋滋", group: String = "心情") =
        JSONObject().put("iconId", id).put("label", label).put("groupName", group)

    private fun history(
        id: String = "h1",
        iconId: String = "1010",
        description: String = "今天很开心",
        topicTitle: String? = "美滋滋",
        createTime: Long = 1_700_000_000L,
        likedCount: Int = 3,
    ): JSONObject = JSONObject()
        .put("statusId", id)
        .put("iconId", iconId)
        .put("description", description)
        .put("topicTitle", topicTitle)
        .put("createTime", createTime)
        .put("likedCount", likedCount)

    private fun textStatusReply(icons: JSONArray = JSONArray(), histories: JSONArray = JSONArray()) =
        envelope(JSONObject().put("textStatus", JSONObject().put("icons", icons).put("histories", histories)))

    @Test
    fun envelopeSuccessReturnsMobileFeatureObject() {
        val value = JSONObject().put("inner", 1)
        val payload = ok(StatusResponses.envelope(envelope(value)))
        assertEquals(setOf("inner"), payload.keys().asSequence().toSet())
        assertEquals(1, payload.getInt("inner"))
    }

    @Test
    fun envelopeErrorCarriesCode() {
        val f = failure(StatusResponses.envelope(JSONObject().put("kind", "error").put("error", "busy")))
        assertEquals("busy", f.code)
    }

    @Test
    fun envelopeErrorWithoutCodeIsUnknown() {
        assertEquals(TextStatusOutcome.CODE_UNKNOWN, failure(StatusResponses.envelope(JSONObject().put("kind", "error"))).code)
    }

    @Test
    fun missingKindIsMalformed() {
        assertEquals(TextStatusOutcome.CODE_MALFORMED, failure(StatusResponses.envelope(JSONObject())).code)
        assertEquals(
            TextStatusOutcome.CODE_MALFORMED,
            failure(StatusResponses.envelope(JSONObject().put("kind", JSONObject.NULL))).code,
        )
    }

    @Test
    fun unknownKindIsUnexpectedKind() {
        assertEquals(
            TextStatusOutcome.CODE_UNEXPECTED_KIND,
            failure(StatusResponses.envelope(JSONObject().put("kind", "somethingElse"))).code,
        )
    }

    @Test
    fun mobileFeatureKindWithoutObjectIsMalformed() {
        val reply = JSONObject().put("kind", "mobileFeature").put("mobileFeature", "oops")
        assertEquals(TextStatusOutcome.CODE_MALFORMED, failure(StatusResponses.envelope(reply)).code)
        val missing = JSONObject().put("kind", "mobileFeature")
        assertEquals(TextStatusOutcome.CODE_MALFORMED, failure(StatusResponses.envelope(missing)).code)
    }

    @Test
    fun textStatusParsesIconsHistoriesAndPublishedId() {
        val icons = JSONArray().put(icon())
        val histories = JSONArray().put(history())
        val reply = textStatusReply(icons, histories)
        reply.getJSONObject("mobileFeature").getJSONObject("textStatus").put("publishedStatusId", "new-1")
        val value = ok(StatusResponses.textStatus(reply))
        assertEquals(1, value.icons.size)
        assertEquals(TextStatusIcon("1010", "美滋滋", "心情"), value.icons[0])
        assertEquals(1, value.histories.size)
        val record = value.histories[0]
        assertEquals("h1", record.statusId)
        assertEquals("1010", record.iconId)
        assertEquals("美滋滋", record.topicTitle)
        assertEquals("今天很开心", record.description)
        assertEquals(1_700_000_000L, record.createTime)
        assertEquals(3, record.likedCount)
        assertEquals("new-1", value.publishedStatusId)
    }

    @Test
    fun textStatusDefaultsOptionalHistoryFields() {
        val raw = JSONObject().put("statusId", "h1").put("iconId", "1010").put("description", "x")
        val value = ok(StatusResponses.textStatus(textStatusReply(histories = JSONArray().put(raw))))
        val record = value.histories.single()
        assertNull(record.topicTitle)
        assertEquals(0L, record.createTime)
        assertEquals(0, record.likedCount)
        assertNull(value.publishedStatusId)
    }

    @Test
    fun textStatusSkipsMalformedRowsButKeepsValidOnes() {
        val icons = JSONArray()
            .put(icon(id = "ok"))
            .put(JSONObject().put("iconId", "bad-no-label"))
            .put("not-an-object")
            .put(icon(id = "ok2"))
        val histories = JSONArray()
            .put(history(id = "good"))
            .put(JSONObject().put("statusId", "bad-no-description").put("iconId", "x"))
            .put(JSONObject().put("statusId", "bad-no-icon").put("description", "x"))
            .put("not-an-object")
        val value = ok(StatusResponses.textStatus(textStatusReply(icons, histories)))
        assertEquals(listOf("ok", "ok2"), value.icons.map { it.iconId })
        assertEquals(listOf("good"), value.histories.map { it.statusId })
    }

    @Test
    fun textStatusRequiresTextStatusRootAndArrays() {
        assertEquals(TextStatusOutcome.CODE_MALFORMED, failure(StatusResponses.textStatus(envelope(JSONObject()))).code)
        val noIcons = envelope(JSONObject().put("textStatus", JSONObject().put("histories", JSONArray())))
        assertEquals(TextStatusOutcome.CODE_MALFORMED, failure(StatusResponses.textStatus(noIcons)).code)
        val noHistories = envelope(JSONObject().put("textStatus", JSONObject().put("icons", JSONArray())))
        assertEquals(TextStatusOutcome.CODE_MALFORMED, failure(StatusResponses.textStatus(noHistories)).code)
        val wrongType = envelope(JSONObject().put("textStatus", JSONObject().put("icons", "x").put("histories", JSONArray())))
        assertEquals(TextStatusOutcome.CODE_MALFORMED, failure(StatusResponses.textStatus(wrongType)).code)
    }

    @Test
    fun textStatusPropagatesErrorEnvelope() {
        val reply = JSONObject().put("kind", "error").put("error", "invalid_state")
        assertEquals("invalid_state", failure(StatusResponses.textStatus(reply)).code)
    }

    @Test
    fun friendTextStatusesParsesRequiredAndOptionalFields() {
        val full = JSONObject()
            .put("username", "wxid_a")
            .put("statusId", "s1")
            .put("iconId", "1010")
            .put("topicTitle", "美滋滋")
            .put("description", "hi")
            .put("createTime", 10L)
            .put("expireTime", 20L)
        val minimal = JSONObject()
            .put("username", "wxid_b")
            .put("statusId", "s2")
            .put("iconId", "1011")
            .put("description", "yo")
        val payload = JSONObject().put("friendTextStatuses", JSONArray().put(full).put(minimal))
        val value = ok(StatusResponses.friendTextStatuses(envelope(payload)))
        assertEquals(2, value.size)
        assertEquals(FriendTextStatus("wxid_a", "s1", "1010", "美滋滋", "hi", 10L, 20L), value[0])
        val b = value[1]
        assertNull(b.topicTitle)
        assertEquals(0L, b.createTime)
        assertEquals(0L, b.expireTime)
    }

    @Test
    fun friendTextStatusesSkipsBadRowsAndRejectsMissingArray() {
        val bad = JSONObject().put("username", "x").put("iconId", "i").put("description", "d")
        val good = JSONObject().put("username", "u").put("statusId", "s").put("iconId", "i").put("description", "d")
        val arr = JSONArray().put(bad).put(good).put("oops")
        val payload = JSONObject().put("friendTextStatuses", arr)
        assertEquals(listOf("u"), ok(StatusResponses.friendTextStatuses(envelope(payload))).map { it.username })
        assertEquals(
            TextStatusOutcome.CODE_MALFORMED,
            failure(StatusResponses.friendTextStatuses(envelope(JSONObject()))).code,
        )
        val err = JSONObject().put("kind", "error").put("error", "busy")
        assertEquals("busy", failure(StatusResponses.friendTextStatuses(err)).code)
    }

    @Test
    fun socialParsesCountsLikedsAndLikedFlag() {
        val likeds = JSONArray()
            .put(
                JSONObject()
                    .put("nickname", "小明")
                    .put("headImgUrl", "https://img")
                    .put("hashUsername", "h1")
                    .put("createTime", 123L),
            )
            .put(JSONObject().put("nickname", "小红"))
            .put(JSONObject().put("hashUsername", "no-nickname"))
        val src = JSONObject()
            .put("likedCount", 5)
            .put("liveMemberCount", 2)
            .put("referencedCount", 1)
            .put("likeds", likeds)
            .put("liked", true)
        val value = ok(StatusResponses.social(envelope(JSONObject().put("textStatusSocial", src))))
        assertEquals(5, value.likedCount)
        assertEquals(2, value.liveMemberCount)
        assertEquals(1, value.referencedCount)
        assertEquals(true, value.liked)
        assertEquals(2, value.likeds.size)
        assertEquals(TextStatusLikedUser("小明", "https://img", "h1", 123L), value.likeds[0])
        assertEquals(TextStatusLikedUser("小红", null, "", 0L), value.likeds[1])
    }

    @Test
    fun socialDefaultsMissingFieldsAndAcceptsFalseLiked() {
        val src = JSONObject().put("liked", false)
        val value = ok(StatusResponses.social(envelope(JSONObject().put("textStatusSocial", src))))
        assertEquals(0, value.likedCount)
        assertEquals(0, value.liveMemberCount)
        assertEquals(0, value.referencedCount)
        assertEquals(emptyList<TextStatusLikedUser>(), value.likeds)
        assertEquals(false, value.liked)
    }

    @Test
    fun socialRequiresTextStatusSocialObjectAndPropagatesError() {
        assertEquals(
            TextStatusOutcome.CODE_MALFORMED,
            failure(StatusResponses.social(envelope(JSONObject()))).code,
        )
        val err = JSONObject().put("kind", "error").put("error", "missing_status_id")
        assertEquals("missing_status_id", failure(StatusResponses.social(err)).code)
    }

    @Test
    fun ownTextStatusParsesSnapshot() {
        val snapshot = JSONObject()
            .put("statusId", "own-1")
            .put("iconId", "1010")
            .put("topicTitle", "美滋滋")
            .put("description", "hi")
            .put("createTime", 100L)
            .put("expireTime", 86400L)
        val payload = JSONObject().put(
            "ownProfile",
            JSONObject().put("username", "me").put("textStatusId", "own-1").put("textStatus", snapshot),
        )
        val value = ok(StatusResponses.ownTextStatus(envelope(payload)))
        assertEquals("own-1", value.textStatusId)
        assertEquals(
            TextStatusSnapshot("own-1", "1010", "美滋滋", "hi", 100L, 86400L),
            value.textStatus,
        )
    }

    @Test
    fun ownTextStatusAllowsMissingOrNullSnapshot() {
        val empty = envelope(JSONObject().put("ownProfile", JSONObject().put("username", "me")))
        val parsed = ok(StatusResponses.ownTextStatus(empty))
        assertNull(parsed.textStatusId)
        assertNull(parsed.textStatus)

        val nullSnap = JSONObject().put(
            "ownProfile",
            JSONObject().put("textStatusId", "own-2").put("textStatus", JSONObject.NULL),
        )
        val parsedNull = ok(StatusResponses.ownTextStatus(envelope(nullSnap)))
        assertEquals("own-2", parsedNull.textStatusId)
        assertNull(parsedNull.textStatus)
    }

    @Test
    fun ownTextStatusMalformedSnapshotOrMissingProfileIsMalformed() {
        val badSnap = JSONObject().put(
            "ownProfile",
            JSONObject().put("textStatus", JSONObject().put("iconId", "x").put("description", "d")),
        )
        assertEquals(TextStatusOutcome.CODE_MALFORMED, failure(StatusResponses.ownTextStatus(envelope(badSnap))).code)
        assertEquals(
            TextStatusOutcome.CODE_MALFORMED,
            failure(StatusResponses.ownTextStatus(envelope(JSONObject()))).code,
        )
        val badType = JSONObject().put("ownProfile", JSONObject().put("textStatus", "not-object"))
        assertEquals(TextStatusOutcome.CODE_MALFORMED, failure(StatusResponses.ownTextStatus(envelope(badType))).code)
    }

    @Test
    fun ownTextStatusPropagatesErrorKind() {
        val err = JSONObject().put("kind", "error").put("error", "invalid_page")
        assertEquals("invalid_page", failure(StatusResponses.ownTextStatus(err)).code)
    }

    @Test
    fun outcomeFailureHasNoValueAccessorOnlyFailure() {
        val outcome: TextStatusOutcome<TextStatusReply> = TextStatusOutcome.Failure(TextStatusFailure("busy"))
        try {
            @Suppress("UNCHECKED_CAST")
            (outcome as TextStatusOutcome.Success).value
            fail("should not be Success")
        } catch (_: ClassCastException) {
            // expected
        }
    }
}
