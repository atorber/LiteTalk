package dev.agentwechat.litetalk.services

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServicesCodecTest {
    @Test
    fun invoiceTitleJsonRoundTripPreservesEveryField() {
        val item = InvoiceTitle(
            id = 1_699_999_999_999L,
            titleType = "1",
            title = "张三 \"测试\"",
            taxNumber = "TAX001",
            companyAddress = "上海市 某路 1 号",
            telephone = "021-1234",
            bankName = "招商银行",
            bankAccount = "6222 0000",
            email = "a@b.com",
        )
        val json = ServicesCodec.invoiceTitleToJson(item)
        assertEquals(1_699_999_999_999L, json.getLong("id"))
        assertEquals(item, ServicesCodec.invoiceTitleFromJson(json))

        val encoded = ServicesCodec.invoiceTitlesToJson(listOf(item))
        assertEquals(listOf(item), ServicesCodec.invoiceTitlesFromJson(encoded))
    }

    @Test
    fun invoiceTitleFromJsonDefaultsMissingFieldsAndBadJsonIsEmpty() {
        val defaults = ServicesCodec.invoiceTitleFromJson(JSONObject())
        assertEquals(InvoiceTitle(), defaults)
        assertEquals("0", defaults.titleType)
        assertEquals("", defaults.title)
        assertEquals("", defaults.email)

        assertTrue(ServicesCodec.invoiceTitlesFromJson(null).isEmpty())
        assertTrue(ServicesCodec.invoiceTitlesFromJson("").isEmpty())
        assertTrue(ServicesCodec.invoiceTitlesFromJson("not json").isEmpty())
        assertTrue(ServicesCodec.invoiceTitlesFromJson("{}").isEmpty())
        val mixed = JSONArray().put("bad").put(JSONObject().put("title", "ok"))
        assertEquals("ok", ServicesCodec.invoiceTitlesFromJson(mixed.toString()).single().title)
    }

    @Test
    fun stringListCodecTrimsDropsBlanksDistinctAndToleratesBadInput() {
        assertEquals(listOf("a", "b"), ServicesCodec.decodeStringList(ServicesCodec.encodeStringList(listOf(" a ", "", "b", "a", "   ", "b"))))
        assertTrue(ServicesCodec.decodeStringList(null).isEmpty())
        assertTrue(ServicesCodec.decodeStringList("xx").isEmpty())
        assertTrue(ServicesCodec.decodeStringList("{}").isEmpty())
        assertEquals(listOf("x"), ServicesCodec.decodeStringList(JSONArray().put(" x ").put(1).put(JSONObject.NULL).toString()))
        assertEquals("[]", ServicesCodec.encodeStringList(emptyList()))
    }

    @Test
    fun knownSenderCodecSkipsBlankUsernamesAndDefaultsDisplayName() {
        val encoded = JSONArray()
            .put(JSONObject().put("username", " gh_a ").put("displayName", " 账号 "))
            .put(JSONObject().put("username", "   ").put("displayName", "drop"))
            .put(JSONObject().put("username", "gh_b"))
            .put(JSONObject().put("username", "gh_c").put("displayName", "  "))
            .toString()
        assertEquals(
            listOf(
                KnownServiceSender("gh_a", "账号"),
                KnownServiceSender("gh_b", "gh_b"),
                KnownServiceSender("gh_c", "gh_c"),
            ),
            ServicesCodec.knownSendersFromJson(encoded),
        )
        val roundTrip = listOf(KnownServiceSender("u1", "名称"), KnownServiceSender("u2", "Name"))
        assertEquals(roundTrip, ServicesCodec.knownSendersFromJson(ServicesCodec.knownSendersToJson(roundTrip)))
        assertTrue(ServicesCodec.knownSendersFromJson(null).isEmpty())
        assertTrue(ServicesCodec.knownSendersFromJson("nope").isEmpty())
    }

    @Test
    fun servicesJsonHelpersTreatMissingNullAndWrongTypeAsAbsent() {
        val json = JSONObject()
            .put("text", "hi")
            .put("empty", "")
            .put("null", JSONObject.NULL)
            .put("true", true)
            .put("false", "false")
            .put("number", 7)
            .put("boolAsText", "true")
        assertEquals("hi", ServicesJson.stringOrNull(json, "text"))
        assertNull(ServicesJson.stringOrNull(json, "empty"))
        assertNull(ServicesJson.stringOrNull(json, "null"))
        assertNull(ServicesJson.stringOrNull(json, "missing"))
        assertNull(ServicesJson.stringOrNull(json, "number"))
        assertNull(ServicesJson.stringOrNull(null, "text"))
        assertEquals(true, ServicesJson.boolOrNull(json, "true"))
        assertNull(ServicesJson.boolOrNull(json, "false"))
        assertNull(ServicesJson.boolOrNull(json, "boolAsText"))
        assertNull(ServicesJson.boolOrNull(json, "missing"))
        assertEquals(7, ServicesJson.intOrNull(json, "number"))
        assertNull(ServicesJson.intOrNull(json, "text"))
        assertNull(ServicesJson.intOrNull(json, "missing"))
        assertNull(ServicesJson.intOrNull(json, "null"))
        assertTrue(ServicesJson.arrayObjects(null).isEmpty())
        assertEquals(1, ServicesJson.arrayObjects(JSONArray().put("x").put(JSONObject()).put(3)).size)
        assertEquals(listOf("a", "b"), ServicesJson.stringArray(JSONArray().put("a").put(" ").put(5).put("b")))
        assertTrue(ServicesJson.stringArray(null).isEmpty())
    }
}
