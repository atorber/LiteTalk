package dev.agentwechat.litetalk.wallet

import org.json.JSONArray
import org.json.JSONObject

/** 回执统一外壳：成功携带载荷，失败携带 Rust 的 Detail 或错误码。 */
internal sealed class WalletResult<out T> {
    data class Ok<T>(val value: T) : WalletResult<T>()
    data class Error(val message: String) : WalletResult<Nothing>()
}

/**
 * 卡包 / 微信运动回执解析（纯 Kotlin + org.json）。
 *
 * 宿主把 Rust 回执整包交给 call，形如 {"kind":"mobileFeature","mobileFeature":{…}}；
 * 失败形如 {"kind":"error","error":"…"}。这里逐层拆信封并转为强类型模型。
 */
internal object WalletResponses {
    private const val KIND_FEATURE = "mobileFeature"
    private const val KIND_ERROR = "error"
    const val ERROR_MALFORMED = "malformed_reply"
    const val ERROR_UNEXPECTED_KIND = "unexpected_kind"

    /** 拆 mobile_feature 信封，取出 mobileFeature 载荷。 */
    fun payload(reply: JSONObject): WalletResult<JSONObject> = when (reply.optString("kind")) {
        KIND_FEATURE -> {
            val payload = reply.optJSONObject("mobileFeature")
            if (payload == null) WalletResult.Error(ERROR_MALFORMED) else WalletResult.Ok(payload)
        }
        KIND_ERROR -> WalletResult.Error(errorText(reply))
        else -> WalletResult.Error(ERROR_UNEXPECTED_KIND)
    }

    /** 错误回执中的描述；空串时回退为通用说明。 */
    fun errorText(reply: JSONObject): String =
        reply.optString("error").takeIf { it.isNotBlank() } ?: ERROR_MALFORMED

    private inline fun <T> parse(reply: JSONObject, parse: (JSONObject) -> T?): WalletResult<T> =
        when (val envelope = payload(reply)) {
            is WalletResult.Ok -> parse(envelope.value)?.let { WalletResult.Ok(it) } ?: WalletResult.Error(ERROR_MALFORMED)
            is WalletResult.Error -> envelope
        }

    /** werun_rank → {"werunRank":[…],"werunMeta":{…}} */
    fun werunRank(reply: JSONObject): WalletResult<WeRunRankBoard> = parse(reply) { p ->
        val entries = p.optJSONArray("werunRank").objects().map(::rankEntryFrom)
        val meta = p.optJSONObject("werunMeta")?.let(::rankMetaFrom)
        WeRunRankBoard(entries = entries, meta = meta)
    }

    /** werun_profile → {"werunProfile":{…}} */
    fun werunProfile(reply: JSONObject): WalletResult<WeRunUserProfile> = parse(reply) { p ->
        p.optJSONObject("werunProfile")?.let(::profileFrom)
    }

    /** werun_like → {"ok":true} */
    fun werunLike(reply: JSONObject): WalletResult<Boolean> = parse(reply) { p ->
        if (p.optBoolean("ok", false)) true else null
    }

    /** card_pack_list → {"cardPack":[…]} */
    fun cardPack(reply: JSONObject): WalletResult<List<CardPackEntry>> = parse(reply) { p ->
        p.optJSONArray("cardPack").objects().map(::cardPackFrom)
    }

    /** werun_ext_action → {"werunExt":{…},"ok":true} */
    fun werunExt(reply: JSONObject): WalletResult<WeRunExt> = parse(reply) { p ->
        p.optJSONObject("werunExt")?.let(::weRunExtFrom)
    }

    // ---- 单条模型解析 ----

    private fun rankEntryFrom(o: JSONObject): WeRunRankEntry = WeRunRankEntry(
        username = o.optString("username"),
        nickname = o.optString("nickname"),
        steps = o.optInt("steps", 0),
        rank = o.optInt("rank", 0),
        likeCount = o.optInt("likeCount", 0),
        likedByMe = o.optBoolean("likedByMe", false),
    )

