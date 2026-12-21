package dev.agentwechat.litetalk.services

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServicesResponsesTest {
    private fun feature(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    private fun <T> requireOk(result: ServicesResult<T>): T = when (result) {
        is ServicesResult.Ok -> result.value
        is ServicesResult.Error -> throw AssertionError("expected Ok, got Error(" + result.message + ")")
    }

    private fun requireError(result: ServicesResult<*>): String = when (result) {
        is ServicesResult.Error -> result.message
        is ServicesResult.Ok -> throw AssertionError("expected Error, got Ok")
    }

    @Test
    fun envelopeAcceptsMobileFeatureAndError() {
        val ok = ServicesResponses.envelope(feature(JSONObject().put("x", 1)))
        assertEquals(1, requireOk(ok).getInt("x"))
        assertEquals("boom", requireError(ServicesResponses.envelope(JSONObject().put("kind", "error").put("error", "boom"))))
        assertEquals(
            ServicesResponses.ERROR_MALFORMED,
            requireError(ServicesResponses.envelope(JSONObject().put("kind", "error").put("error", "  "))),
        )
        assertEquals(ServicesResponses.ERROR_UNEXPECTED_KIND, requireError(ServicesResponses.envelope(JSONObject().put("kind", "other"))))
        assertEquals(ServicesResponses.ERROR_UNEXPECTED_KIND, requireError(ServicesResponses.envelope(JSONObject())))
        assertEquals(
            ServicesResponses.ERROR_MALFORMED,
            requireError(ServicesResponses.envelope(JSONObject().put("kind", "mobileFeature"))),
        )
        assertEquals("err", ServicesResponses.errorText(JSONObject().put("error", "err")))
        assertEquals(ServicesResponses.ERROR_MALFORMED, ServicesResponses.errorText(JSONObject()))
    }

    @Test
    fun redPacketCoversParsesFieldsAndDropsBlankCoverIds() {
        val covers = JSONArray()
            .put(
                JSONObject()
                    .put("coverId", " c1 ")
                    .put("title", "红包一")
                    .put("thumbUrl", "https://img/1.png")
                    .put("receiveUrl", "https://open/1")
                    .put("remain", 3)
                    .put("packetId", "p1")
                    .put("buttonText", "领取"),
            )
            .put(JSONObject().put("title", "no id"))
            .put(JSONObject().put("coverId", "   "))
            .put("garbage")
            .put(JSONObject().put("coverId", "c2").put("remain", "not-a-number"))
        val parsed = requireOk(ServicesResponses.redPacketCovers(feature(JSONObject().put("lightTool", JSONObject().put("covers", covers)))))
        assertEquals(2, parsed.size)
        assertEquals(
            RedPacketCover(
                coverId = "c1",
                title = "红包一",
                thumbUrl = "https://img/1.png",
                receiveUrl = "https://open/1",
                remain = 3,
                packetId = "p1",
                buttonText = "领取",
            ),
            parsed[0],
        )
        assertEquals("c2", parsed[1].coverId)
        assertEquals(0, parsed[1].remain)
        assertNull(parsed[1].title.takeIf { it.isNotEmpty() })
        assertNull(parsed[1].packetId)
        assertNull(parsed[1].buttonText)
    }

    @Test
    fun redPacketCoversEmptyOrMissingArrayIsEmptyButMissingLightToolMalformed() {
        val empty = requireOk(ServicesResponses.redPacketCovers(feature(JSONObject().put("lightTool", JSONObject()))))
        assertTrue(empty.isEmpty())
        val emptyArray = requireOk(
            ServicesResponses.redPacketCovers(feature(JSONObject().put("lightTool", JSONObject().put("covers", JSONArray())))),
        )
        assertTrue(emptyArray.isEmpty())
        assertEquals(
            ServicesResponses.ERROR_MALFORMED,
            requireError(ServicesResponses.redPacketCovers(feature(JSONObject()))),
        )
        assertEquals(
            "server error",
            requireError(ServicesResponses.redPacketCovers(JSONObject().put("kind", "error").put("error", "server error"))),
        )
    }

    @Test
    fun redPacketStoryParsesAllFieldsAndFiltersBlankMediaUrls() {
        val story = JSONObject()
            .put("title", "封面故事")
            .put("logoUrl", "https://img/logo.png")
            .put("description", "描述")
            .put("corpName", "公司")
            .put("packetId", "p1")
            .put("actionButtonText", "去看看")
            .put("actionUrl", "https://a")
            .put("sameReceiveLink", "https://b")
            .put("mediaUrls", JSONArray().put("https://img/1").put("  ").put(7).put("https://img/2"))
        val parsed = requireOk(ServicesResponses.redPacketStory(feature(JSONObject().put("lightTool", JSONObject().put("story", story)))))
        assertEquals("封面故事", parsed?.title)
        assertEquals("https://img/logo.png", parsed?.logoUrl)
        assertEquals("描述", parsed?.description)
        assertEquals("公司", parsed?.corpName)
        assertEquals("p1", parsed?.packetId)
        assertEquals("去看看", parsed?.actionButtonText)
        assertEquals("https://a", parsed?.actionUrl)
        assertEquals("https://b", parsed?.sameReceiveLink)
        assertEquals(listOf("https://img/1", "https://img/2"), parsed?.mediaUrls)
    }

    @Test
    fun redPacketStoryNullAndMissingPayload() {
        assertNull(requireOk(ServicesResponses.redPacketStory(feature(JSONObject().put("lightTool", JSONObject().put("story", JSONObject.NULL))))))
        assertNull(requireOk(ServicesResponses.redPacketStory(feature(JSONObject().put("lightTool", JSONObject())))))
        assertEquals(
            ServicesResponses.ERROR_MALFORMED,
            requireError(ServicesResponses.redPacketStory(feature(JSONObject()))),
        )
    }

    @Test
    fun invoiceTitlesParsesReplyAndDefaultsMissingOk() {
        val item = JSONObject()
            .put("id", 77)
            .put("titleType", "1")
            .put("title", "张三")
            .put("taxNumber", "T1")
            .put("email", "a@b.com")
        val payload = JSONObject()
            .put("ok", true)
            .put("items", JSONArray().put(item))
            .put("rawJson", "raw")
            .put("detail", "detail")
        val reply = requireOk(ServicesResponses.invoiceTitles(feature(JSONObject().put("invoiceTitle", payload))))
        assertTrue(reply.ok)
        assertEquals("raw", reply.rawJson)
        assertEquals("detail", reply.detail)
        assertEquals(1, reply.items.size)
        assertEquals(77L, reply.items[0].id)
        assertEquals("1", reply.items[0].titleType)
        assertEquals("张三", reply.items[0].title)
        assertEquals("T1", reply.items[0].taxNumber)
        assertEquals("a@b.com", reply.items[0].email)
        assertEquals("", reply.items[0].companyAddress)

        val defaults = requireOk(ServicesResponses.invoiceTitles(feature(JSONObject().put("invoiceTitle", JSONObject()))))
        assertFalse(defaults.ok)
        assertTrue(defaults.items.isEmpty())
        assertNull(defaults.rawJson)
        assertNull(defaults.detail)
        assertEquals(
            ServicesResponses.ERROR_MALFORMED,
            requireError(ServicesResponses.invoiceTitles(feature(JSONObject()))),
        )
    }

    @Test
    fun subscribeMsgParsesTemplateFlagsAndDefaults() {
        val full = JSONObject()
            .put("templateId", "tpl1")
            .put("title", "模板一")
            .put("settingStatus", 1)
            .put("isOpen", true)
            .put("isBan", false)
        val minimal = JSONObject().put("templateId", "tpl2")
        val payload = JSONObject()
            .put("ok", true)
            .put("isOpen", true)
            .put("notifySwitchStatus", 2)
            .put("items", JSONArray().put(full).put(minimal))
            .put("detail", "x")
        val reply = requireOk(ServicesResponses.subscribeMsg(feature(JSONObject().put("subscribeMsg", payload))))
        assertTrue(reply.ok)
        assertTrue(reply.isOpen)
        assertEquals(2, reply.notifySwitchStatus)
        assertEquals("x", reply.detail)
        assertEquals(2, reply.items.size)
        assertEquals(SubscribeTemplate("tpl1", "模板一", 1, true, false), reply.items[0])
        assertEquals(SubscribeTemplate("tpl2", "", 0, false, false), reply.items[1])

        val defaults = requireOk(ServicesResponses.subscribeMsg(feature(JSONObject().put("subscribeMsg", JSONObject()))))
        assertFalse(defaults.ok)
        assertFalse(defaults.isOpen)
        assertEquals(0, defaults.notifySwitchStatus)
        assertTrue(defaults.items.isEmpty())
        assertEquals(
            ServicesResponses.ERROR_MALFORMED,
            requireError(ServicesResponses.subscribeMsg(feature(JSONObject()))),
        )
    }
}
