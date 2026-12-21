package dev.agentwechat.litetalk.workspace

import dev.agentwechat.litetalk.i18n.tr
import org.json.JSONObject
import java.util.UUID

/**
 * 会话偏好（置顶 / 免打扰）的协议投影与乐观状态机。
 *
 * 全部是纯函数与不可变数据：不含协程、不含 Android 上下文、不发网络请求，因此可以直接在
 * androidTest 里做确定性测试（见 androidTest/.../workspace/ThreadPreferencesTest.kt）。
 * 唯一的外部读取是提示文案经过 [tr]：文案随当前界面语言变化（宿主单测未选择语言时恒为中文）。
 *
 * 协议依据（只读引用，本轮不改 rust/）：
 * - `OpenThreadPreferences { thread }` → `{kind:"threadPreferences", threadPreferences:{thread, version,
 *   pinned, muted, groupFolded, canPin, canMute}}`
 *   （rust/crates/protocol-bridge/src/session_ffi.rs:3321-3330，native_session.rs:6316-6329）
 * - `EditThreadPreference { intent }` → `{kind:"thread_preference_outcome", threadPreferenceOutcome:
 *   {status, operation, approvalRequired, observed}}`，status ∈
 *   confirmed / stale / rejected / needs_review / not_submitted
 *   （session_ffi.rs:3332-3340，native_session.rs:6330-6345，thread_preferences.rs:13-29 的 `Kind`）
 *
 * 语义对齐 iOS（ios/App/DirectoryModel.swift:1303-1396、ios/App/DemoStore.swift:3424-3480）与
 * 网页端 client-ui（thread-pinning.ts 的乐观预览 + `confirmedPreference` 回执确认）：
 * 先在本地预览，回执确认后落定，失败或回执含糊则回滚到预览前的确认值。
 */

/** 协议里的 `kind`：只比较枚举，不比较裸字符串。 */
internal enum class ThreadPreferenceKind(val wire: String) {
    MUTE("mute"),
    PIN("pin");

    companion object {
        fun fromWire(value: String): ThreadPreferenceKind? = values().firstOrNull { it.wire == value }
    }
}

/** 一次 `open_thread_preferences` 的已验证投影；缺失的布尔字段保持 null（未知），不猜。 */
internal data class ThreadPreferenceSnapshot(
    val thread: String,
    val version: String,
    val pinned: Boolean?,
    val muted: Boolean?,
    val groupFolded: Boolean?,
    val canPin: Boolean,
    val canMute: Boolean,
) {
    fun value(kind: ThreadPreferenceKind): Boolean? = when (kind) {
        ThreadPreferenceKind.PIN -> pinned
        ThreadPreferenceKind.MUTE -> muted
    }

    fun supports(kind: ThreadPreferenceKind): Boolean = when (kind) {
        ThreadPreferenceKind.PIN -> canPin
        ThreadPreferenceKind.MUTE -> canMute
    }

    /**
     * 折叠中的群聊要置顶或恢复提醒，必须同时请求展开（`require_unfold`）。
     * 对齐 rust thread_preferences.rs 的 `needs_unfold`：
     * `group_folded == Some(true) && (Pin → value, Mute → !value)`。
     */
    fun requiresUnfold(kind: ThreadPreferenceKind, value: Boolean): Boolean =
        groupFolded == true && (if (kind == ThreadPreferenceKind.PIN) value else !value)

    /** 回执里的 observed 是否正好等于这次请求（iOS `ThreadPreferences.matches`）。 */
    fun matches(attempt: ThreadPreferenceAttempt): Boolean =
        thread == attempt.thread &&
            value(attempt.kind) == attempt.value &&
            (!attempt.requireUnfold || groupFolded == false)
}

/** 一次 `edit_thread_preference` 的意图；字段名与 rust `thread_preferences::Intent` 一一对应。 */
internal data class ThreadPreferenceAttempt(
    val thread: String,
    val operation: String,
    val expectedVersion: String,
    val kind: ThreadPreferenceKind,
    val value: Boolean,
    val requireUnfold: Boolean,
) {
    /** `deny_unknown_fields`：只能带 Intent 声明的七个键，多一个都会 invalid_request。 */
    fun toIntent(account: String): JSONObject = JSONObject()
        .put("account", account)
        .put("thread", thread)
        .put("operation", operation)
        .put("expected_version", expectedVersion)
        .put("kind", kind.wire)
        .put("value", value)
        .put("require_unfold", requireUnfold)
}

/** 回执投影；`observed` 在 stale / confirmed 时给出服务端最终状态。 */
internal data class ThreadPreferenceOutcome(
    val status: String,
    val operation: String,
    val approvalRequired: Boolean,
    val observed: ThreadPreferenceSnapshot?,
)

/**
 * 单个会话的偏好状态：确认值（服务端回执或已验证读）+ 至多一个在途的乐观预览。
 *
 * [pending] 非空时行上显示的是预览值；[pinned] / [muted] 始终是**已确认**的值，
 * 回滚就是丢掉 [pending]。pending 不会被持久化，进程被杀后不会留下假状态。
 */
