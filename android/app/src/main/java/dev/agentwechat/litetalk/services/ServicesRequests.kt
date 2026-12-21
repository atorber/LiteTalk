package dev.agentwechat.litetalk.services

import org.json.JSONObject

/**
 * 请求构造（纯 Kotlin + org.json，不依赖 android.*）。
 *
 * 全部是 mobile_feature 信封：action=mobile_feature / feature=<Rust MobileFeatureCommand 变体 snake_case> /
 * params 的键严格等于 Rust 变体字段（serde deny_unknown_fields），不带 generation / account 字段。
 */
internal object ServicesRequests {
    private fun mobileFeature(feature: String, params: JSONObject): JSONObject =
        JSONObject().put("action", "mobile_feature").put("feature", feature).put("params", params)

    /** ios MyRedPacketCoversPanel: light_tool_action op=redpacket_covers。 */
    fun redPacketCovers(): JSONObject = mobileFeature(
        "light_tool_action",
        JSONObject().put("op", "redpacket_covers"),
    )

    /** ios: light_tool_action op=redpacket_story, text=红包/封面 ID。 */
    fun redPacketStory(packetId: String): JSONObject = mobileFeature(
        "light_tool_action",
        JSONObject().put("op", "redpacket_story").put("text", packetId),
    )

    /** subscribe_msg_action action=get。 */
    fun subscribeMsgGet(bizUsername: String): JSONObject = mobileFeature(
        "subscribe_msg_action",
        JSONObject().put("action", "get").put("biz_username", bizUsername),
    )

    /** subscribe_msg_action action=set；isOpen=true 为恢复接收，false 为拒收。 */
    fun subscribeMsgSet(bizUsername: String, isOpen: Boolean): JSONObject = mobileFeature(
        "subscribe_msg_action",
        JSONObject()
            .put("action", "set")
            .put("biz_username", bizUsername)
            .put("is_open", isOpen),
    )

    /** invoice_title_action action=list。 */
    fun invoiceList(): JSONObject = mobileFeature(
        "invoice_title_action",
        JSONObject().put("action", "list"),
    )

    /** invoice_title_action action=save；本地临时 id 归零，由云端生成真实 id。 */
    fun invoiceSave(item: InvoiceTitle): JSONObject {
        val payload = InvoiceTitleRules.serverPayload(InvoiceTitleRules.normalize(item))
        return mobileFeature(
            "invoice_title_action",
            JSONObject().put("action", "save").put("item", ServicesCodec.invoiceTitleToJson(payload)),
        )
    }

    /** invoice_title_action action=delete, group_id=云端 group id。 */
    fun invoiceDelete(groupId: Long): JSONObject = mobileFeature(
        "invoice_title_action",
        JSONObject().put("action", "delete").put("group_id", groupId),
    )
}
