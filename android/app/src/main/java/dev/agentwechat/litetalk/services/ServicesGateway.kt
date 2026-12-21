package dev.agentwechat.litetalk.services

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Host-call adapter for the service panels. Pure Kotlin: no android.* imports.
 * The host injects generation/account via bindFeatureRequest; transport failures become a
 * stable sentinel so the UI can localize them without losing the cancellation signal.
 */
internal object ServicesGateway {
    suspend fun redPacketCovers(call: suspend (JSONObject) -> JSONObject): ServicesResult<List<RedPacketCover>> =
        invoke(call, ServicesRequests.redPacketCovers(), ServicesResponses::redPacketCovers)

    suspend fun redPacketStory(call: suspend (JSONObject) -> JSONObject, packetId: String): ServicesResult<RedPacketStory?> =
        invoke(call, ServicesRequests.redPacketStory(packetId), ServicesResponses::redPacketStory)

    suspend fun invoiceTitles(call: suspend (JSONObject) -> JSONObject): ServicesResult<InvoiceTitleReply> =
        invoke(call, ServicesRequests.invoiceList(), ServicesResponses::invoiceTitles)

    suspend fun invoiceSave(call: suspend (JSONObject) -> JSONObject, item: InvoiceTitle): ServicesResult<InvoiceTitleReply> =
        invoke(call, ServicesRequests.invoiceSave(item), ServicesResponses::invoiceTitles)

    suspend fun invoiceDelete(call: suspend (JSONObject) -> JSONObject, groupId: Long): ServicesResult<InvoiceTitleReply> =
        invoke(call, ServicesRequests.invoiceDelete(groupId), ServicesResponses::invoiceTitles)

    suspend fun subscribeMsgGet(call: suspend (JSONObject) -> JSONObject, bizUsername: String): ServicesResult<SubscribeMsgReply> =
        invoke(call, ServicesRequests.subscribeMsgGet(bizUsername), ServicesResponses::subscribeMsg)

    suspend fun subscribeMsgSet(call: suspend (JSONObject) -> JSONObject, bizUsername: String, isOpen: Boolean): ServicesResult<SubscribeMsgReply> =
        invoke(call, ServicesRequests.subscribeMsgSet(bizUsername, isOpen), ServicesResponses::subscribeMsg)

    suspend fun <T> invoke(
        call: suspend (JSONObject) -> JSONObject,
        request: JSONObject,
        parse: (JSONObject) -> ServicesResult<T>,
    ): ServicesResult<T> {
        val reply = try {
            call(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return ServicesResult.Error(ServicesResponses.ERROR_REQUEST_FAILED)
        }
        return parse(reply)
    }
}

