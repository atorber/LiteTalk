package dev.agentwechat.litetalk.chat

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import dev.agentwechat.litetalk.i18n.tr

/**
 * 聊天页长按菜单、会话内多选、引用待发与「滚到顶部自动加载更早」的纯状态与规则。
 *
 * 这一层不依赖 Compose，也不发网络请求，便于在 instrumented 测试里做确定性验证；
 * [ChatScreen] 只负责把这些结果画出来并转发操作意图。
 *
 * 语义参照网页端 `packages/client-ui/src`（`message-actions.tsx`、
 * `message-selection.ts`、`quoted-reply.tsx`、`infinite-scroll-state.ts`），
 * 数值与文案按安卓端现状重新取值，视觉令牌一律使用 PyTheme。
 */

/** 网页端 `download-helpers.ts` 的 `MAX_SELECTED_MESSAGES`：会话内多选条数上限。 */
internal const val MAX_SELECTED_MESSAGES = 100

/**
 * 官方客户端允许撤回自己消息的时间窗（秒）。
 *
 * **这是 UI 侧的提前保护，不是协议里的硬约束**：Rust 的普通消息撤回路径
 * （`native_session.rs:7704 recall_once`）只校验账号、会话一致性、`server_id`
 * 的规范形式，以及 `local_id == text_send::client_id(source_operation)`，
 * 不做任何时间判断，超时完全由服务端拒绝（回执落在 `rejected`）。
 *
 * 仓库里能核实的 120 秒常量只有拍一拍的 `PAT_RECALL_WINDOW_SECS`
 * （`rust/crates/wechat-ext-compat/src/pat_projection.rs:9`）与拍一拍通知里的
 * `recallWindowSeconds`（`lib.rs:449`、`native_session.rs:6984`），
 * 普通消息沿用官方客户端常见的 2 分钟窗口。真机验证若发现服务端口径不同，
 * 只需要改这一个常量：它只决定菜单项是否可点，不影响其它动作。
 */
internal const val RECALL_WINDOW_SECONDS = 120L

/** 动作可用性。不可用时携带中文原因，菜单直接展示，不做猜测。 */
internal data class ActionAvailability(val enabled: Boolean, val reason: String? = null) {
    internal companion object {
        val available = ActionAvailability(true)
        fun unavailable(reason: String) = ActionAvailability(false, reason)
    }
}

/** 单个会话的选中集。ids 顺序即选择顺序，用于稳定的多选操作次序。 */
internal data class MessageSelection(val threadID: String, val ids: List<String> = emptyList()) {
    val count: Int get() = ids.size

    val full: Boolean get() = ids.size >= MAX_SELECTED_MESSAGES

    fun contains(id: String): Boolean = ids.any { it == id }
}

/**
 * 点选一条消息后的选中集：
 * - 当前没有选中集或会话不一致 → 以该条开启新的多选；
 * - 已选中 → 取消，取消最后一条时返回 null（退出多选态）；
 * - 未选中且已达 [MAX_SELECTED_MESSAGES] → 保持不变（网页端同样忽略）。
 */
internal fun MessageSelection?.toggle(threadID: String, id: String): MessageSelection? {
    val current = this?.takeIf { it.threadID == threadID }
        ?: return MessageSelection(threadID, listOf(id))
    if (current.contains(id)) {
        val rest = current.ids.filterNot { it == id }
        return if (rest.isEmpty()) null else MessageSelection(threadID, rest)
    }
    if (current.full) return current
    return MessageSelection(threadID, current.ids + id)
}

/** 切换会话或退出页面后，选中集必须清空：会话不一致直接丢弃。 */
internal fun MessageSelection?.scopedTo(threadID: String?): MessageSelection? {
    if (threadID == null) return null
    return this?.takeIf { it.threadID == threadID }
}

/** 选中集对应的消息，按时间正序（网页端 selectedMessages 同样按时间线顺序）。 */
internal fun MessageSelection?.rows(messages: List<ChatRow>): List<ChatRow> {
    val selection = this ?: return emptyList()
    if (selection.ids.isEmpty()) return emptyList()
    return messages.filter { selection.contains(it.id) }.sortedBy { it.timestamp }
}

/** 消息行 payload 的安全读取：同步可能下发损坏或已脱敏的 JSON。 */
internal fun ChatRow.payloadObject(): JSONObject =
    runCatching { JSONObject(payload) }.getOrDefault(JSONObject())

private val NUMERIC_SERVER_ID = Regex("[1-9][0-9]{0,19}")

/**
 * 服务端消息编号的规范形式：`quote_send::QuoteReference::validate` 与
 * `revoke::MessageRecall::for_source` 都要求「十进制 u64 > 0，且与自身
 * `to_string()` 完全一致」，即不允许前导零、不允许溢出。
 */
internal fun isCanonicalServerID(id: String?): Boolean {
    if (id == null || !id.matches(NUMERIC_SERVER_ID)) return false
    return (id.toULongOrNull() ?: 0uL) > 0uL
}

