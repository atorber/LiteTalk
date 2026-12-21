package dev.agentwechat.litetalk.status

import org.json.JSONArray
import org.json.JSONObject

/**
 * 微信状态用到的全部 Rust 请求构造。
 *
 * 约定：`action=mobile_feature` + `feature=<snake_name>` + `params`。
 * params 的键必须与 Rust MobileFeatureCommand 变体字段完全一致
 * （serde deny_unknown_fields）。generation / account 由宿主注入，这里绝不添加。
 */
internal object StatusRequests {
    const val ACTION_MOBILE_FEATURE = "mobile_feature"

    const val FEATURE_ICONS = "text_status_icons"
    const val FEATURE_HISTORIES = "text_status_histories"
    const val FEATURE_PUBLISH = "text_status_publish"
    const val FEATURE_CLEAR = "text_status_clear"
    const val FEATURE_FRIENDS_GET = "text_status_friends_get"
    const val FEATURE_SOCIAL = "text_status_social"
    const val FEATURE_OWN_PROFILE = "get_own_profile"

    const val OP_LIKE = "like"
    const val OP_LIKEDS = "likeds"

    private fun feature(name: String, params: JSONObject): JSONObject =
        JSONObject()
            .put("action", ACTION_MOBILE_FEATURE)
            .put("feature", name)
            .put("params", params)

    /** TextStatusIcons（单元变体，params 为空对象）。 */
    fun icons(): JSONObject = feature(FEATURE_ICONS, JSONObject())

    /** TextStatusHistories（单元变体，params 为空对象）。 */
    fun histories(): JSONObject = feature(FEATURE_HISTORIES, JSONObject())

    /**
     * TextStatusPublish。iOS 发布时只带 icon_id / icon_label / description /
     * background_id，以及非空时的 poi_name；existing_id、经纬度在本面板不使用。
     */
    fun publish(
        iconId: String,
        iconLabel: String? = null,
        description: String = "",
        existingId: String? = null,
        backgroundId: String? = null,
        poiName: String? = null,
        longitude: Double? = null,
        latitude: Double? = null,
    ): JSONObject {
        require(iconId.isNotBlank()) { "icon_id must not be blank" }
        val params = JSONObject().put("icon_id", iconId)
        iconLabel?.let { params.put("icon_label", it) }
        params.put("description", description)
        existingId?.takeIf { it.isNotBlank() }?.let { params.put("existing_id", it) }
        backgroundId?.takeIf { it.isNotBlank() }?.let { params.put("background_id", it) }
        poiName?.takeIf { it.isNotBlank() }?.let { params.put("poi_name", it) }
        longitude?.let { params.put("longitude", it) }
        latitude?.let { params.put("latitude", it) }
        return feature(FEATURE_PUBLISH, params)
    }

    /** TextStatusClear：没有当前状态 id 时候只发空 params 对象。 */
    fun clear(existingId: String? = null): JSONObject {
        val params = JSONObject()
        existingId?.takeIf { it.isNotBlank() }?.let { params.put("existing_id", it) }
        return feature(FEATURE_CLEAR, params)
    }

    /** TextStatusFriendsGet：usernames 为好友 username 列表（由状态逻辑层过滤）。 */
    fun friendsGet(usernames: List<String>): JSONObject {
        val array = JSONArray()
        usernames.forEach { array.put(it) }
        return feature(FEATURE_FRIENDS_GET, JSONObject().put("usernames", array))
    }

    /**
     * TextStatusSocial。
     *
     * op = "like" 需要 status_id；可选 topic_id / username，以及取消点赞时的 cancel=true。
     * op = "likeds" 只需 status_id。其他 op 走服务端 self-info 计数分支。
     */
    fun social(
        op: String,
        statusId: String? = null,
        topicId: String? = null,
        username: String? = null,
        cancel: Boolean = false,
    ): JSONObject {
        require(op.isNotBlank()) { "op must not be blank" }
        val params = JSONObject().put("op", op)
        statusId?.takeIf { it.isNotBlank() }?.let { params.put("status_id", it) }
        topicId?.takeIf { it.isNotBlank() }?.let { params.put("topic_id", it) }
        username?.takeIf { it.isNotBlank() }?.let { params.put("username", it) }
        if (cancel) params.put("cancel", true)
        return feature(FEATURE_SOCIAL, params)
    }

    /** get_own_profile：status 包只读取 mobileFeature.ownProfile 的 textStatus* 字段。 */
    fun ownProfile(): JSONObject = feature(FEATURE_OWN_PROFILE, JSONObject())
}
