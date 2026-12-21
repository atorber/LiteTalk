package dev.agentwechat.litetalk.wallet

import org.json.JSONObject

/**
 * 卡包 / 微信运动相关的 mobile_feature 请求构造（纯 Kotlin + org.json，便于 JVM 单测）。
 *
 * 信封固定为 {"action":"mobile_feature","feature":"<snake_case>","params":{…}}；
 * generation / account 由宿主 bindFeatureRequest 注入，这里绝不添加。
 * params 的键严格使用 MobileFeatureCommand 变体字段的 snake_case 名（serde deny_unknown_fields），
 * 未使用的 Option 字段直接省略（Rust 侧是 #[serde(default)]）。
 */
internal object WalletRequests {
    const val ACTION = "mobile_feature"

    private const val FEATURE_WERUN_RANK = "werun_rank"
    private const val FEATURE_WERUN_PROFILE = "werun_profile"
    private const val FEATURE_WERUN_LIKE = "werun_like"
    private const val FEATURE_CARD_PACK_LIST = "card_pack_list"
    private const val FEATURE_WERUN_EXT_ACTION = "werun_ext_action"

    const val OP_HISTORY = "history"
    const val OP_FOLLOWERS = "followers"
    const val OP_FOLLOW = "follow"
    const val OP_STEP_LIST = "step_list"
    const val OP_UPLOAD_STEP = "upload_step"
    const val OP_UPDATE_COVER = "update_cover"
    const val OP_RANK_SETTING = "rank_setting"

    private fun feature(name: String, params: JSONObject): JSONObject =
        JSONObject()
            .put("action", ACTION)
            .put("feature", name)
            .put("params", params)

    /** 只把需要发送的字段放进 params；null 值直接省略（Rust Option 的默认值）。 */
    private fun params(vararg entries: Pair<String, Any?>): JSONObject {
        val out = JSONObject()
        for ((key, value) in entries) {
            if (value != null) out.put(key, value)
        }
        return out
    }

    /** werun_rank{rank_id?}：不传 rank_id 时由 Rust 读取默认榜。 */
    fun werunRank(rankId: String? = null): JSONObject =
        feature(FEATURE_WERUN_RANK, params("rank_id" to rankId?.takeIf { it.isNotEmpty() }))

    /** werun_profile{username}：读取好友（或自己）的微信运动主页资料。 */
    fun werunProfile(username: String): JSONObject =
        feature(FEATURE_WERUN_PROFILE, params("username" to username))

    /** werun_like{username, rank_id, like}：rank_id 为空时传 ""（与 iOS 一致）。 */
    fun werunLike(username: String, rankId: String?, like: Boolean): JSONObject =
        feature(
            FEATURE_WERUN_LIKE,
            params("username" to username, "rank_id" to (rankId ?: ""), "like" to like),
        )

    /** card_pack_list：卡包（只读）。 */
    fun cardPackList(): JSONObject = feature(FEATURE_CARD_PACK_LIST, JSONObject())

    /** werun_ext_action op=history{username}：好友的历史运动记录。 */
    fun werunHistory(username: String): JSONObject =
        feature(FEATURE_WERUN_EXT_ACTION, params("op" to OP_HISTORY, "username" to username))

    /** werun_ext_action op=followers：自己关注的人列表。 */
    fun werunFollowers(): JSONObject =
        feature(FEATURE_WERUN_EXT_ACTION, params("op" to OP_FOLLOWERS))

    /** werun_ext_action op=follow{username, follow}：关注 / 取消关注好友。 */
    fun werunFollow(username: String, follow: Boolean): JSONObject =
        feature(
            FEATURE_WERUN_EXT_ACTION,
            params("op" to OP_FOLLOW, "username" to username, "follow" to follow),
        )

    /** werun_ext_action op=step_list{begin_time?, end_time?}：步数趋势。 */
    fun werunStepList(beginTime: Long? = null, endTime: Long? = null): JSONObject =
        feature(
            FEATURE_WERUN_EXT_ACTION,
            params("op" to OP_STEP_LIST, "begin_time" to beginTime, "end_time" to endTime),
        )

    /** werun_ext_action op=upload_step{step_count, begin_time?, end_time?}。 */
    fun werunUploadStep(stepCount: Int, beginTime: Long? = null, endTime: Long? = null): JSONObject =
        feature(
            FEATURE_WERUN_EXT_ACTION,
            params(
                "op" to OP_UPLOAD_STEP,
                "step_count" to stepCount,
                "begin_time" to beginTime,
                "end_time" to endTime,
            ),
        )

    /** werun_ext_action op=update_cover{cover_url, motto}。 */
    fun werunUpdateCover(coverUrl: String, motto: String): JSONObject =
        feature(
            FEATURE_WERUN_EXT_ACTION,
            params("op" to OP_UPDATE_COVER, "cover_url" to coverUrl, "motto" to motto),
        )

    /** werun_ext_action op=rank_setting{flag}：flag=1 参与排行，0 关闭。 */
    fun werunRankSetting(enabled: Boolean): JSONObject =
        feature(FEATURE_WERUN_EXT_ACTION, params("op" to OP_RANK_SETTING, "flag" to if (enabled) 1 else 0))

    /**
     * 各 feature 的 params 允许键集合（与 Rust 变体字段一一对应）。
     * 供单测校验"绝不多发键"，也方便未来排查 invalid_page。
     */
    val ALLOWED_PARAMS: Map<String, Set<String>> = mapOf(
        FEATURE_WERUN_RANK to setOf("rank_id"),
        FEATURE_WERUN_PROFILE to setOf("username"),
        FEATURE_WERUN_LIKE to setOf("username", "rank_id", "like"),
        FEATURE_CARD_PACK_LIST to emptySet(),
        FEATURE_WERUN_EXT_ACTION to setOf(
            "op", "username", "cover_url", "motto", "flag", "follow",
            "begin_time", "end_time", "step_count",
        ),
    )
}