/**
 * 撤回所需的凭据：服务端消息编号 + 发送时的 operation / client_id。
 *
 * `recall` 请求的意图字段见 `rust/crates/protocol-bridge/src/native_session.rs:1139`
 * （`RecallIntent`），其中 `local_id` 必须等于 `text_send::client_id(source_operation)`
 * 的结果（同文件 `recall_once` 的校验），因此这里只读取已经落盘的 client_id，
 * 不在 UI 层重算（重算需要 JNI 调用，且会与出站队列的幂等键脱节）。
 */
internal data class RecallTokens(val serverID: String, val sourceOperation: String, val localID: Long)

/**
 * 从消息行解析撤回凭据。
 *
 * 出站队列行的 payload 就是 `send_text` 的请求体（含 `operation` / `client_id`）；
 * 服务端消息编号优先取 payload 的 `serverMessageID`（同步回执合并后的字段），
 * 其次取行 id（已落库消息的 id 即服务端编号）。
 */
internal fun recallTokens(row: ChatRow): RecallTokens? {
    val payload = row.payloadObject()
    val serverID = listOf(
        payload.optString("serverMessageID"),
        payload.optString("serverMessageId"),
        row.id,
    ).firstOrNull { it.matches(NUMERIC_SERVER_ID) && it.toULongOrNull()?.let { n -> n > 0uL } == true }
        ?: return null
    val operation = payload.optString("operation")
    if (operation.isBlank()) return null
    val clientID = payload.optLong("client_id", 0L)
    if (clientID !in 1L..0xffff_ffffL) return null
    return RecallTokens(serverID, operation, clientID)
}

/** 长按菜单里每个条目的可用性规则集合（网页端 message-actions.tsx 的逐项判定）。 */
internal object MessageActionRules {
    /** 已落库消息的服务端编号；出站队列行在回执合并前没有编号。 */
    fun serverID(row: ChatRow): String? {
        val payload = row.payloadObject()
        return listOf(
            payload.optString("serverMessageID"),
            payload.optString("serverMessageId"),
            row.id,
        ).firstOrNull { isCanonicalServerID(it) }
    }

    fun isRecalled(row: ChatRow): Boolean = row.payloadObject().optBoolean("recalled")

    /** 复制：只有纯文本消息可复制（媒体/卡片/系统通知行的正文只是摘要）。 */
    fun canCopy(row: ChatRow): ActionAvailability = when {
        isRecalled(row) -> ActionAvailability.unavailable(tr("消息已撤回"))
        row.body.isBlank() -> ActionAvailability.unavailable(tr("没有可复制的文本"))
        !isPlainTextMessage(row) -> ActionAvailability.unavailable(tr("该消息不是文本，无法复制"))
        else -> ActionAvailability.available
    }

    /**
     * 引用回复：判定与 `send_text.quote` 的接收条件逐条对齐
     * （`text_send.rs:419 QuoteOriginal::build`、`quote_send::QuoteReference::validate`），
     * 细节见 [QuoteRules]。
     */
    fun canReply(row: ChatRow, threadID: String, ownAccount: String? = null): ActionAvailability =
        QuoteRules.availability(row, threadID, ownAccount)

    /**
     * 撤回：仅自己发出的、未撤回的、带发送凭据且仍在 [RECALL_WINDOW_SECONDS] 窗口内的消息。
     * `nowSeconds` 显式传入，便于测试给出确定结果。
     */
    fun canRecall(row: ChatRow, nowSeconds: Long): ActionAvailability {
        if (isRecalled(row)) return ActionAvailability.unavailable(tr("消息已撤回"))
        if (!row.outgoing) return ActionAvailability.unavailable(tr("只能撤回自己发出的消息"))
        if (recallTokens(row) == null) {
            return ActionAvailability.unavailable(tr("缺少发送凭据（operation / client_id），撤回通道未接入"))
        }
        val sentAt = normalizeSeconds(row.timestamp)
        if (sentAt <= 0L) return ActionAvailability.unavailable(tr("缺少发送时间，无法判断撤回时限"))
        val elapsed = nowSeconds - sentAt
        if (elapsed > RECALL_WINDOW_SECONDS) {
            return ActionAvailability.unavailable(tr("超出可撤回时间（{0} 秒）", RECALL_WINDOW_SECONDS))
        }
        if (elapsed < -60L) return ActionAvailability.unavailable(tr("发送时间异常，无法撤回"))
        return ActionAvailability.available
    }

    /**
     * 收藏：按消息种类选择 `cloud_favorite_write.kind`（判定见 [favoriteDecision]）——
     * 纯文本 `save_text`、链接卡片 `save_link`、位置 `save_location`、
     * 图片 / 视频 `save_chat_media`（需要 `protectedPacket`）。
     * 语音与文件协议不支持收藏；已撤回一律不可用。
     *
     * [threadID] 是消息所在会话：位置与媒体收藏必须带上（Rust `chat_server_id` 校验），
     * 传 null 时这几类置灰。
     */
    fun canFavorite(row: ChatRow, threadID: String? = null): ActionAvailability {
        val decision = favoriteDecision(row, threadID)
        return decision.kind?.let { ActionAvailability.available }
            ?: ActionAvailability.unavailable(decision.reason ?: tr("该消息类型暂不支持收藏"))
    }

