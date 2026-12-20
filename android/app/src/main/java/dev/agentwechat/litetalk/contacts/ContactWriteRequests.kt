package dev.agentwechat.litetalk.contacts

import dev.agentwechat.litetalk.chat.ChatRequests
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** 与 Rust ContactPrivacySettings 对齐的三个“朋友圈和状态”权限开关。 */
internal data class ContactPrivacySettings(
    val chatsOnly: Boolean,
    val hideMyPosts: Boolean,
    val hideTheirPosts: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("chatsOnly", chatsOnly)
        .put("hideMyPosts", hideMyPosts)
        .put("hideTheirPosts", hideTheirPosts)

    companion object {
        fun fromJson(value: JSONObject): ContactPrivacySettings = ContactPrivacySettings(
            chatsOnly = value.optBoolean("chatsOnly"),
            hideMyPosts = value.optBoolean("hideMyPosts"),
            hideTheirPosts = value.optBoolean("hideTheirPosts"),
        )
    }
}

internal data class ContactRemarkObservation(val remark: String, val version: String)
internal data class ContactPrivacyObservation(val version: String, val settings: ContactPrivacySettings)
internal data class ContactRemovalObservation(val version: String, val member: Boolean)

/** submit_* 的 outcome 信封（session_ffi.rs:4381 起）解析后的公共状态。 */
internal data class ContactWriteOutcome(
    val status: String,
    val approvalRequired: Boolean,
    val observed: JSONObject?,
    val partialTarget: JSONObject? = null,
) {
    val confirmed: Boolean get() = status == "confirmed"
    val stale: Boolean get() = status == "stale"
}

/**
 * 联系人写入的协议适配（open_remark / submit_remark、open_contact_privacy /
 * submit_contact_privacy、open_contact_removal / submit_contact_removal）。
 * 每次提交必须先调用对应的 open_* 获取 version；版本会随资料或权限变化而失效。
 *
 * 这些请求都不接收顶层 account：account 只写在 submit 的 intent 里。
 * InboxController 的 ACTIONS_WITHOUT_GENERATION 已包含全部六个 action。
 */
internal object ContactWrites {
    const val MAX_REMARK_BYTES = 256

    fun openRemark(peer: String): JSONObject = JSONObject()
        .put("action", "open_remark")
        .put("peer", peer)

    fun submitRemark(
        account: String,
        peer: String,
        operation: String,
        expectedVersion: String,
        desired: String,
    ): JSONObject = JSONObject()
        .put("action", "submit_remark")
        .put(
            "intent",
            JSONObject()
                .put("account", account)
                .put("peer", peer)
                .put("operation", operation)
                .put("expected_version", expectedVersion)
                .put("desired", desired),
        )

    fun openPrivacy(peer: String): JSONObject = JSONObject()
        .put("action", "open_contact_privacy")
        .put("peer", peer)

    fun submitPrivacy(
        account: String,
        peer: String,
        operation: String,
        expectedVersion: String,
        desired: ContactPrivacySettings,
    ): JSONObject = JSONObject()
        .put("action", "submit_contact_privacy")
        .put(
            "intent",
            JSONObject()
                .put("account", account)
                .put("peer", peer)
                .put("operation", operation)
                .put("expected_version", expectedVersion)
                .put("desired", desired.toJson()),
        )

    fun openRemoval(peer: String): JSONObject = JSONObject()
        .put("action", "open_contact_removal")
        .put("peer", peer)

    fun submitRemoval(
        account: String,
        peer: String,
        operation: String,
        expectedVersion: String,
    ): JSONObject = JSONObject()
        .put("action", "submit_contact_removal")
        .put(
            "intent",
            JSONObject()
                .put("account", account)
                .put("peer", peer)
                .put("operation", operation)
                .put("expected_version", expectedVersion),
        )

    fun newOperation(): String = ChatRequests.newOperation()

    /** open_remark 的 kind 是 remark，value 直接是 {remark, version, profile}。 */
    fun remarkObservation(reply: JSONObject): ContactRemarkObservation? {
        if (reply.optString("kind") != "remark") return null
        val value = reply.optJSONObject("remark") ?: return null
        return remarkObservationOf(value)
    }

    fun remarkObservationOf(value: JSONObject): ContactRemarkObservation? {
        val version = value.optString("version").takeIf { it.isNotBlank() } ?: return null
        if (!value.has("remark")) return null
        return ContactRemarkObservation(remark = value.opt("remark") as? String ?: return null, version = version)
    }

    fun privacyObservation(reply: JSONObject): ContactPrivacyObservation? {
        if (reply.optString("kind") != "contactPrivacy") return null
        val value = reply.optJSONObject("contactPrivacy") ?: return null
        return privacyObservationOf(value)
    }

    fun privacyObservationOf(value: JSONObject): ContactPrivacyObservation? {
        val version = value.optString("version").takeIf { it.isNotBlank() } ?: return null
        val settings = value.optJSONObject("settings") ?: return null
        return ContactPrivacyObservation(version = version, settings = ContactPrivacySettings.fromJson(settings))
    }

    fun removalObservation(reply: JSONObject): ContactRemovalObservation? {
        if (reply.optString("kind") != "contactRemoval") return null
        val value = reply.optJSONObject("contactRemoval") ?: return null
        return removalObservationOf(value)
    }

    fun removalObservationOf(value: JSONObject): ContactRemovalObservation? {
        val version = value.optString("version").takeIf { it.isNotBlank() } ?: return null
        return ContactRemovalObservation(version = version, member = value.optBoolean("member"))
    }

    fun remarkOutcome(reply: JSONObject): ContactWriteOutcome? =
        outcome(reply, "remark_outcome", "remarkOutcome")

    fun privacyOutcome(reply: JSONObject): ContactWriteOutcome? =
        outcome(reply, "privacy_outcome", "privacyOutcome")

    fun removalOutcome(reply: JSONObject): ContactWriteOutcome? =
        outcome(reply, "removal_outcome", "removalOutcome")

    private fun outcome(reply: JSONObject, kind: String, field: String): ContactWriteOutcome? {
        if (reply.optString("kind") != kind) return null
        val value = reply.optJSONObject(field) ?: return null
        return ContactWriteOutcome(
            status = value.optString("status"),
            approvalRequired = value.optBoolean("approvalRequired"),
            observed = value.optJSONObject("observed"),
            partialTarget = value.optJSONObject("partialTarget"),
        )
    }

    /** 与 Rust contact_remark::valid_remark 对齐的基本本地提示；空串表示清除备注。 */
    fun remarkProblem(value: String): String? {
        if (value.toByteArray().size > MAX_REMARK_BYTES) return tr("备注最多 {0} 字节", MAX_REMARK_BYTES)
        if (value.trim() != value) return tr("备注首尾不能有空白")
        if (value.any { it.isISOControl() }) return tr("备注不能包含控制字符")
        return null
    }

    fun statusLabel(status: String): String = when (status) {
        "confirmed" -> tr("已确认")
        "stale" -> tr("资料已变化，已刷新；请确认后重试")
        "rejected" -> tr("服务端未接受")
        "not_submitted" -> tr("未提交（请先刷新后再试）")
        "needs_review" -> tr("结果待确认，请刷新后查看，勿重复发送")
        "awaiting_readback" -> tr("已提交，等待复核")
        "partial" -> tr("部分设置已生效，请查看当前状态")
        "partial_pending" -> tr("部分设置待确认，请稍后重试")
        else -> status.ifBlank { tr("未知结果") }
    }
}