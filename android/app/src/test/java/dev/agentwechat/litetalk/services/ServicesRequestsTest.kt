package dev.agentwechat.litetalk.services

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Request shape tests: exact Rust snake_case params, mobile_feature envelope only. */
class ServicesRequestsTest {
    private fun keysOf(json: JSONObject): Set<String> = json.keys().asSequence().toSet()

    private fun envelopeKeys(request: JSONObject): JSONObject {
        assertEquals(setOf("action", "feature", "params"), keysOf(request))
        assertEquals("mobile_feature", request.getString("action"))
        assertFalse(request.has("generation"))
        assertFalse(request.has("account"))
        val params = request.getJSONObject("params")
        assertFalse(params.has("generation"))
        assertFalse(params.has("account"))
        return params
    }

    @Test
    fun redPacketCoversUsesLightToolAction() {
        val request = ServicesRequests.redPacketCovers()
        val params = envelopeKeys(request)
        assertEquals("light_tool_action", request.getString("feature"))
        assertEquals(setOf("op"), keysOf(params))
        assertEquals("redpacket_covers", params.getString("op"))
    }

    @Test
    fun redPacketStoryCarriesText() {
        val request = ServicesRequests.redPacketStory("packet-9")
        val params = envelopeKeys(request)
        assertEquals("light_tool_action", request.getString("feature"))
        assertEquals(setOf("op", "text"), keysOf(params))
        assertEquals("redpacket_story", params.getString("op"))
        assertEquals("packet-9", params.getString("text"))
    }

    @Test
    fun subscribeMsgGetAndSetShapes() {
        val get = ServicesRequests.subscribeMsgGet("gh_abc")
        val getParams = envelopeKeys(get)
        assertEquals("subscribe_msg_action", get.getString("feature"))
        assertEquals(setOf("action", "biz_username"), keysOf(getParams))
        assertEquals("get", getParams.getString("action"))
        assertEquals("gh_abc", getParams.getString("biz_username"))

        val setOpen = ServicesRequests.subscribeMsgSet("gh_abc", true)
        val setOpenParams = envelopeKeys(setOpen)
        assertEquals("subscribe_msg_action", setOpen.getString("feature"))
        assertEquals(setOf("action", "biz_username", "is_open"), keysOf(setOpenParams))
        assertEquals("set", setOpenParams.getString("action"))
        assertTrue(setOpenParams.getBoolean("is_open"))
        assertEquals("gh_abc", setOpenParams.getString("biz_username"))

        val setClosed = ServicesRequests.subscribeMsgSet("x@app", false)
        assertFalse(setClosed.getJSONObject("params").getBoolean("is_open"))
    }

    @Test
    fun invoiceListAndDeleteShapes() {
        val list = ServicesRequests.invoiceList()
        val listParams = envelopeKeys(list)
        assertEquals("invoice_title_action", list.getString("feature"))
        assertEquals(setOf("action"), keysOf(listParams))
        assertEquals("list", listParams.getString("action"))

        val delete = ServicesRequests.invoiceDelete(123456789L)
        val deleteParams = envelopeKeys(delete)
        assertEquals("invoice_title_action", delete.getString("feature"))
        assertEquals(setOf("action", "group_id"), keysOf(deleteParams))
        assertEquals("delete", deleteParams.getString("action"))
        assertEquals(123456789L, deleteParams.getLong("group_id"))
    }

    @Test
    fun invoiceSaveNormalizesAndBlanksLocalId() {
        val item = InvoiceTitle(
            id = 1_100_000_000L,
            titleType = "personal",
            title = "  张三  ",
            taxNumber = "   ",
            companyAddress = "  Address ",
            telephone = " 021 ",
            bankName = " Bank ",
            bankAccount = " 123 ",
            email = " a@b.com ",
        )
        val request = ServicesRequests.invoiceSave(item)
        val params = envelopeKeys(request)
        assertEquals("invoice_title_action", request.getString("feature"))
        assertEquals(setOf("action", "item"), keysOf(params))
        assertEquals("save", params.getString("action"))
        val saved = params.getJSONObject("item")
        assertEquals(
            setOf("id", "titleType", "title", "taxNumber", "companyAddress", "telephone", "bankName", "bankAccount", "email"),
            keysOf(saved),
        )
        assertEquals(0L, saved.getLong("id"))
        assertEquals("1", saved.getString("titleType"))
        assertEquals("张三", saved.getString("title"))
        assertEquals("", saved.getString("taxNumber"))
        assertEquals("Address", saved.getString("companyAddress"))
        assertEquals("021", saved.getString("telephone"))
        assertEquals("Bank", saved.getString("bankName"))
        assertEquals("123", saved.getString("bankAccount"))
        assertEquals("a@b.com", saved.getString("email"))
    }

    @Test
    fun invoiceSaveKeepsCloudIdAndMapsUnitType() {
        val item = InvoiceTitle(id = 42L, titleType = "weird", title = " ACME ", taxNumber = " TAX ")
        val saved = ServicesRequests.invoiceSave(item).getJSONObject("params").getJSONObject("item")
        assertEquals(42L, saved.getLong("id"))
        assertEquals("0", saved.getString("titleType"))
        assertEquals("ACME", saved.getString("title"))
        assertEquals("TAX", saved.getString("taxNumber"))
    }
}