    private fun rankMetaFrom(o: JSONObject): WeRunRankMeta = WeRunRankMeta(
        rankId = o.optStringOrNull("rankId"),
        championCoverUrl = o.optStringOrNull("championCoverUrl"),
        championMotto = o.optStringOrNull("championMotto"),
        donationUrl = o.optStringOrNull("donationUrl"),
        myCoverUrl = o.optStringOrNull("myCoverUrl"),
    )

    private fun actionButtonFrom(o: JSONObject): WeRunActionButton = WeRunActionButton(
        title = o.optString("title"),
        url = o.optString("url"),
        iconUrl = o.optStringOrNull("iconUrl"),
    )

    private fun stepDayFrom(o: JSONObject): WeRunStepDay = WeRunStepDay(
        timestamp = o.optLong("timestamp", 0L),
        steps = o.optInt("steps", 0),
    )

    private fun likeUserFrom(o: JSONObject): WeRunLikeUser = WeRunLikeUser(
        username = o.optString("username"),
        timestamp = o.optLong("timestamp", 0L),
    )

    private fun likeUsersFrom(array: JSONArray?): List<WeRunLikeUser> =
        array.objects().map(::likeUserFrom)

    private fun profileFrom(o: JSONObject): WeRunUserProfile = WeRunUserProfile(
        username = o.optString("username"),
        coverUrl = o.optStringOrNull("coverUrl"),
        motto = o.optStringOrNull("motto"),
        todaySteps = o.optInt("todaySteps", 0),
        rank = o.optInt("rank", 0),
        likeCount = o.optInt("likeCount", 0),
        isLiked = o.optBoolean("isLiked", false),
        isLikedCover = o.optBoolean("isLikedCover", false),
        isFollower = o.optBoolean("isFollower", false),
        donationUrl = o.optStringOrNull("donationUrl"),
        buttons = o.optJSONArray("buttons").objects().map(::actionButtonFrom),
        follows = o.optJSONArray("follows").strings(),
        recentSteps = o.optJSONArray("recentSteps").objects().map(::stepDayFrom),
        likeList = likeUsersFrom(o.optJSONArray("likeList")),
    )

    private fun historyDayFrom(o: JSONObject): WeRunHistoryDay = WeRunHistoryDay(
        timestamp = o.optLong("timestamp", 0L),
        steps = o.optInt("steps", 0),
        rankDesc = o.optString("rankDesc"),
        likeCount = o.optInt("likeCount", 0),
        sportGoal = o.optInt("sportGoal", 0),
        isLike = o.optBoolean("isLike", false),
        likeList = likeUsersFrom(o.optJSONArray("likeList")),
    )

    private fun stepItemFrom(o: JSONObject): WeRunStepItem = WeRunStepItem(
        timestamp = o.optLong("timestamp", 0L),
        step = o.optInt("step", 0),
    )

    private fun weRunExtFrom(o: JSONObject): WeRunExt = WeRunExt(
        history = o.optJSONArray("history").objects().map(::historyDayFrom),
        followers = o.optJSONArray("followers").strings(),
        ok = o.optBoolean("ok", false),
        stepItems = o.optJSONArray("stepItems").objects().map(::stepItemFrom),
    )

    private fun cardPackFrom(o: JSONObject): CardPackEntry = CardPackEntry(
        cardId = o.optString("cardId"),
        title = o.optString("title"),
        subtitle = o.optString("subtitle"),
        brandName = o.optString("brandName"),
        cardType = o.optString("cardType"),
    )
}

/** org.json 取值扩展（容忍缺失与 JSON null）。 */
internal fun JSONObject.optStringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key)
}

/** JSONArray? → List<JSONObject>，忽略非对象项。 */
internal fun JSONArray?.objects(): List<JSONObject> {
    if (this == null) return emptyList()
    return buildList(length()) {
        for (i in 0 until length()) {
            optJSONObject(i)?.let(::add)
        }
    }
}

/** JSONArray? → List<String>，忽略非字符串项。 */
internal fun JSONArray?.strings(): List<String> {
    if (this == null) return emptyList()
    return buildList(length()) {
        for (i in 0 until length()) {
            val value = opt(i)
            if (value is String && value.isNotEmpty()) add(value)
        }
    }
}