    /**
     * 转发：纯文本走 `send_forward_text`；图片 / 视频 / 文件 / 表情走合并记录的
     * `media` 条目；应用卡片 / 合并转发记录 / 名片 / 位置 / 网页链接走 `card` 条目；
     * 多选一律 `send_combined_forward`（种类见 [forwardEntryOf]）。
     *
     * 与 Rust 校验一致的门槛：缺 `serverID`、已撤回、群聊对方消息缺合法 `groupSenderID`
     * 都置灰。媒体条目还需要宿主提供纯本地资格探测 [forwardEligible]
     * （`MediaNative.forwardSourceEligible`，输入是 [ChatRequests.forwardSourceLookup]），
     * 未接入或不通过时置灰并写明原因；不在 Kotlin 侧重算 Rust 的判定。
     */
    fun canForward(
        row: ChatRow,
        threadID: String,
        ownAccount: String? = null,
        forwardEligible: ((String) -> Boolean)? = null,
    ): ActionAvailability {
        if (isRecalled(row)) return ActionAvailability.unavailable(tr("消息已撤回"))
        if (serverID(row) == null) return ActionAvailability.unavailable(tr("消息缺少服务端编号，无法转发"))
        val entry = forwardEntryOf(row)
            ?: return ActionAvailability.unavailable(forwardBlockReason(row))
        if (isGroupThread(threadID) && !row.outgoing && !isMemberIdentity(forwardSender(row))) {
            return ActionAvailability.unavailable(tr("群聊消息缺少发送者用户名，无法转发"))
        }
        if (entry.isMedia) {
            val media = forwardMediaOf(row) ?: return ActionAvailability.unavailable(forwardBlockReason(row))
            return mediaForwardAvailability(row, media, threadID, ownAccount, forwardEligible)
        }
        return ActionAvailability.available
    }

    fun canSelect(row: ChatRow): ActionAvailability = when {
        isRecalled(row) -> ActionAvailability.unavailable(tr("消息已撤回"))
        else -> ActionAvailability.available
    }

    /**
     * 下载/预览媒体：只有带媒体附件的消息可下载，入口仍是现有的
     * `MediaPreviewDialog` / `MessageFileDialog`，这里只决定菜单项是否可点。
     */
    fun canDownload(row: ChatRow): ActionAvailability = when {
        isRecalled(row) -> ActionAvailability.unavailable(tr("消息已撤回"))
        !hasDownloadableAttachment(row) -> ActionAvailability.unavailable(tr("该消息没有可下载的媒体文件"))
        else -> ActionAvailability.available
    }
}

/**
 * 图片 / 语音 / 文件附件的投影判定。
 *
 * 与改造前 `ChatScreen` 的 `hasPreviewMedia` / `hasFileAttachment` 同源：
 * 已撤回的行不再暴露附件，即使 payload 里仍有残留字段。
 */
internal fun hasPreviewAttachment(row: ChatRow): Boolean = runCatching {
    val payload = row.payloadObject()
    val video = payload.optJSONObject("attachedVideo")
    !payload.optBoolean("recalled") &&
        (payload.optJSONObject("attachedImage") != null ||
            payload.optJSONObject("attachedVoice") != null ||
            (video != null && MediaViewerItems.playableVideo(video)))
}.getOrDefault(false)

internal fun hasFileAttachment(row: ChatRow): Boolean = runCatching {
    val payload = row.payloadObject()
    !payload.optBoolean("recalled") && payload.optJSONObject("attachedFile") != null
}.getOrDefault(false)

internal fun hasDownloadableAttachment(row: ChatRow): Boolean =
    hasPreviewAttachment(row) || hasFileAttachment(row)

/**
 * 消息行里的发送者用户名（群聊转发与群聊引用都需要）。
 *
 * 同步投影下发的是 `groupSenderID`（`rust/crates/protocol-bridge/src/lib.rs:701`），
 * 不存在 `sender` / `senderUsername` 这类字段；为了兼容旧投影仍按顺序兜底尝试。
 * 取不到就返回 null，由调用方把对应菜单项置灰。
 */
internal fun forwardSender(row: ChatRow): String? {
    val payload = row.payloadObject()
    return listOf(
        payload.optString("groupSenderID"),
        payload.optString("sender"),
        payload.optString("senderUsername"),
        payload.optString("senderUserName"),
    ).firstOrNull { it.isNotBlank() }
}

/** 群会话判定，对齐 `wechat_ext_compat::peer_identity::is_group_peer`（peer_identity.rs:41-45）。 */
internal fun isGroupThread(threadID: String): Boolean =
    threadID.contains("@chatroom") ||
        (
            threadID.contains("@im.chatroom") &&
                !threadID.contains("@openim") &&
                !threadID.contains("@kefu.openim")
            ) ||
        threadID.endsWith("@qy_g")