internal data class ThreadPreferenceEntry(
    val version: String? = null,
    val pinned: Boolean? = null,
    val muted: Boolean? = null,
    val groupFolded: Boolean? = null,
    val canPin: Boolean = true,
    val canMute: Boolean = true,
    val pending: ThreadPreferenceAttempt? = null,
) {
    fun value(kind: ThreadPreferenceKind): Boolean? = when (kind) {
        ThreadPreferenceKind.PIN -> pinned
        ThreadPreferenceKind.MUTE -> muted
    }

    fun supports(kind: ThreadPreferenceKind): Boolean = when (kind) {
        ThreadPreferenceKind.PIN -> canPin
        ThreadPreferenceKind.MUTE -> canMute
    }

    /** 行上实际显示的值：在途预览优先，其次是确认值。 */
    fun effective(kind: ThreadPreferenceKind): Boolean? =
        pending?.takeIf { it.kind == kind }?.value ?: value(kind)

    val effectivePinned: Boolean get() = effective(ThreadPreferenceKind.PIN) == true
    val effectiveMuted: Boolean get() = effective(ThreadPreferenceKind.MUTE) == true
    val settled: Boolean get() = pending == null

    fun withSnapshot(snapshot: ThreadPreferenceSnapshot): ThreadPreferenceEntry = copy(
        version = snapshot.version,
        pinned = snapshot.pinned,
        muted = snapshot.muted,
        groupFolded = snapshot.groupFolded,
        canPin = snapshot.canPin,
        canMute = snapshot.canMute,
    )

    fun preview(attempt: ThreadPreferenceAttempt): ThreadPreferenceEntry = copy(pending = attempt)

    fun rollback(): ThreadPreferenceEntry = copy(pending = null)

    /**
     * 合并一次已验证读。有在途尝试时整条不动：那次尝试持有这一行，回执到达后由
     * [settleThreadPreference] 落定，避免读到一半预览被冲掉（iOS 只移除被读命中的待定尝试）。
     */
    fun mergeRead(snapshot: ThreadPreferenceSnapshot): ThreadPreferenceEntry =
        if (pending != null) this else withSnapshot(snapshot)

    fun requiresUnfold(kind: ThreadPreferenceKind, value: Boolean): Boolean =
        groupFolded == true && (if (kind == ThreadPreferenceKind.PIN) value else !value)
}

/** 落定结果：新的条目 + 给用户看的一句话（null 表示静默成功）+ 是否算失败。 */
internal data class ThreadPreferenceSettlement(
    val entry: ThreadPreferenceEntry,
    val notice: String?,
    val failed: Boolean,
)

/**
 * 用回执把一次乐观尝试落定。`confirmed` 是唯一「成功且按请求生效」的路径；
 * 其余状态一律回滚到 [confirmed]（预览前的确认值），并给出可读原因。
 * 含糊回执（operation 对不上、confirmed 却没有匹配的 observed）按待确认处理，**不重放**。
 */
internal fun settleThreadPreference(
    confirmed: ThreadPreferenceEntry,
    attempt: ThreadPreferenceAttempt,
    outcome: ThreadPreferenceOutcome,
): ThreadPreferenceSettlement {
    val observed = outcome.observed
    if (outcome.operation.isNotEmpty() && outcome.operation != attempt.operation) {
        return ThreadPreferenceSettlement(confirmed.rollback(), AMBIGUOUS_NOTICE, true)
    }
    if (outcome.approvalRequired) {
        return ThreadPreferenceSettlement(confirmed.rollback(), APPROVAL_NOTICE, true)
    }
    return when (outcome.status) {
        "confirmed" -> if (observed != null && observed.matches(attempt)) {
            ThreadPreferenceSettlement(confirmed.withSnapshot(observed).rollback(), null, false)
        } else {
            ThreadPreferenceSettlement(confirmed.rollback(), AMBIGUOUS_NOTICE, true)
        }
        "stale" -> if (observed != null) {
            ThreadPreferenceSettlement(confirmed.withSnapshot(observed).rollback(), STALE_NOTICE, false)
        } else {
            ThreadPreferenceSettlement(confirmed.rollback(), AMBIGUOUS_NOTICE, true)
        }
        "rejected" -> ThreadPreferenceSettlement(confirmed.rollback(), REJECTED_NOTICE, true)
        "not_submitted" -> ThreadPreferenceSettlement(confirmed.rollback(), NOT_SUBMITTED_NOTICE, true)
        else -> ThreadPreferenceSettlement(confirmed.rollback(), AMBIGUOUS_NOTICE, true)
    }
}

// 展示文案：读取时按当前语言解析（const 会在类初始化时定死一种语言）。
internal val AMBIGUOUS_NOTICE: String get() = tr("结果待确认，请勿重复操作。")
internal val STALE_NOTICE: String get() = tr("状态已在别处变更，已更新为最新。")
internal val REJECTED_NOTICE: String get() = tr("微信拒绝了这次修改。")
internal val NOT_SUBMITTED_NOTICE: String get() = tr("修改未提交，请稍后重试。")
internal val APPROVAL_NOTICE: String get() = tr("微信要求重新确认此设备。")
internal val UNSUPPORTED_NOTICE: String get() = tr("该会话不支持置顶或免打扰。")
internal val UNKNOWN_BASELINE_NOTICE: String get() = tr("正在读取该会话的偏好，请稍后再试。")

