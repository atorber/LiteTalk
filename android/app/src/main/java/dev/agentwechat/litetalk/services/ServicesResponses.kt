package dev.agentwechat.litetalk.services

import org.json.JSONObject

/**
 * 回执解析（纯 Kotlin + org.json）。
 *
 * 宿主回执：{"kind":"mobileFeature","mobileFeature":{…}}；错误：{"kind":"error","error":"…"}。
 * 各 feature 的载荷字段按 rust/crates/protocol-bridge/src/mobile_features.rs 分支返回的 camelCase 解析。
 */
internal object ServicesResponses {
    private const val KIND_FEATURE = "mobileFeature"
    private const val KIND_ERROR = "error"
    const val ERROR_MALFORMED = "malformed_reply"
    const val ERROR_UNEXPECTED_KIND = "unexpected_kind"
    const val ERROR_REQUEST_FAILED = "request_failed"

    fun envelope(reply: JSONObject): ServicesResult<JSONObject> {
        return when (reply.optString("kind")) {
            KIND_FEATURE -> reply.optJSONObject("mobileFeature")?.let { ServicesResult.Ok(it) }
                ?: ServicesResult.Error(ERROR_MALFORMED)
            KIND_ERROR -> ServicesResult.Error(errorText(reply))
            else -> ServicesResult.Error(ERROR_UNEXPECTED_KIND)
        }
    }

    fun errorText(reply: JSONObject): String =
        reply.optString("error").takeIf { it.isNotBlank() } ?: ERROR_MALFORMED

    private inline fun <T> parse(
        reply: JSONObject,
        parse: (JSONObject) -> T?,
    ): ServicesResult<T> = when (val envelope = envelope(reply)) {
        is ServicesResult.Ok -> parse(envelope.value)?.let { ServicesResult.Ok(it) }
            ?: ServicesResult.Error(ERROR_MALFORMED)
        is ServicesResult.Error -> envelope
    }

    /** light_tool_action (op=redpacket_covers) → {"lightTool":{"covers":[…]}}。 */
    fun redPacketCovers(reply: JSONObject): ServicesResult<List<RedPacketCover>> = parse(reply) { p ->
        val lightTool = p.optJSONObject("lightTool") ?: return@parse null
        ServicesJson.arrayObjects(lightTool.optJSONArray("covers")).mapNotNull(::redPacketCoverFrom)
    }

    /** light_tool_action (op=redpacket_story) → {"lightTool":{"story":{…}|null}}。 */
    fun redPacketStory(reply: JSONObject): ServicesResult<RedPacketStory?> = when (val envelope = envelope(reply)) {
        is ServicesResult.Ok -> {
            val lightTool = envelope.value.optJSONObject("lightTool")
            if (lightTool == null) {
                ServicesResult.Error(ERROR_MALFORMED)
            } else {
                ServicesResult.Ok(lightTool.optJSONObject("story")?.let(::redPacketStoryFrom))
            }
        }
        is ServicesResult.Error -> envelope
    }

    fun redPacketCoverFrom(o: JSONObject): RedPacketCover? {
        val coverId = ServicesJson.stringOrNull(o, "coverId")?.trim().orEmpty()
        if (coverId.isEmpty()) return null
        return RedPacketCover(
            coverId = coverId,
            title = o.optString("title", ""),
            thumbUrl = ServicesJson.stringOrNull(o, "thumbUrl"),
            receiveUrl = ServicesJson.stringOrNull(o, "receiveUrl"),
            remain = ServicesJson.intOrNull(o, "remain") ?: 0,
            packetId = ServicesJson.stringOrNull(o, "packetId"),
            buttonText = ServicesJson.stringOrNull(o, "buttonText"),
        )
    }

    fun redPacketStoryFrom(o: JSONObject): RedPacketStory = RedPacketStory(
        title = o.optString("title", ""),
        logoUrl = ServicesJson.stringOrNull(o, "logoUrl"),
        description = o.optString("description", ""),
        corpName = o.optString("corpName", ""),
        packetId = o.optString("packetId", ""),
        actionButtonText = ServicesJson.stringOrNull(o, "actionButtonText"),
        actionUrl = ServicesJson.stringOrNull(o, "actionUrl"),
        sameReceiveLink = ServicesJson.stringOrNull(o, "sameReceiveLink"),
        mediaUrls = ServicesJson.stringArray(o.optJSONArray("mediaUrls")),
    )

    /** invoice_title_action → {"invoiceTitle":{ok,items,rawJson?,detail?},"ok":…}。 */
    fun invoiceTitles(reply: JSONObject): ServicesResult<InvoiceTitleReply> = parse(reply) { p ->
        val payload = p.optJSONObject("invoiceTitle") ?: return@parse null
        InvoiceTitleReply(
            ok = ServicesJson.boolOrNull(payload, "ok") ?: false,
            items = ServicesJson.arrayObjects(payload.optJSONArray("items"))
                .map(ServicesCodec::invoiceTitleFromJson),
            rawJson = ServicesJson.stringOrNull(payload, "rawJson"),
            detail = ServicesJson.stringOrNull(payload, "detail"),
        )
    }

    /** subscribe_msg_action → {"subscribeMsg":{ok,isOpen,notifySwitchStatus,items,detail?},"ok":…}。 */
    fun subscribeMsg(reply: JSONObject): ServicesResult<SubscribeMsgReply> = parse(reply) { p ->
        val payload = p.optJSONObject("subscribeMsg") ?: return@parse null
        SubscribeMsgReply(
            ok = ServicesJson.boolOrNull(payload, "ok") ?: false,
            isOpen = ServicesJson.boolOrNull(payload, "isOpen") ?: false,
            notifySwitchStatus = ServicesJson.intOrNull(payload, "notifySwitchStatus") ?: 0,
            items = ServicesJson.arrayObjects(payload.optJSONArray("items")).map(::subscribeTemplateFrom),
            detail = ServicesJson.stringOrNull(payload, "detail"),
        )
    }

    fun subscribeTemplateFrom(o: JSONObject): SubscribeTemplate = SubscribeTemplate(
        templateId = o.optString("templateId", ""),
        title = o.optString("title", ""),
        settingStatus = ServicesJson.intOrNull(o, "settingStatus") ?: 0,
        isOpen = ServicesJson.boolOrNull(o, "isOpen") ?: false,
        isBan = ServicesJson.boolOrNull(o, "isBan") ?: false,
    )
}