private const val GROUP_NOTIFY_ALL = "notify@all"

/**
 * 群成员用户名判定，对齐 `text_send::member_identity`（text_send.rs:41-51）：
 * 非空、不超过 256 字节、不等于 `notify@all`、只含 ASCII 字母数字与 `_-@.`，
 * 且不能以 `@chatroom` / `@im.chatroom` 结尾（那是会话名而不是成员名）。
 */
internal fun isMemberIdentity(id: String?): Boolean {
    if (id.isNullOrEmpty()) return false
    if (id.toByteArray(Charsets.UTF_8).size > 256) return false
    if (id == GROUP_NOTIFY_ALL) return false
    if (id.endsWith("@chatroom") || id.endsWith("@im.chatroom")) return false
    return id.all { c ->
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-' || c == '@' || c == '.'
    }
}

/**
 * 纯文本消息：正文非空，且 payload 里没有任何富内容字段。
 *
 * `send_forward_text` / `save_text` 只能搬运正文文本；卡片、媒体、系统通知、拍一拍
 * 这类行即使带 `body` 摘要（例如「链接卡片」「撤回了一条消息」）也不该被当成文本
 * 转发或收藏，因此按字段名反查。字段名取自同步投影
 * （`rust/crates/protocol-bridge/src/lib.rs` 里 payload 的拼装处）。
 */
private val RICH_PAYLOAD_KEYS = listOf(
    "attachedImage", "attachedVoice", "attachedVideo", "attachedFile", "attachedSticker",
    "attachedContact", "attachedLocation", "attachedLink", "attachedForward", "attachedGroupNote",
    "applicationMessage", "forwardRich", "callHistory", "systemNoticeType", "patNotice",
)

internal fun isPlainTextMessage(row: ChatRow): Boolean {
    if (MessageActionRules.isRecalled(row)) return false
    if (row.body.isBlank()) return false
    val payload = row.payloadObject()
    return RICH_PAYLOAD_KEYS.none { key -> payload.has(key) && !payload.isNull(key) }
}

/** JSONObject 的字符串字段：缺失或 JSON null 都返回 null（`optString` 对 null 会给出 "null"）。 */
internal fun jsonString(obj: JSONObject, key: String): String? =
    if (obj.isNull(key)) null else obj.optString(key).takeIf { it.isNotBlank() }

/**
 * 转发条目种类（`combine_send.rs` 里 `Item.media` / `Item.card` 的分类）。
 * [isMedia] 的条目只能出现在合并记录里（`media requires a combined record`），
 * 其余按种类落到 `card` 条目或纯正文。
 */
internal enum class ForwardEntry(val isMedia: Boolean = false) {
    Text, Photo(true), Video(true), File(true), Sticker(true),
    RichCard, Record, Contact, Location, WebLink,
}

/** `forward_media::Media` 的安卓侧形状：`packet` 是消息 `protectedPacket` 的 base64。 */
internal data class ForwardMedia(
    val kind: ForwardEntry,
    val packet: String,
    val name: String? = null,
    val digest: String? = null,
)

/** 合并转发记录允许的原生子类型（`forward_record::record_type`，与 iOS `permitted` 一致）。 */
private val RECORD_FORWARD_APP_TYPES = setOf(19, 40)

/** 网页链接卡片的 `forwardAppType`（appmsg type 5）。 */
private const val WEB_LINK_APP_TYPE = 5

/**
 * 单条消息能成为哪种转发条目：返回（条目, 置灰原因），二者恰有一个非空。
 * 顺序与 iOS `reviewedCard` 一致：应用卡片 → 合并转发记录 → 名片 → 位置 → 网页链接 → 媒体。
 * 这里只做字段形状与完整性检查，协议级校验仍由 Rust `Draft::prepare` 在发送时完成。
 */
internal fun forwardClassification(row: ChatRow): Pair<ForwardEntry?, String> {
    val payload = row.payloadObject()
    payload.optJSONObject("forwardRich")?.let { rich ->
        return if (isForwardRichShape(rich)) ForwardEntry.RichCard to "" else null to tr("应用卡片数据不完整，无法转发")
    }
    if (!payload.isNull("applicationMessage")) return null to tr("该应用消息类型暂不支持转发")
    payload.optJSONObject("attachedForward")?.let { record ->
        if (record.optBoolean("truncated") || jsonString(record, "title") == null ||
            record.isNull("shareRecord") || record.isNull("transcript")
        ) {
            return null to tr("合并转发记录不完整，无法转发")
        }
        if (payload.optInt("forwardAppType") !in RECORD_FORWARD_APP_TYPES) {
            return null to tr("该合并转发记录暂不支持转发")
        }
        return ForwardEntry.Record to ""
    }
    payload.optJSONObject("attachedContact")?.let { contact ->
        if (contact.optString("cardKind") == "channels") return null to tr("视频号名片暂不支持转发")
        if (contact.optJSONObject("forwardInfo") == null) return null to tr("联系人名片数据不完整，无法转发")
        return ForwardEntry.Contact to ""
    }
    payload.optJSONObject("attachedLocation")?.let { location ->
        return if (isForwardableLocation(location)) ForwardEntry.Location to "" else null to tr("位置信息无效，无法转发")
    }
    payload.optJSONObject("attachedLink")?.let { link ->
        if (payload.optInt("forwardAppType") != WEB_LINK_APP_TYPE || jsonString(link, "kind") != "link") {
            return null to tr("该链接类型暂不支持转发（仅支持网页链接卡片）")
        }
        if (jsonString(link, "title") == null || jsonString(link, "url") == null) {
            return null to tr("链接卡片缺少标题或网址，无法转发")
        }
        return ForwardEntry.WebLink to ""
    }
    val (media, mediaReason) = forwardMedia(payload)
    if (media != null || mediaReason.isNotEmpty()) return media?.kind to mediaReason
    return if (isPlainTextMessage(row)) ForwardEntry.Text to "" else null to tr("该消息类型暂不支持转发")
}

