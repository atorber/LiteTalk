package dev.agentwechat.litetalk.emojistore

import org.json.JSONArray
import org.json.JSONObject

/** mobile_feature 回执的拆包、解析与 JSON 小工具。任何形状不符都归为 Failure，不返回半份投影。 */
internal object EmojiStoreResponses {
    /** 拆 mobile_feature 信封：{"kind":"mobileFeature","mobileFeature":{...}} / {"kind":"error","error":"..."}。 */
    fun envelope(reply: JSONObject?): EmojiStoreOutcome<JSONObject> {
        if (reply == null) return EmojiStoreOutcome.Failure(EMOJI_STORE_CODE_MALFORMED)
        return when (reply.stringOrNull("kind")) {
            "mobileFeature" -> {
                val payload = reply.objectOrNull("mobileFeature")
                if (payload != null) EmojiStoreOutcome.Success(payload)
                else EmojiStoreOutcome.Failure(EMOJI_STORE_CODE_MALFORMED)
            }
            "error" -> {
                val code = reply.stringOrNull("error")
                EmojiStoreOutcome.Failure(if (code.isNullOrEmpty()) EMOJI_STORE_CODE_UNKNOWN else code)
            }
            else -> EmojiStoreOutcome.Failure(EMOJI_STORE_CODE_UNEXPECTED_KIND)
        }
    }

    /** 解析 emoji_store_action 的 emojiStore 对象。 */
    fun emojiStore(reply: JSONObject?): EmojiStoreOutcome<EmojiStoreReply> {
        return when (val env = envelope(reply)) {
            is EmojiStoreOutcome.Failure -> env
            is EmojiStoreOutcome.Success -> {
                val store = env.value.objectOrNull("emojiStore")
                    ?: return EmojiStoreOutcome.Failure(EMOJI_STORE_CODE_MALFORMED)
                EmojiStoreOutcome.Success(
                    EmojiStoreReply(
                        packs = store.arrayOrNull("packs")?.objects()?.mapNotNull(::packOrNull).orEmpty(),
                        items = store.arrayOrNull("items")?.objects()?.mapNotNull(::itemOrNull).orEmpty(),
                        detailPack = store.objectOrNull("detailPack")?.let(::packOrNull),
                        hasMore = store.boolOrNull("hasMore") ?: false,
                        nextCursorBase64 = store.stringOrNull("nextCursorBase64"),
                        sessionId = store.stringOrNull("sessionId"),
                    ),
                )
            }
        }
    }

    /** 解析 prepare_emoji_sticker 的 preparedEmoji.localPath。 */
    fun preparedSticker(reply: JSONObject?): EmojiStoreOutcome<String> {
        return when (val env = envelope(reply)) {
            is EmojiStoreOutcome.Failure -> env
            is EmojiStoreOutcome.Success -> {
                val path = env.value.objectOrNull("preparedEmoji")?.stringOrNull("localPath")
                if (!path.isNullOrEmpty()) EmojiStoreOutcome.Success(path)
                else EmojiStoreOutcome.Failure(EMOJI_STORE_CODE_MALFORMED)
            }
        }
    }

    private fun packOrNull(json: JSONObject): EmojiStorePack? {
        val productId = json.stringOrNull("productId") ?: return null
        return EmojiStorePack(
            productId = productId,
            packName = json.stringOrNull("packName").orEmpty(),
            packDesc = json.stringOrNull("packDesc").orEmpty(),
            iconUrl = json.stringOrNull("iconUrl"),
            coverUrl = json.stringOrNull("coverUrl"),
            price = json.stringOrNull("price").orEmpty(),
        )
    }

    private fun itemOrNull(json: JSONObject): EmojiStoreItem? {
        val md5 = json.stringOrNull("md5") ?: return null
        return EmojiStoreItem(
            md5 = md5,
            url = json.stringOrNull("url"),
            thumbUrl = json.stringOrNull("thumbUrl"),
            encryptUrl = json.stringOrNull("encryptUrl"),
            aesKey = json.stringOrNull("aesKey"),
            externUrl = json.stringOrNull("externUrl"),
            productId = json.stringOrNull("productId"),
            meaning = json.stringOrNull("meaning").orEmpty(),
        )
    }
}

internal fun JSONObject.stringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return opt(key) as? String
}

internal fun JSONObject.boolOrNull(key: String): Boolean? {
    if (!has(key) || isNull(key)) return null
    return opt(key) as? Boolean
}

internal fun JSONObject.objectOrNull(key: String): JSONObject? {
    if (!has(key) || isNull(key)) return null
    return opt(key) as? JSONObject
}

internal fun JSONObject.arrayOrNull(key: String): JSONArray? {
    if (!has(key) || isNull(key)) return null
    return opt(key) as? JSONArray
}

internal fun JSONArray.objects(): List<JSONObject> =
    (0 until length()).mapNotNull { opt(it) as? JSONObject }