/** 协议要求 operation 是规范小写 UUID（rust text_send.rs:88-100 的 `client_id` 校验）。 */
internal fun newPreferenceOperation(): String = UUID.randomUUID().toString().lowercase()

internal val VERSION_PATTERN = Regex("^[0-9a-f]{64}$")

/** 解析 `threadPreferences` 视图；版本号不是 64 位小写十六进制就整条丢弃，不猜。 */
internal fun parseThreadPreferenceSnapshot(view: JSONObject): ThreadPreferenceSnapshot? {
    val thread = view.optString("thread")
    val version = view.optString("version")
    if (thread.isEmpty() || !VERSION_PATTERN.matches(version)) return null
    return ThreadPreferenceSnapshot(
        thread = thread,
        version = version,
        pinned = view.booleanOrNull("pinned"),
        muted = view.booleanOrNull("muted"),
        groupFolded = view.booleanOrNull("groupFolded"),
        canPin = view.optBoolean("canPin", true),
        canMute = view.optBoolean("canMute", true),
    )
}

/** 解析 `edit_thread_preference` 的回执；形状不对就返回 null，由调用方按失败处理。 */
internal fun parseThreadPreferenceOutcome(reply: JSONObject): ThreadPreferenceOutcome? {
    if (reply.optString("kind") != "thread_preference_outcome") return null
    val outcome = reply.optJSONObject("threadPreferenceOutcome") ?: return null
    val status = outcome.optString("status")
    if (status.isEmpty()) return null
    val observed = outcome.optJSONObject("observed")?.let(::parseThreadPreferenceSnapshot)
    return ThreadPreferenceOutcome(
        status = status,
        operation = outcome.optString("operation"),
        approvalRequired = outcome.optBoolean("approvalRequired", false),
        observed = observed,
    )
}

private fun JSONObject.booleanOrNull(key: String): Boolean? = when (val value = opt(key)) {
    is Boolean -> value
    else -> null
}

/**
 * `valid_peer` 排除的内置会话（rust/crates/protocol-bridge/src/contact_remark.rs:20-50）。
 * 与 `wechat-ext-compat/src/peer_identity.rs:4-39` 的 `is_builtin_peer` 相比少了
 * `@placeholder_foldgroup`、`@opencustomerservicemsg` 和五个 `gh_` 常量（它们已被
 * 「含 @」「以 gh_ 开头」两条规则覆盖）。
 */
private val NON_EDITABLE_PEERS = setOf(
    "filehelper", "weixin", "weibo", "fmessage", "floatbottle", "medianote", "qmessage", "tmessage",
    "masssendapp", "newsapp", "blogapp", "qqmail", "qqsync", "lbsapp", "shakeapp",
    "brandsessionholder", "brandservicesessionholder", "appbrandcustomerservicemsg",
    "service_officialaccounts", "notifymessage", "notification_messages", "wa_app_kefu_message",
    "wxzhifu",
)

/**
 * 本地镜像 rust `thread_preferences::valid_target`（thread_preferences.rs:34-63）：
 * `group_management::valid_room(thread) || contact_remark::valid_peer(thread, own)`。
 *
 * 只用来**少发注定失败的请求**（读与改都跳过），服务端仍是权威：这里放行的 id 仍可能被
 * `wechat_protocol::ordinary_identity` 拒绝，那时按回执失败处理。
 */
internal fun isThreadPreferenceTarget(thread: String, own: String): Boolean {
    if (!safeIdentity(thread)) return false
    if (thread.equals(own, ignoreCase = true)) return false
    if (thread.endsWith("@chatroom")) {
        val room = thread.removeSuffix("@chatroom")
        return room.isNotEmpty() && !room.contains('@') && validDisplay(thread)
    }
    if (thread.contains('@')) return false
    if (thread.startsWith("gh_")) return false
    return thread !in NON_EDITABLE_PEERS
}

/** rust `friends::safe_id` + `group_creation::valid_display` 的可显示性部分。 */
private fun safeIdentity(value: String): Boolean {
    if (value.isEmpty() || value.toByteArray(Charsets.UTF_8).size > 512) return false
    return value.none {
        it.isWhitespace() || it.isISOControl() ||
            it == '\u061c' || it in '\u200e'..'\u200f' || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
    }
}

private fun validDisplay(value: String): Boolean =
    value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size <= 512 && value.trim() == value &&
        value.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }

/**
 * 置顶会话排在最前，组内保持原有顺序（稳定分区，不做二次排序）。
 * [pinned] 为空时原样返回，列表不产生任何重排。
 */
internal fun orderThreads(threads: List<Conversation>, pinned: Set<String>): List<Conversation> {
    if (pinned.isEmpty()) return threads
    val (top, rest) = threads.partition { it.id in pinned }
    return top + rest
}