/** 单条消息能成为的转发条目；不能转发时为 null，原因见 [forwardBlockReason]。 */
internal fun forwardEntryOf(row: ChatRow): ForwardEntry? = forwardClassification(row).first

/** 消息不能转发时的中文原因（可用于转发时返回「该消息类型暂不支持转发」）。 */
internal fun forwardBlockReason(row: ChatRow): String =
    forwardClassification(row).second.ifBlank { tr("该消息类型暂不支持转发") }

/** 消息携带的媒体转发数据（图片 / 视频 / 文件 / 表情）；不是媒体或不完整时为 null。 */
internal fun forwardMediaOf(row: ChatRow): ForwardMedia? = forwardMedia(row.payloadObject()).first

/**
 * 媒体条目与置灰原因；没有媒体附件时二者皆为空（由调用方继续判断文本 / 其它类型）。
 * 要求与 `forward_media::Media::source` / `xm_forward_source_eligible` 一致：
 * 媒体必须带 `protectedPacket`，文件名不能是私有名片信封（`.xmepriv`）。
 */
internal fun forwardMedia(payload: JSONObject): Pair<ForwardMedia?, String> {
    payload.optJSONObject("attachedImage")?.let { image ->
        val packet = jsonString(image, "protectedPacket")
        return if (packet == null) null to tr("图片尚未同步完整，无法转发") else ForwardMedia(ForwardEntry.Photo, packet) to ""
    }
    payload.optJSONObject("attachedVideo")?.let { video ->
        val packet = jsonString(video, "protectedPacket")
        return if (packet == null || !MediaViewerItems.playableVideo(video)) {
            null to tr("视频尚未同步完整，无法转发")
        } else {
            ForwardMedia(ForwardEntry.Video, packet) to ""
        }
    }
    payload.optJSONObject("attachedFile")?.let { file ->
        val name = jsonString(file, "name") ?: return null to tr("文件数据不完整，无法转发")
        if (isPrivateFileEnvelope(name)) return null to tr("私有文件信封不能转发")
        val packet = jsonString(file, "protectedPacket")
        return if (packet == null) null to tr("文件尚未同步完整，无法转发") else ForwardMedia(ForwardEntry.File, packet, name) to ""
    }
    payload.optJSONObject("attachedSticker")?.let { sticker ->
        val packet = jsonString(sticker, "protectedPacket")
        val digest = jsonString(sticker, "digest")
        return if (packet == null || digest == null) {
            null to tr("表情数据不完整，无法转发")
        } else {
            ForwardMedia(ForwardEntry.Sticker, packet, digest = digest) to ""
        }
    }
    payload.optJSONObject("attachedVoice")?.let { return null to tr("语音消息暂不支持转发") }
    payload.optJSONObject("attachedGroupNote")?.let { return null to tr("群公告暂不支持转发") }
    payload.optJSONObject("callHistory")?.let { return null to tr("通话记录不能转发") }
    if (!payload.isNull("systemNoticeType")) return null to tr("系统通知不能转发")
    if (!payload.isNull("patNotice")) return null to tr("拍一拍消息不能转发")
    return null to ""
}

/** 私有名片信封判定，逐字对齐 `forward_media.rs:102 private_envelope`。 */
internal fun isPrivateFileEnvelope(name: String): Boolean {
    if (!name.endsWith(".xmepriv")) return false
    val id = name.removeSuffix(".xmepriv")
    if (id.length != 36) return false
    return id.indices.all { index ->
        val c = id[index]
        when (index) {
            8, 13, 18, 23 -> c == '-'
            else -> c in '0'..'9' || c in 'a'..'f'
        }
    }
}

/**
 * 应用卡片的结构检查（`forward_app::Share`：整数 `kind`、值为字符串的 `fields` /
 * `identity`、布尔 `separate`）。投影写入的 `forwardRich` 由 Rust 生成，
 * 这里只确认形状能原样回传；内容合法性由 Rust `Share::project` 再校验。
 */
