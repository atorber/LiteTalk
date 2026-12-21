package dev.agentwechat.litetalk.services

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServicesGatewayTest {
    private fun <T> requireOk(result: ServicesResult<T>): T = when (result) {
        is ServicesResult.Ok -> result.value
        is ServicesResult.Error -> throw AssertionError("expected Ok, got Error(" + result.message + ")")
    }

    private fun requireError(result: ServicesResult<*>): String = when (result) {
        is ServicesResult.Error -> result.message
        is ServicesResult.Ok -> throw AssertionError("expected Error, got Ok")
    }

    private fun genericSuccess(): JSONObject = JSONObject()
        .put("kind", "mobileFeature")
        .put(
            "mobileFeature",
            JSONObject()
                .put("lightTool", JSONObject().put("covers", JSONArray()).put("story", JSONObject.NULL))
                .put("invoiceTitle", JSONObject().put("ok", true).put("items", JSONArray()))
                .put(
                    "subscribeMsg",
                    JSONObject().put("ok", true).put("isOpen", true).put("notifySwitchStatus", 1).put("items", JSONArray()),
                ),
        )

    @Test
    fun everyGatewayMethodSendsItsRequestAndParsesTheReply() = runBlocking {
        val requests = mutableListOf<JSONObject>()
        val call: suspend (JSONObject) -> JSONObject = { request ->
            requests += request
            genericSuccess()
        }
        assertTrue(requireOk(ServicesGateway.redPacketCovers(call)).isEmpty())
        assertNull(requireOk(ServicesGateway.redPacketStory(call, "packet-1")))
        assertTrue(requireOk(ServicesGateway.invoiceTitles(call)).ok)
        assertTrue(requireOk(ServicesGateway.invoiceSave(call, InvoiceTitle(id = 1_000_000_001L, title = " ACME "))).ok)
        assertTrue(requireOk(ServicesGateway.invoiceDelete(call, 42L)).ok)
        assertTrue(requireOk(ServicesGateway.subscribeMsgGet(call, "gh_a")).isOpen)
        assertTrue(requireOk(ServicesGateway.subscribeMsgSet(call, "gh_a", false)).isOpen)

        assertEquals(7, requests.size)
        assertEquals("redpacket_covers", requests[0].getJSONObject("params").getString("op"))
        assertEquals("light_tool_action", requests[0].getString("feature"))
        assertEquals("packet-1", requests[1].getJSONObject("params").getString("text"))
        assertEquals("invoice_title_action", requests[2].getString("feature"))
        assertEquals("list", requests[2].getJSONObject("params").getString("action"))
        assertEquals("save", requests[3].getJSONObject("params").getString("action"))
        assertEquals(0L, requests[3].getJSONObject("params").getJSONObject("item").getLong("id"))
        assertEquals(42L, requests[4].getJSONObject("params").getLong("group_id"))
        assertEquals("get", requests[5].getJSONObject("params").getString("action"))
        assertEquals("gh_a", requests[5].getJSONObject("params").getString("biz_username"))
        assertEquals("set", requests[6].getJSONObject("params").getString("action"))
        assertEquals(false, requests[6].getJSONObject("params").getBoolean("is_open"))
        assertTrue(requests.all { it.getString("action") == "mobile_feature" })
        assertTrue(requests.none { it.has("generation") || it.has("account") })
    }

    @Test
    fun transportFailureBecomesStableSentinel() = runBlocking {
        val result = ServicesGateway.invoke(
            call = { throw IllegalStateException("network down") },
            request = JSONObject(),
            parse = { ServicesResult.Ok(it) },
        )
        assertEquals(ServicesResponses.ERROR_REQUEST_FAILED, requireError(result))
    }

    @Test
    fun replyErrorIsReturnedWithItsServerMessage() = runBlocking {
        val errorReply = JSONObject().put("kind", "error").put("error", "server rejected")
        val result = ServicesGateway.invoiceTitles { errorReply }
        assertEquals("server rejected", requireError(result))
        assertEquals(
            ServicesResponses.ERROR_MALFORMED,
            requireError(ServicesGateway.invoiceTitles { JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject()) }),
        )
    }

    @Test
    fun cancellationIsRethrownRatherThanReportedAsTransportFailure() {
        var caught: Throwable? = null
        try {
            runBlocking {
                ServicesGateway.invoke(
                    call = { throw CancellationException("cancelled by host") },
                    request = JSONObject(),
                    parse = { ServicesResult.Ok(it) },
                )
            }
        } catch (error: Throwable) {
            caught = error
        }
        assertNotNull(caught)
        assertTrue(caught is CancellationException)
    }
}
