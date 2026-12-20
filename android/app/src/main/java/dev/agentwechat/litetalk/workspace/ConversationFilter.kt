package dev.agentwechat.litetalk.workspace

import org.json.JSONArray
import dev.agentwechat.litetalk.i18n.tr

/**
 * 会话分类筛选：全部 / 单聊 / 群聊 / 公众号 / 服务号。
 *
 * 分类只由**会话 id 形状 + 已缓存的联系人资料**推导，不新增任何网络请求：
 * - 群聊：`xm_conversation_peer_family(id) == 2`（rust/crates/protocol-bridge/src/directory.rs:286-309，
 *   规则见 wechat-ext-compat/src/peer_identity.rs:41-47）；
 * - 公众号 / 服务号：必须读到联系人资料里的 `businessKind`（`official` / `service`），
 *   它由 rust `directory::contact_view`（directory.rs:47-140）投影、存在本机通讯录缓存里；
 * - 单聊：family == 4 且没有 businessKind。
 *
 * 推导规则与 iOS `ConversationCategory.classify`（ios/App/DemoStore.swift:632-656）逐条一致：
 * family 1（内置）与 5（畸形 gh_）不分类；family 3（gh_ 商业号）没有 businessKind 时不分类；
 * `businessKind == "other"` 一律不分类。这类会话在选中任一分类时隐藏，与网页端
 * client-ui（main.tsx:983-985 `if (!category || !categories.includes(category)) return false`）一致。
 */
internal enum class ConversationCategory(val id: String, private val rawLabel: String) {
    DIRECT("dm", "单聊"),
    GROUP("group", "群聊"),
    OFFICIAL("official", "公众号"),
    SERVICE("service", "服务号");

    val label: String get() = tr(rawLabel)

    companion object {
        /** 持久化用 id → 枚举；未知 id 一律忽略（向前兼容）。 */
        fun fromId(id: String): ConversationCategory? = values().firstOrNull { it.id == id }
    }
}

/** rust `peer_identity::is_builtin_peer`（wechat-ext-compat/src/peer_identity.rs:4-39）。 */
private val BUILTIN_PEERS = setOf(
    "filehelper", "weixin", "weibo", "fmessage", "floatbottle", "medianote", "qmessage", "tmessage",
    "masssendapp", "newsapp", "blogapp", "qqmail", "qqsync", "lbsapp", "shakeapp",
    "brandsessionholder", "brandservicesessionholder", "appbrandcustomerservicemsg",
    "service_officialaccounts", "notifymessage", "notification_messages", "@placeholder_foldgroup",
    "@opencustomerservicemsg", "wa_app_kefu_message", "wxzhifu", "gh_22b87fa7cb3c",
    "gh_43f2581f6fd6", "gh_3dfda90e39d6", "gh_25d9ac85a4bc", "gh_579db1f2cf89",
)

/**
 * rust `xm_conversation_peer_family`（directory.rs:286-309）的 Kotlin 镜像：
 * 0 非法 · 1 内置 · 2 群聊 · 3 商业号候选（gh_ + 合法后缀）· 4 普通联系人 · 5 畸形 gh_。
 *
 * 安卓端 `native/XmNative.kt` 没有导出这个 FFI（iOS 直接调 `xm_conversation_peer_family`），
 * 所以这里按 rust 源码逐条镜像；改 rust 规则时必须同步这里。
 */
internal fun conversationPeerFamily(id: String): Int {
    if (id.isEmpty() || id.toByteArray(Charsets.UTF_8).size > 512) return 0
    if (id.any { it.isWhitespace() || it.isISOControl() }) return 0
    return when {
        id in BUILTIN_PEERS -> 1
        isGroupPeer(id) -> 2
        isBusinessCandidate(id) -> 3
        id.startsWith("gh_") -> 5
        else -> 4
    }
}

/** rust `peer_identity::is_group_peer`（peer_identity.rs:41-47）。 */
private fun isGroupPeer(id: String): Boolean =
    id.contains("@chatroom") ||
        (id.contains("@im.chatroom") && !id.contains("@openim") && !id.contains("@kefu.openim")) ||
        id.endsWith("@qy_g")

/** rust `directory::business_candidate`（directory.rs:258-270）。 */
private fun isBusinessCandidate(id: String): Boolean {
    if (id in BUILTIN_PEERS) return false
    if (!id.startsWith("gh_")) return false
    val suffix = id.removePrefix("gh_")
    if (suffix.isEmpty() || suffix.toByteArray(Charsets.UTF_8).size > 125) return false
    return suffix.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' }
}

/**
 * 会话分类；无法推导时返回 null（选中任一分类时隐藏）。
 *
 * [businessKind] 来自本机通讯录缓存的联系人资料（`ContactDirectoryStore` 的 profile），
 * 可能是 `official` / `service` / `other` 或 null（从未读过该联系人）。
 */
internal fun conversationCategory(id: String, businessKind: String?): ConversationCategory? {
    val family = conversationPeerFamily(id)
    if (family == 2) return ConversationCategory.GROUP
    if (family != 3 && family != 4) return null
    return when (businessKind) {
        "official" -> ConversationCategory.OFFICIAL
        "service" -> ConversationCategory.SERVICE
        "other" -> null
        else -> if (family == 4) ConversationCategory.DIRECT else null
    }
}

/** 多选胶囊的开关；顺序稳定（按枚举声明顺序），方便持久化与测试。 */
internal fun toggleConversationCategory(
    selected: Set<ConversationCategory>,
    category: ConversationCategory,
): Set<ConversationCategory> =
    if (category in selected) selected - category else selected + category

/**
 * 筛选只影响显示，不改任何服务端或本机数据。
 * [selected] 为空表示「全部」；非空时无法分类的会话隐藏。
 */
internal fun List<Conversation>.filteredBy(
    selected: Set<ConversationCategory>,
    categoryOf: (Conversation) -> ConversationCategory?,
): List<Conversation> {
    if (selected.isEmpty()) return this
    return filter { categoryOf(it) in selected }
}

/** 持久化编码：按枚举声明顺序写 id 数组，空选择写成空数组。 */
internal fun encodeCategories(selected: Set<ConversationCategory>): String {
    val array = JSONArray()
    ConversationCategory.values().filter { it in selected }.forEach { array.put(it.id) }
    return array.toString()
}

/** 持久化解码：任何解析失败都退回「全部」，不能让坏缓存把列表清空。 */
internal fun decodeCategories(raw: String?): Set<ConversationCategory> {
    if (raw.isNullOrBlank()) return emptySet()
    return runCatching {
        val array = JSONArray(raw)
        val ids = (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf { it.isNotEmpty() } }
        ConversationCategory.values().filter { it.id in ids }.toSet()
    }.getOrDefault(emptySet())
}