internal fun isForwardRichShape(rich: JSONObject): Boolean {
    if (rich.opt("kind") !is Int && rich.opt("kind") !is Long) return false
    fun stringMap(value: Any?): Boolean =
        value is JSONObject && value.keys().asSequence().all { value.opt(it) is String }
    return stringMap(rich.opt("fields")) && stringMap(rich.opt("identity")) && rich.opt("separate") is Boolean
}

/** 位置卡片可转发：坐标有限且在范围内，文本字段不含控制字符且不超长（Rust `Pin::project` 同样校验）。 */
internal fun isForwardableLocation(location: JSONObject): Boolean {
    val lat = location.optDouble("latitude", Double.NaN)
    val lng = location.optDouble("longitude", Double.NaN)
    if (!lat.isFinite() || !lng.isFinite() || lat !in -90.0..90.0 || lng !in -180.0..180.0) return false
    return listOf("name" to 4096, "address" to 4096, "mapType" to 1024, "poiId" to 1024).all { (key, maxBytes) ->
        isQuoteTextValid(jsonString(location, key) ?: "", maxBytes, allowEmpty = true)
    }
}

/**
 * 媒体转发的可用性：必须由宿主提供纯本地资格探测 [forwardEligible]
 * （`MediaNative.forwardSourceEligible`，输入是 [ChatRequests.forwardSourceLookup]），
 * 探测不通过或抛异常都置灰；不在 Kotlin 侧重算 Rust 的判定。
 */
internal fun mediaForwardAvailability(
    row: ChatRow,
    media: ForwardMedia,
    threadID: String,
    ownAccount: String?,
    forwardEligible: ((String) -> Boolean)?,
): ActionAvailability {
    if (forwardEligible == null) return ActionAvailability.unavailable(tr("媒体转发资格检查未接入，无法转发"))
    if (ownAccount.isNullOrBlank() || threadID.isBlank() || ownAccount == threadID) {
        return ActionAvailability.unavailable(tr("媒体转发需要有效的会话与账号信息"))
    }
    val lookup = ChatRequests.forwardSourceLookup(row, media, threadID, ownAccount).toString()
    val eligible = runCatching { forwardEligible(lookup) }.getOrDefault(false)
    return if (eligible) {
        ActionAvailability.available
    } else {
        ActionAvailability.unavailable(tr("该媒体记录不满足转发条件（可能已过期或格式不受支持），无法转发"))
    }
}

/** 收藏写入种类（`cloud_favorite_write.kind`）；[mediaKind] 是 `save_chat_media.media_kind`。 */
internal enum class FavoriteKind(val wireKind: String, val mediaKind: String? = null) {
    Text("save_text"), Link("save_link"), Location("save_location"),
    Image("save_chat_media", "image"), Video("save_chat_media", "video"),
}

/** 收藏判定：[kind] 为 null 时 [reason] 给出置灰原因。 */
internal data class FavoriteDecision(val kind: FavoriteKind?, val reason: String?)

private fun favoriteBlocked(reason: String) = FavoriteDecision(null, reason)

/**
 * 按消息种类选择收藏写入方式（与 Rust `CloudFavoriteWrite` 的 kind 契约逐字对应）：
 * 纯文本 `save_text`、网页链接卡片 `save_link`（`attachedLink` 的 `title` + `url`）、
 * 位置 `save_location`（`attachedLocation`）、图片 / 视频 `save_chat_media`
 * （需要 `protectedPacket`，视频还要可播放的 `copies`）。
 * 位置与媒体收藏需要 [threadID] 与 `serverID`（Rust `chat_server_id` 校验）。
 * 语音、文件、表情协议不支持收藏；已撤回一律不可用。
 */
internal fun favoriteDecision(row: ChatRow, threadID: String?): FavoriteDecision {
    if (MessageActionRules.isRecalled(row)) return favoriteBlocked(tr("消息已撤回"))
    val payload = row.payloadObject()
    if (payload.optJSONObject("attachedVoice") != null || payload.optJSONObject("attachedFile") != null) {
        return favoriteBlocked(tr("微信协议暂不支持收藏语音或文件"))
    }
    if (payload.optJSONObject("attachedSticker") != null) return favoriteBlocked(tr("微信协议暂不支持收藏表情"))
    if (isPlainTextMessage(row)) return FavoriteDecision(FavoriteKind.Text, null)
    fun needsChatSource(kind: FavoriteKind): FavoriteDecision = when {
        threadID.isNullOrBlank() -> favoriteBlocked(tr("缺少会话信息，无法收藏"))
        MessageActionRules.serverID(row) == null -> favoriteBlocked(tr("消息缺少服务端编号，无法收藏"))
        else -> FavoriteDecision(kind, null)
    }
    payload.optJSONObject("attachedLink")?.let { link ->
        if (jsonString(link, "kind") == "channels") return favoriteBlocked(tr("视频号内容暂不支持收藏"))
        if (jsonString(link, "url") == null) return favoriteBlocked(tr("链接卡片缺少网址，无法收藏"))
        if (jsonString(link, "title") == null) return favoriteBlocked(tr("链接卡片缺少标题，无法收藏"))
        return FavoriteDecision(FavoriteKind.Link, null)
    }
    payload.optJSONObject("attachedLocation")?.let { location ->
        if (!isForwardableLocation(location)) return favoriteBlocked(tr("位置坐标无效，无法收藏"))
        return needsChatSource(FavoriteKind.Location)
    }
    payload.optJSONObject("attachedImage")?.let { image ->
        if (jsonString(image, "protectedPacket") == null) return favoriteBlocked(tr("图片尚未同步完整，无法收藏"))
        return needsChatSource(FavoriteKind.Image)
    }
    payload.optJSONObject("attachedVideo")?.let { video ->
        if (jsonString(video, "protectedPacket") == null || !MediaViewerItems.playableVideo(video)) {
            return favoriteBlocked(tr("视频尚未同步完整，无法收藏"))
        }
        return needsChatSource(FavoriteKind.Video)
    }
    return favoriteBlocked(tr("该消息类型暂不支持收藏"))
}

/**
 * 引用发送的接收条件，逐条对齐 Rust 侧：
 * - `text_send.rs:419 QuoteOriginal::build`：`thread == recipient`、`body` ≤ 16 KiB UTF-8；
 *   自己发的消息必须是群/非群都 `group_sender = None`；对方发的群聊消息必须带合法
 *   `group_sender`（且不等于自己）；对方发的单聊消息不能带 `group_sender`；
 * - `wechat_protocol::quote_send::QuoteReference::validate`：`server_id` 规范 u64 > 0，
 *   `sent_at`（= `created_at`）> 0 且 ≤ i32::MAX，`display_name` / `content` 非空且受长度与
 *   控制字符限制。
 */
internal object QuoteRules {
    const val MAX_BODY_BYTES = 16 * 1024
    const val MAX_CONTENT_BYTES = 128 * 1024
    const val MAX_DISPLAY_NAME_BYTES = 16 * 1024
    const val MAX_SENT_AT = Int.MAX_VALUE.toLong()

    fun availability(row: ChatRow, threadID: String, ownAccount: String?): ActionAvailability {
        if (MessageActionRules.isRecalled(row)) return ActionAvailability.unavailable(tr("消息已撤回"))
        if (!isCanonicalServerID(MessageActionRules.serverID(row))) {
            return ActionAvailability.unavailable(tr("消息缺少服务端编号，无法引用"))
        }
        if (row.body.isBlank()) return ActionAvailability.unavailable(tr("没有可引用的内容"))
        if (row.body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) {
            return ActionAvailability.unavailable(tr("消息内容过长，无法引用"))
        }
        if (!isQuoteTextValid(row.body, MAX_CONTENT_BYTES, allowEmpty = false)) {
            return ActionAvailability.unavailable(tr("消息含有无法引用的控制字符"))
        }
        val sentAt = normalizeSeconds(row.timestamp)
        if (sentAt <= 0L || sentAt > MAX_SENT_AT) {
            return ActionAvailability.unavailable(tr("消息时间无效，无法引用"))
        }
        if (!row.outgoing && isGroupThread(threadID)) {
            if (!isMemberIdentity(forwardSender(row))) {
                return ActionAvailability.unavailable(tr("群聊消息缺少发送者用户名，无法引用"))
            }
            if (ownAccount != null && forwardSender(row) == ownAccount) {
                return ActionAvailability.unavailable(tr("群聊引用的发送者不能是自己"))
            }
        }
        return ActionAvailability.available
    }

    /** 是否允许在快速发送时带上 `quote` 字段（真正的拒绝由 Rust 侧再校验一次）。 */
    fun canBuildQuote(row: ChatRow, threadID: String, ownAccount: String?, recipient: String): Boolean {
        if (recipient != threadID) return false
        return availability(row, threadID, ownAccount).enabled
    }
}

/** 引用的 `display_name` / `content` 文本要求（quote_send::valid_text）。 */
internal fun isQuoteTextValid(text: String, maxBytes: Int, allowEmpty: Boolean): Boolean {
    if (text.isEmpty()) return allowEmpty
    if (text.toByteArray(Charsets.UTF_8).size > maxBytes) return false
    return text.none { c -> (c < ' ' && c != '\t' && c != '\n' && c != '\r') || c == '\uFFFE' || c == '\uFFFF' }
}

/**
 * 待发引用（网页端 `PendingQuote` / `QuotedReply` 的安卓等价物）。
 *
 * [serverID] 是 `quote.server_id`；[messageID] 是本机行 id，用于点引用条跳回原消息。
 * [groupSender] 只在该消息是「对方在群聊里发的」时带上（`QuoteInput.group_sender`）。
 */
internal data class QuoteTarget(
    val threadID: String,
    val messageID: String,
    val serverID: String,
    val body: String,
    val sentAt: Long,
    val outgoing: Boolean,
    val groupSender: String? = null,
) {
    /** 引用条上的发送者：自己显示「我」，对方显示会话标题。 */
    fun senderLabel(threadTitle: String): String =
        if (outgoing) tr("我") else groupSender?.takeIf { it.isNotBlank() } ?: threadTitle.ifBlank { threadID }

    val summary: String get() = quoteSummary(body)
}

/**
 * 由消息行构造待发引用；判定与 [QuoteRules] 一致，不可引用时返回 null。
 * `groupSender` 只在「对方 + 群聊」时保留，其余情况为 null（不写这个 JSON 字段）。
 */
internal fun quoteTargetOf(row: ChatRow, threadID: String, ownAccount: String? = null): QuoteTarget? {
    if (!QuoteRules.availability(row, threadID, ownAccount).enabled) return null
    val serverID = MessageActionRules.serverID(row) ?: return null
    return QuoteTarget(
        threadID = threadID,
        messageID = row.id,
        serverID = serverID,
        body = row.body,
        sentAt = normalizeSeconds(row.timestamp),
        outgoing = row.outgoing,
        groupSender = if (!row.outgoing && isGroupThread(threadID)) forwardSender(row) else null,
    )
}

/** 引用条摘要：折叠空白、单行、超长截断（网页端 `preview.text` 的安卓等价物）。 */
internal fun quoteSummary(body: String, limit: Int = 60): String {
    val single = body.replace(Regex("\\s+"), " ").trim()
    if (single.isEmpty()) return tr("消息")
    return if (single.length <= limit) single else single.take(limit) + "…"
}

/** 行时间戳可能是秒或毫秒；统一切换成秒（`quote.sent_at`、`recall.created_at` 都是 u32 秒）。 */
internal fun normalizeSeconds(timestamp: Long): Long =
    if (timestamp >= 10_000_000_000L) timestamp / 1_000 else timestamp

/** 转发卡片要求 `time_label` 正好 19 字符的 `yyyy-MM-dd HH:mm:ss`（`combine_send.rs` 校验）。 */
internal fun forwardTimeLabel(timestamp: Long): String {
    if (timestamp <= 0L) return ""
    val millis = if (timestamp < 10_000_000_000L) timestamp * 1_000 else timestamp
    return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))
}

/** 发送/撤回/收藏回执里的统一结果词（Rust 侧 kind() 与 cloudFavoriteWrite.outcome 同值域）。 */
internal enum class ChatSendOutcome {
    Accepted,
    Rejected,
    NotSubmitted,
    NeedsReview,
    Unknown,
    ;

    internal companion object {
        fun of(value: String): ChatSendOutcome = when (value) {
            "accepted" -> Accepted
            "rejected" -> Rejected
            "not_submitted" -> NotSubmitted
            "needs_review" -> NeedsReview
            else -> Unknown
        }
    }
}

/** 结果对应的中文提示；不确定态明确禁止重试。 */
internal fun ChatSendOutcome.notice(action: String): String = when (this) {
    ChatSendOutcome.Accepted -> tr("{0}已受理", action)
    ChatSendOutcome.Rejected -> tr("{0}被拒绝", action)
    ChatSendOutcome.NotSubmitted -> tr("{0}未提交", action)
    ChatSendOutcome.NeedsReview -> tr("{0}结果待确认，请先核对，不要重试", action)
    ChatSendOutcome.Unknown -> tr("{0}结果未知，请先核对", action)
}

/**
 * 滚到顶部自动加载更早消息的判定，对应网页端 `shouldTriggerInfiniteLoad`
 * （`infinite-scroll-state.ts`）：无错误、无进行中请求、`lastAutoCursor != cursor`。
 *
 * 这里额外要求 `hasOlder`（没有更早记录时不再请求）、`atOldest`（列表真的在最旧一端）
 * 与 `armed`（用户必须真的离开过最旧一端再回来，避免一页加载完就一路连发到底）。
 */
internal object HistoryAutoLoad {
    /** 时间线最旧一条已落库消息的 id；出站队列行不代表历史边界。 */
    fun cursor(messages: List<ChatRow>): String? =
        messages.lastOrNull { !it.id.startsWith("outbox:") }?.id

    fun shouldTrigger(
        hasOlder: Boolean,
        cursor: String?,
        lastAutoCursor: String?,
        atOldest: Boolean,
        inFlight: Boolean,
        failed: Boolean,
        armed: Boolean = true,
    ): Boolean {
        if (!hasOlder || !atOldest || inFlight || failed || !armed) return false
        if (cursor == null) return false
        return cursor != lastAutoCursor
    }
}

/** 自动加载请求的结算：游标前移（拿到更早页）或 `hasOlder` 关闭都算推进，否则判定停滞。 */
internal enum class AutoLoadOutcome { Pending, Advanced, Stalled }

internal fun autoLoadOutcome(requestedCursor: String?, currentCursor: String?, hasOlder: Boolean): AutoLoadOutcome =
    when {
        requestedCursor == null -> AutoLoadOutcome.Pending
        currentCursor != null && currentCursor != requestedCursor -> AutoLoadOutcome.Advanced
        !hasOlder -> AutoLoadOutcome.Advanced
        else -> AutoLoadOutcome.Stalled
    }
