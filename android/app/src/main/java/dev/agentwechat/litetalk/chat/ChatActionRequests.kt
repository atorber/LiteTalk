package dev.agentwechat.litetalk.chat

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import dev.agentwechat.litetalk.i18n.tr

/**
 * 聊天页动作的协议适配层：把菜单意图翻译成 Rust bridge 的 `Request` 变体。
 *
 * 字段形状逐项核对自 `rust/crates/protocol-bridge/src/session_ffi.rs`：
 * - `SendText`（:1103）与 `QuoteInput`（:451）；
 * - `Recall`（:1074）+ `RecallIntent`（`native_session.rs:1139`）；
 * - `CloudFavoriteWrite`（:653）+ `CloudFavoriteWrite` 命令体（`native_session_favorites.rs:40`）；
 * - `SendForwardText`（:750）/`SendCombinedForward`（:762）+ `combine_send.rs` 的
 *   `ForwardText`（:96）/`Draft`（:62）/`Item`（:13）。
 *
 * 这些函数是纯构造，不调用宿主；实际派发由 [ChatActionHost.call] 完成。
 *
 * 注意：`account` / `generation` 的注入规则来自 `InboxController.bindFeatureRequest`
 * （`workspace/InboxController.kt:532`）——`send_text`、`recall`、`cloud_favorite_write`
 * 的顶层 `account` 由宿主补齐（`recall` 的意图体里仍需显式 account，见下）；
 * `send_forward_text` / `send_combined_forward` 的 `draft.account` 不会被注入，必须自带。
 */
internal data class FavoriteTarget(val id: Long, val sequence: Long)

/** 「分享名片」对话框的一行候选：ordinary 联系人 id 与展示名。 */
internal data class ContactCardChoice(val username: String, val name: String)

/** 「音乐卡片」对话框的可选字段；空串在构造时省略，不写 null。 */
internal data class MusicShareFields(
    val title: String,
    val url: String,
    val singer: String? = null,
    val album: String? = null,
    val coverUrl: String? = null,
    val dataUrl: String? = null,
    val lyric: String? = null,
    val durationMs: Long? = null,
)

internal object ChatRequests {
    /**
     * `send_text` + `quote`：引用回复的唯一发送形状。
     *
     * 顶层 `account` / `generation` 由宿主补齐；`quote.sent_at` 为 u32 秒，
     * `quote.group_sender` 仅在群聊引用时出现（`QuoteInput.group_sender: Option<String>`
     * 配合 `deny_unknown_fields`，不需要时不能写 null，只能省略）。
     */
    fun sendTextWithQuote(
        recipient: String,
        body: String,
        operation: String,
        clientID: Long,
        createdAt: Long,
        quote: QuoteTarget,
    ): JSONObject = JSONObject()
        .put("action", "send_text")
        .put("operation", operation)
        .put("recipient", recipient)
        .put("confirmed_recipient", recipient)
        .put("body", body)
        .put("client_id", clientID)
        .put("created_at", createdAt)
        .put("mentions", JSONArray())
        .put("mention_everyone", false)
        .put("quote", quoteObject(quote))

    /**
     * `send_text` 的 `quote` 字段（`session_ffi.rs:451 QuoteInput`）。
     *
     * `group_sender` 只在「对方发的群聊消息」出现：`text_send.rs:419 QuoteOriginal::build`
     * 对 outgoing 返回 None（此时一旦带上 group_sender 就直接拒绝发送），
     * 而 `QuoteInput` 用了 `deny_unknown_fields`，所以不需要时只能省略这个键。
     */
    fun quoteObject(quote: QuoteTarget): JSONObject {
        val sentAt = normalizeSeconds(quote.sentAt).coerceIn(1L, 0xffff_ffffL)
        return JSONObject()
            .put("thread", quote.threadID)
            .put("server_id", quote.serverID)
            .put("body", quote.body)
            .put("sent_at", sentAt)
            .put("outgoing", quote.outgoing)
            .also { json ->
                if (!quote.outgoing) {
                    quote.groupSender?.takeIf { it.isNotBlank() }?.let { json.put("group_sender", it) }
                }
            }
    }

    /**
     * `recall`（`session_ffi.rs:1074`）：`intent.created_at` 是原消息的发送时间（秒），
     * `intent.local_id` 必须等于 `text_send::client_id(source_operation)` 的结果。
     * 同一会话同一 server_id 只会尝试一次，重复调用会得到 `needs_review`，不可重试。
     */
    fun recall(
        account: String,
        recipient: String,
        tokens: RecallTokens,
        createdAt: Long,
    ): JSONObject = JSONObject()
        .put("action", "recall")
        .put(
            "intent",
            JSONObject()
                .put("account", account)
                .put("recipient", recipient)
                .put("confirmed_recipient", recipient)
                .put("server_id", tokens.serverID)
                .put("source_operation", tokens.sourceOperation)
                .put("local_id", tokens.localID)
                .put("created_at", normalizeSeconds(createdAt).coerceIn(1L, 0xffff_ffffL)),
        )

    /**
     * `cloud_favorite_write`（`session_ffi.rs:653`）的通用外壳。
     * `operation` 为 32 位小写十六进制（Rust 会拒绝重复的 operation，调用方每次取新值）；
     * `kind` 决定 `command` 里允许出现哪些字段（Rust 侧 `deny_unknown_fields`）。
     */
    private fun favoriteWrite(
        operation: String,
        kind: String,
        fill: JSONObject.() -> Unit = {},
    ): JSONObject = JSONObject()
        .put("action", "cloud_favorite_write")
        .put(
            "command",
            JSONObject().put("kind", kind).put("operation", operation).apply { fill() },
        )

    /**
     * `save_text`（`native_session_favorites.rs:512`）：文本收藏沿用 App 现有形状
     * （`favorites/CloudFavoriteCreate.kt:111` 的 `kind = "save_text"`），
     * `operation` 为 32 位小写十六进制，Rust 侧取前 16 位作为 nonce
     * （`native_session_favorites.rs:687 source_id`）。
     */
    fun saveFavoriteText(operation: String, text: String): JSONObject =
        favoriteWrite(operation, FavoriteKind.Text.wireKind) { put("text", text) }

    /** `save_link`（`native_session_favorites.rs:520`）：`title` 是标题，`address` 是网址。 */
    fun saveFavoriteLink(operation: String, title: String, address: String): JSONObject =
        favoriteWrite(operation, FavoriteKind.Link.wireKind) {
            put("title", title)
            put("address", address)
        }

    /**
     * 聊天消息收藏的公共来源字段（`native_session_favorites.rs:1030 chat_message_source`）：
     * `thread` / 规范 server_id / sender / outgoing / created_at。
     * 群聊的 sender 是真实发送者用户名，单聊协议忽略 sender（传空串）。
     */
    private fun favoriteChatCommand(
        operation: String,
        kind: String,
        row: ChatRow,
        threadID: String,
        ownAccount: String,
    ): JSONObject? {
        if (ownAccount.isBlank()) return null
        if (threadID.isEmpty() || threadID.length > 4096 || threadID.any { it.isISOControl() }) return null
        val serverID = MessageActionRules.serverID(row) ?: return null
        if (!isCanonicalServerID(serverID)) return null
        val sender = when {
            !isGroupThread(threadID) -> ""
            row.outgoing -> ownAccount
            else -> forwardSender(row).orEmpty()
        }
        if (sender.toByteArray(Charsets.UTF_8).size > 4096) return null
        if (sender.any { it.isISOControl() }) return null
        return JSONObject()
            .put("kind", kind)
            .put("operation", operation)
            .put("thread", threadID)
            .put("server_id", serverID)
            .put("sender", sender)
            .put("outgoing", row.outgoing)
            .put("created_at", normalizeSeconds(row.timestamp).coerceIn(1L, 0xffff_ffffL))
    }

    /**
     * `save_location`（`native_session_favorites.rs:1068 chat_location_item`）：
     * 坐标与文字来自投影的 `attachedLocation`（camelCase）。注意 Rust 收藏命令的字段别名：
     * `label` ← address、`poiname` ← name、`poiid` ← poiId；`mapType` 没有对应字段，不能带。
     */
    fun saveFavoriteLocation(
        operation: String,
        row: ChatRow,
        threadID: String,
        ownAccount: String,
    ): JSONObject? {
        val location = row.payloadObject().optJSONObject("attachedLocation") ?: return null
        if (!isForwardableLocation(location)) return null
        val command = favoriteChatCommand(operation, "save_location", row, threadID, ownAccount) ?: return null
        command
            .put("lat", location.optDouble("latitude"))
            .put("lng", location.optDouble("longitude"))
        jsonString(location, "name")?.let { command.put("poiname", it) }
        jsonString(location, "address")?.let { command.put("label", it) }
        jsonString(location, "poiId")?.let { command.put("poiid", it) }
        (location.opt("scale") as? Number)?.let { command.put("scale", it.toInt()) }
        return JSONObject().put("action", "cloud_favorite_write").put("command", command)
    }

    /**
     * `save_chat_media`（`native_session_favorites.rs:704 chat_media_item`）：
     * `packet` 是消息 `protectedPacket` 的原样 base64，Rust 端会解码并核对它属于该会话/消息；
     * 视频另带秒数。图片/视频是否可收藏由 [favoriteDecision] 判定。
     */
    fun saveFavoriteChatMedia(
        operation: String,
        row: ChatRow,
        threadID: String,
        ownAccount: String,
        kind: FavoriteKind,
    ): JSONObject? {
        val mediaKind = kind.mediaKind ?: return null
        val payload = row.payloadObject()
        val media = when (kind) {
            FavoriteKind.Image -> payload.optJSONObject("attachedImage")
            FavoriteKind.Video -> payload.optJSONObject("attachedVideo")
            else -> null
        } ?: return null
        val packet = jsonString(media, "protectedPacket") ?: return null
        if (kind == FavoriteKind.Video && !MediaViewerItems.playableVideo(media)) return null
        val command = favoriteChatCommand(operation, "save_chat_media", row, threadID, ownAccount) ?: return null
        command.put("media_kind", mediaKind).put("packet", packet)
        if (kind == FavoriteKind.Video) {
            (media.opt("seconds") as? Number)?.toLong()?.takeIf { it in 1L..0xffff_ffffL }?.let { command.put("seconds", it) }
        }
        return JSONObject().put("action", "cloud_favorite_write").put("command", command)
    }

    /** 单条收藏管理命令（`native_session_favorites.rs:529`）：`id` + `sequence` 乐观并发定位。 */
    private fun favoriteMutation(operation: String, kind: String, id: Long, sequence: Long): JSONObject =
        favoriteWrite(operation, kind) {
            put("id", id)
            put("sequence", sequence)
        }

    fun deleteFavorite(operation: String, id: Long, sequence: Long): JSONObject =
        favoriteMutation(operation, "delete", id, sequence)

    fun editFavoriteText(operation: String, id: Long, sequence: Long, text: String): JSONObject =
        favoriteMutation(operation, "edit_text", id, sequence).also {
            it.getJSONObject("command").put("text", text)
        }

    fun editFavoriteLink(operation: String, id: Long, sequence: Long, title: String, address: String): JSONObject =
        favoriteMutation(operation, "edit_link", id, sequence).also {
            it.getJSONObject("command").put("title", title).put("address", address)
        }

    fun setFavoriteTags(operation: String, id: Long, sequence: Long, tags: List<String>): JSONObject =
        favoriteMutation(operation, "tags", id, sequence).also {
            it.getJSONObject("command").put("tags", JSONArray(tags))
        }

    /**
     * `delete_batch`（`native_session_favorites.rs:393`）：targets 2..=100 条、id 严格升序。
     * 这里先按 id 排序再写，避免调用方从选中集合任意顺序拼出注定被拒的请求。
     */
    fun deleteFavorites(operation: String, targets: List<FavoriteTarget>): JSONObject =
        favoriteWrite(operation, "delete_batch") { put("targets", favoriteTargets(targets)) }

    /** `add_tags_batch`（`native_session_favorites.rs:439`）：批量给收藏加同一组标签（1..=12 个）。 */
    fun addFavoriteTagsBatch(
        operation: String,
        targets: List<FavoriteTarget>,
        tags: List<String>,
    ): JSONObject = favoriteWrite(operation, "add_tags_batch") {
        put("targets", favoriteTargets(targets))
        put("tags", JSONArray(tags))
    }

    private fun favoriteTargets(targets: List<FavoriteTarget>): JSONArray =
        JSONArray().also { array ->
            targets.sortedBy { it.id }.forEach { target ->
                array.put(JSONObject().put("id", target.id).put("sequence", target.sequence))
            }
        }

    /**
     * `send_forward_text`（`session_ffi.rs:750`）：单条转发。
     * `draft.account` 不会被宿主注入，必须由调用方提供自己的账号；
     * `source` 是来源会话、`recipient` 是目标会话，三者必须互不相同
     * （`combine_send.rs:96 ForwardText::prepare`）。
     */
    fun forwardText(
        account: String,
        source: String,
        recipient: String,
        operation: String,
        clientID: Long,
        createdAt: Long,
        body: String,
        part: Int,
        count: Int,
        sourceID: String? = null,
    ): JSONObject = JSONObject()
        .put("action", "send_forward_text")
        .put(
            "draft",
            JSONObject()
                .put("account", account)
                .put("source", source)
                .put("recipient", recipient)
                .put("confirmed_recipient", recipient)
                .put("operation", operation)
                .put("created_at", createdAt)
                .put("client_id", clientID)
                .put("body", body)
                .put("part", part)
                .put("count", count)
                .also { json -> sourceID?.takeIf { it.isNotBlank() }?.let { json.put("source_id", it) } },
        )

    /**
     * `send_combined_forward`（`session_ffi.rs:762`）：多条合并转发。
     * `draft.operation` 必须是带连字符的 36 位 UUID，`items` 限 1..=100，
     * `title` 非空（`combine_send.rs:62 Draft::prepare`）。
     */
    fun combinedForward(
        account: String,
        source: String,
        recipient: String,
        operation: String,
        createdAt: Long,
        title: String,
        items: List<JSONObject>,
    ): JSONObject = JSONObject()
        .put("action", "send_combined_forward")
        .put(
            "draft",
            JSONObject()
                .put("account", account)
                .put("source", source)
                .put("recipient", recipient)
                .put("operation", operation)
                .put("created_at", createdAt)
                .put("title", title)
                .put("items", JSONArray(items)),
        )

    /** `send_saved_*_forward` 的公共 draft 形状（`combine_send.rs:62 Draft`，无 confirmed_recipient）。 */
    private fun reviewedForward(
        action: String,
        account: String,
        source: String,
        recipient: String,
        operation: String,
        createdAt: Long,
        title: String,
        items: List<JSONObject>,
    ): JSONObject = JSONObject()
        .put("action", action)
        .put(
            "draft",
            JSONObject()
                .put("account", account)
                .put("source", source)
                .put("recipient", recipient)
                .put("operation", operation)
                .put("created_at", createdAt)
                .put("title", title)
                .put("items", JSONArray(items)),
        )

    /** 单条卡片走单独的已审阅转发（`session_ffi.rs:746` 的 SendSavedCardForward）。 */
    fun savedCardForward(
        account: String,
        source: String,
        recipient: String,
        operation: String,
        createdAt: Long,
        title: String,
        items: List<JSONObject>,
    ): JSONObject = reviewedForward(
        "send_saved_card_forward", account, source, recipient, operation, createdAt, title, items,
    )

    /** 单条合并转发记录（`send_saved_record_forward`，Rust 还要求 `draft.single_record()`）。 */
    fun savedRecordForward(
        account: String,
        source: String,
        recipient: String,
        operation: String,
        createdAt: Long,
        title: String,
        items: List<JSONObject>,
    ): JSONObject = reviewedForward(
        "send_saved_record_forward", account, source, recipient, operation, createdAt, title, items,
    )

    /** 单条应用卡片（`send_saved_rich_forward`，Rust 还要求 `draft.single_rich()`）。 */
    fun savedRichForward(
        account: String,
        source: String,
        recipient: String,
        operation: String,
        createdAt: Long,
        title: String,
        items: List<JSONObject>,
    ): JSONObject = reviewedForward(
        "send_saved_rich_forward", account, source, recipient, operation, createdAt, title, items,
    )

    /**
     * `combine_send.rs:13 Item` 的构造：id/sender/name/time/time_label/text 必填，
     * card/media 只在对应条目存在时附加（Rust `deny_unknown_fields`，无引用时不能写 quote）。
     *
     * 群聊的非自己消息 `sender` 取 `groupSenderID`（[forwardSender]），`name` 用该用户名；
     * 单聊对方消息 `sender` 必须是来源会话本身（`combine_send.rs` 的 non-group 校验）。
     * 卡片与媒体的具体字段由 [forwardCardWire] / [forwardMediaWire] 对应 Rust 的
     * `forward_card::Card` 与 `forward_media::Media`；形状或必要字段不足时返回 null。
     */
    fun forwardItem(
        row: ChatRow,
        ownAccount: String,
        sourceThread: String,
        threadTitle: String,
        group: Boolean = isGroupThread(sourceThread),
    ): JSONObject? {
        val entry = forwardEntryOf(row) ?: return null
        val id = MessageActionRules.serverID(row) ?: return null
        if (ownAccount.isBlank()) return null
        val sender = when {
            row.outgoing -> ownAccount
            group -> forwardSender(row)?.takeIf { isMemberIdentity(it) } ?: return null
            else -> sourceThread
        }
        val text = forwardItemText(row, entry, id) ?: return null
        val maxBytes = if (entry == ForwardEntry.Text) 64 * 1024 else 4096
        if (text.trim().isEmpty() || text.toByteArray(Charsets.UTF_8).size > maxBytes || text.contains('\u0000')) {
            return null
        }
        val name = if (row.outgoing) tr("我") else if (group) sender else threadTitle.ifBlank { sourceThread }
        if (name.isBlank() || name.toByteArray(Charsets.UTF_8).size > 512 || name.any { it.isISOControl() }) return null
        val timeLabel = forwardTimeLabel(row.timestamp)
        if (timeLabel.length != 19) return null
        val item = JSONObject()
            .put("id", id)
            .put("sender", sender)
            .put("name", name)
            .put("time", normalizeSeconds(row.timestamp).coerceIn(1L, 0xffff_ffffL))
            .put("time_label", timeLabel)
            .put("text", text)
        when {
            entry.isMedia -> item.put("media", forwardMediaWire(forwardMediaOf(row) ?: return null))
            entry != ForwardEntry.Text -> item.put("card", forwardCardWire(row, entry) ?: return null)
        }
        return item
    }

    /** 转发条目的短文本：纯文本取正文，其余取 iOS `ReviewedForwardCard.body` / 媒体 label 的回执。 */
    private fun forwardItemText(row: ChatRow, entry: ForwardEntry, id: String): String? {
        return when (entry) {
            ForwardEntry.Text -> row.body.trim()
            ForwardEntry.Photo -> tr("图片 · #") + id
            ForwardEntry.Video -> tr("视频 · #") + id
            ForwardEntry.File -> tr("文件 · ") + (forwardMediaOf(row)?.name ?: return null)
            ForwardEntry.Sticker -> tr("表情 · #") + id
            ForwardEntry.Location -> tr("位置")
            ForwardEntry.WebLink -> tr("链接卡片")
            ForwardEntry.Contact -> tr("联系人名片")
            ForwardEntry.Record -> tr("合并转发")
            ForwardEntry.RichCard -> {
                val rich = row.payloadObject().optJSONObject("forwardRich") ?: return null
                val fields = rich.optJSONObject("fields") ?: return null
                val identity = rich.optJSONObject("identity") ?: return null
                val title = listOf("title", "des", "textannouncement")
                    .firstNotNullOfOrNull { jsonString(fields, it) }
                    ?: jsonString(identity, "desc")
                    ?: richLabel(rich.optInt("kind"))
                richLabel(rich.optInt("kind")) + " · " + title.take(120)
            }
        }
    }

    private fun richLabel(kind: Int): String = when (kind) {
        1 -> tr("应用文本")
        3 -> tr("音乐分享")
        4 -> tr("视频链接")
        24 -> tr("笔记")
        33, 36 -> tr("小程序")
        51 -> tr("视频号")
        63 -> tr("视频号直播")
        87 -> tr("群公告")
        else -> tr("应用卡片")
    }

    /** `forward_media::Media` wire（snake_case 字段，kind 为 photo/video/file/sticker）。 */
    private fun forwardMediaWire(media: ForwardMedia): JSONObject {
        val kind = when (media.kind) {
            ForwardEntry.Photo -> "photo"
            ForwardEntry.Video -> "video"
            ForwardEntry.File -> "file"
            ForwardEntry.Sticker -> "sticker"
            else -> error("not a media forward entry")
        }
        val value = JSONObject().put("kind", kind).put("packet", media.packet)
        media.name?.let { value.put("name", it) }
        media.digest?.let { value.put("digest", it) }
        return value
    }

    /**
     * `forward_card::Card` 的 wire：`contact` / `location` / `web` / `record` / `rich`。
     * 文本字段按各自 serde 形状逐字对应（location 用 snake_case 的 lat/lng/poi_id/map_type；
     * contact 原样透传 Rust 投影出的 camelCase `forwardInfo`）。
     */
    private fun forwardCardWire(row: ChatRow, entry: ForwardEntry): JSONObject? {
        val payload = row.payloadObject()
        return when (entry) {
            ForwardEntry.Contact -> {
                val info = payload.optJSONObject("attachedContact")?.optJSONObject("forwardInfo") ?: return null
                JSONObject().put("contact", JSONObject(info.toString()))
            }
            ForwardEntry.Location -> {
                val location = payload.optJSONObject("attachedLocation") ?: return null
                if (!isForwardableLocation(location)) return null
                val value = JSONObject()
                    .put("lat", location.optDouble("latitude"))
                    .put("lng", location.optDouble("longitude"))
                optionalString(location, "name")?.let { value.put("name", it) }
                optionalString(location, "address")?.let { value.put("address", it) }
                optionalString(location, "mapType")?.let { value.put("map_type", it) }
                optionalString(location, "poiId")?.let { value.put("poi_id", it) }
                (location.opt("scale") as? Number)?.let { value.put("scale", it.toInt()) }
                JSONObject().put("location", value)
            }
            ForwardEntry.WebLink -> {
                val link = payload.optJSONObject("attachedLink") ?: return null
                val title = jsonString(link, "title") ?: return null
                val url = jsonString(link, "url") ?: return null
                val value = JSONObject().put("title", title).put("url", url)
                jsonString(link, "summary")?.let { value.put("summary", it) }
                listOf("thumbnailURL", "thumbnail_url", "thumbnailUrl", "thumbnail")
                    .firstNotNullOfOrNull { jsonString(link, it) }
                    ?.let { value.put("thumbnail_url", it) }
                JSONObject().put("web", value)
            }
            ForwardEntry.Record -> {
                val record = payload.optJSONObject("attachedForward") ?: return null
                val title = jsonString(record, "title") ?: return null
                val xml = record.opt("shareRecord") as? String ?: return null
                val transcript = record.opt("transcript") as? String ?: return null
                val value = JSONObject().put("title", title).put("xml", xml).put("transcript", transcript)
                jsonString(record, "summary")?.let { value.put("summary", it) }
                JSONObject().put("record", value)
            }
            ForwardEntry.RichCard -> {
                val rich = payload.optJSONObject("forwardRich") ?: return null
                if (!isForwardRichShape(rich)) return null
                val kind = (rich.opt("kind") as? Number)?.toInt() ?: return null
                val fields = rich.optJSONObject("fields") ?: return null
                val identity = rich.optJSONObject("identity") ?: return null
                val value = JSONObject()
                    .put("kind", kind)
                    .put("fields", JSONObject(fields.toString()))
                    .put("identity", JSONObject(identity.toString()))
                    .put("separate", rich.optBoolean("separate"))
                JSONObject().put("rich", value)
            }
            else -> null
        }
    }

    private fun optionalString(obj: JSONObject, key: String): String? =
        if (obj.has(key) && !obj.isNull(key) && obj.opt(key) is String) obj.optString(key) else null

    /**
     * 单条/多条转发选择：
     * - 纯文本单条：`send_forward_text`（原有行为，16 KiB 上限）；
     * - 单条非富应用卡片 / 位置 / 网页 / 联系人 / 合并记录：`send_saved_*_forward`（separate=true）；
     * - 单条应用卡片 `separate=false`、单条媒体（Rust 规定 media 只能 merged）以及任意多条：合并转发；
     * - 合并转发要求每条都允许合并：名片不能合并、kind 87 且缺 url/title/des 的富卡片不能合并；
     *   任何一条无法转发时返回 null，由调用方提示。
     */
    fun forwardPlan(
        rows: List<ChatRow>,
        ownAccount: String,
        sourceThread: String,
        recipient: String,
        threadTitle: String = sourceThread,
        now: Long = System.currentTimeMillis(),
    ): List<JSONObject>? {
        if (rows.isEmpty() || rows.size > 100) return null
        if (recipient.isBlank() || recipient == sourceThread || recipient == ownAccount) return null
        val ordered = rows.sortedBy { it.timestamp }
        val entries = ordered.map { forwardEntryOf(it) ?: return null }
        val items = ordered.map { forwardItem(it, ownAccount, sourceThread, threadTitle) ?: return null }
        if (ordered.size == 1) {
            val row = ordered.single()
            when (entries.single()) {
                ForwardEntry.Text -> {
                    val body = row.body.trim()
                    if (body.toByteArray(Charsets.UTF_8).size > 16 * 1024) return null
                    return listOf(
                        forwardText(
                            account = ownAccount,
                            source = sourceThread,
                            recipient = recipient,
                            operation = newOperation(),
                            clientID = newClientID(),
                            createdAt = now / 1_000,
                            body = body,
                            part = 0,
                            count = 1,
                            sourceID = MessageActionRules.serverID(row),
                        ),
                    )
                }
                ForwardEntry.Record -> return listOf(
                    savedRecordForward(ownAccount, sourceThread, recipient, newOperation(), now / 1_000, tr("转发"), items),
                )
                ForwardEntry.RichCard -> {
                    val rich = row.payloadObject().optJSONObject("forwardRich")
                    if (rich != null && rich.optBoolean("separate")) {
                        return listOf(
                            savedRichForward(ownAccount, sourceThread, recipient, newOperation(), now / 1_000, tr("转发"), items),
                        )
                    }
                    if (rich == null || !richAllowsCombine(rich)) return null
                }
                ForwardEntry.Contact, ForwardEntry.Location, ForwardEntry.WebLink -> return listOf(
                    savedCardForward(ownAccount, sourceThread, recipient, newOperation(), now / 1_000, tr("转发"), items),
                )
                ForwardEntry.Photo, ForwardEntry.Video, ForwardEntry.File, ForwardEntry.Sticker -> Unit
            }
        } else {
            entries.forEachIndexed { index, entry ->
                if (entry == ForwardEntry.Contact) return null
                if (entry == ForwardEntry.RichCard) {
                    val rich = ordered[index].payloadObject().optJSONObject("forwardRich") ?: return null
                    if (!richAllowsCombine(rich)) return null
                }
            }
        }
        return listOf(
            combinedForward(
                account = ownAccount,
                source = sourceThread,
                recipient = recipient,
                operation = newOperation(),
                createdAt = now / 1_000,
                title = if (threadTitle.isBlank()) sourceThread else threadTitle,
                items = items,
            ),
        )
    }

    /** iOS `ForwardRichInfo.combined`：kind 87 的群公告缺少 url/title/des 时只能单独转发。 */
    private fun richAllowsCombine(rich: JSONObject): Boolean {
        if (rich.optInt("kind") != 87) return true
        val fields = rich.optJSONObject("fields") ?: return false
        return listOf("url", "title", "des").any { fields.has(it) && !fields.isNull(it) }
    }

    /** `send_pat`（`session_ffi.rs:909`）：在会话里拍一拍目标成员。 */
    fun sendPat(chatUsername: String, pattedUsername: String): JSONObject = JSONObject()
        .put("action", "send_pat")
        .put("chat_username", chatUsername)
        .put("patted_username", pattedUsername)

    /**
     * `send_group_note`（`session_ffi.rs:914`）。
     * `entries` 是协议规定的三元组数组 `[user, time, text]`，不是对象数组。
     * `note_id` / `author` 只在续写已有接龙时出现；可选文本为空时省略。
     */
    fun sendGroupNote(
        chatUsername: String,
        title: String,
        entries: List<Triple<String, String, String>>,
        format: String? = null,
        extra: String? = null,
        noteID: String? = null,
        author: String? = null,
    ): JSONObject = JSONObject()
        .put("action", "send_group_note")
        .put("chat_username", chatUsername)
        .put("title", title)
        .put(
            "entries",
            JSONArray().also { array ->
                entries.forEach { (user, time, text) ->
                    array.put(JSONArray().put(user).put(time).put(text))
                }
            },
        )
        .also { json ->
            format?.takeIf { it.isNotBlank() }?.let { json.put("format", it) }
            extra?.takeIf { it.isNotBlank() }?.let { json.put("extra", it) }
            noteID?.takeIf { it.isNotBlank() }?.let { json.put("note_id", it) }
            author?.takeIf { it.isNotBlank() }?.let { json.put("author", it) }
        }

    /** `send_contact_card`（`session_ffi.rs:944`）：向当前会话发送通讯录名片。 */
    fun sendContactCard(
        recipient: String,
        contactUsername: String,
        clientID: Long,
        createdAt: Long,
    ): JSONObject = JSONObject()
        .put("action", "send_contact_card")
        .put("recipient", recipient)
        .put("contact_username", contactUsername)
        .put("client_id", clientID)
        .put("created_at", createdAt)

    /**
     * `send_share`（`session_ffi.rs:1276`）：链接卡片。
     * 顶层 `account`/`generation` 由宿主注入；`share` 字段形状见 `text_send::ShareFields`。
     */
    fun sendShare(
        recipient: String,
        operation: String,
        clientID: Long,
        createdAt: Long,
        title: String,
        url: String,
        summary: String? = null,
        thumbnailUrl: String? = null,
    ): JSONObject = JSONObject()
        .put("action", "send_share")
        .put("operation", operation)
        .put("recipient", recipient)
        .put("confirmed_recipient", recipient)
        .put("client_id", clientID)
        .put("created_at", createdAt)
        .put(
            "card",
            JSONObject()
                .put("title", title)
                .put("url", url)
                .also { json ->
                    summary?.takeIf { it.isNotBlank() }?.let { json.put("summary", it) }
                    thumbnailUrl?.takeIf { it.isNotBlank() }?.let { json.put("thumbnail_url", it) }
                },
        )

    /**
     * `send_music_card`（`session_ffi.rs:1295`）。
     * `text_send::MusicCardFields` 有 `deny_unknown_fields`；可选字段为空时只能省略，
     * `subtype` 交给 Rust 的默认值（音乐卡片），`duration_ms` 为正数时才写。
     */
    fun sendMusicCard(
        recipient: String,
        operation: String,
        clientID: Long,
        createdAt: Long,
        fields: MusicShareFields,
    ): JSONObject = JSONObject()
        .put("action", "send_music_card")
        .put("operation", operation)
        .put("recipient", recipient)
        .put("confirmed_recipient", recipient)
        .put("client_id", clientID)
        .put("created_at", createdAt)
        .put(
            "card",
            JSONObject()
                .put("title", fields.title)
                .put("url", fields.url)
                .also { json ->
                    fields.singer?.takeIf { it.isNotBlank() }?.let { json.put("singer", it) }
                    fields.album?.takeIf { it.isNotBlank() }?.let { json.put("album", it) }
                    fields.coverUrl?.takeIf { it.isNotBlank() }?.let { json.put("cover_url", it) }
                    fields.dataUrl?.takeIf { it.isNotBlank() }?.let { json.put("data_url", it) }
                    fields.lyric?.takeIf { it.isNotBlank() }?.let { json.put("lyric", it) }
                    fields.durationMs?.takeIf { it > 0 }?.let { json.put("duration_ms", it) }
                },
        )

    /** `send_forward_text.client_id` 是 u32 非零（`combine_send.rs` 校验）。 */
    fun newClientID(): Long = (System.nanoTime() and 0x7fff_ffffL).let { if (it == 0L) 1L else it }

    /** 收藏写入用的 32 位小写十六进制 operation（与 App 现有收藏一致）。 */
    fun newFavoriteOperation(): String = UUID.randomUUID().toString().replace("-", "")

    /** 转发/引用发送用的带连字符 UUID（`combine_send.rs` 只接受这种形式）。 */
    fun newOperation(): String = UUID.randomUUID().toString()

    /** 撤回回执：`{"kind": "recall_accepted" | "recall_rejected" | ...}`（`session_ffi.rs:4601`）。 */
    fun recallOutcome(reply: JSONObject): ChatSendOutcome =
        ChatSendOutcome.of(reply.optString("kind").removePrefix("recall_"))

    /** 拍一拍回执：`pat_sent` 的 `patReply.accepted` 才代表服务端受理。 */
    fun patOutcome(reply: JSONObject): ChatSendOutcome {
        if (reply.optString("kind") == "pat_sent") {
            return if (reply.optJSONObject("patReply")?.optBoolean("accepted") == true) {
                ChatSendOutcome.Accepted
            } else {
                ChatSendOutcome.Rejected
            }
        }
        return ChatSendOutcome.of(reply.optString("kind"))
    }

    /** 群接龙回执：`group_note_sent` 的 `groupNoteReply.accepted`（即 service_code == 0）。 */
    fun groupNoteOutcome(reply: JSONObject): ChatSendOutcome {
        if (reply.optString("kind") == "group_note_sent") {
            return if (reply.optJSONObject("groupNoteReply")?.optBoolean("accepted") == true) {
                ChatSendOutcome.Accepted
            } else {
                ChatSendOutcome.Rejected
            }
        }
        return ChatSendOutcome.of(reply.optString("kind"))
    }

    /** 名片回执：`contact_card_sent` / `contact_card_rejected` / `contact_card_needs_review`。 */
    fun contactCardOutcome(reply: JSONObject): ChatSendOutcome = when (reply.optString("kind")) {
        "contact_card_sent" -> ChatSendOutcome.Accepted
        "contact_card_rejected" -> ChatSendOutcome.Rejected
        "contact_card_needs_review" -> ChatSendOutcome.NeedsReview
        else -> ChatSendOutcome.of(reply.optString("kind"))
    }

    /**
     * 转发回执（`native_session.rs:7118-7228 submit_prepared_forward`）：
     * `combined_forward_accepted` / `_rejected` / `_not_submitted` / `_unconfirmed`
     * （`_unconfirmed` = 已交给传输但结果未知，对应「待确认，不要重试」）。
     */
    fun forwardOutcome(reply: JSONObject): ChatSendOutcome {
        val kind = reply.optString("kind").removePrefix("combined_forward_")
        return if (kind == "unconfirmed") ChatSendOutcome.NeedsReview else ChatSendOutcome.of(kind)
    }

    /** 收藏回执：`{"kind":"cloud_favorite_write","cloudFavoriteWrite":{"outcome":...}}`。 */
    fun favoriteOutcome(reply: JSONObject): ChatSendOutcome {
        val write = reply.optJSONObject("cloudFavoriteWrite") ?: return ChatSendOutcome.Unknown
        return ChatSendOutcome.of(write.optString("outcome"))
    }

    /**
     * `forward_media::Lookup` 的 JSON：`xm_forward_source_eligible` 的输入。
     * 资格判定在 Rust 侧，这里只组装定位字段；字段名逐一对应 `forward_media.rs` 的
     * `#[serde(deny_unknown_fields)] struct Lookup`。
     *
     * 安卓的媒体只能走合并记录（`combined = true`；Rust 的 `media requires a combined record`），
     * 因此默认就是 true；传 false 仅可用于测试「单独媒体」这一不可用分支。
     */
    fun forwardSourceLookup(
        row: ChatRow,
        media: ForwardMedia,
        sourceThread: String,
        ownAccount: String,
        combined: Boolean = true,
    ): JSONObject {
        val kind = when (media.kind) {
            ForwardEntry.Photo -> "photo"
            ForwardEntry.Video -> "video"
            ForwardEntry.File -> "file"
            ForwardEntry.Sticker -> "sticker"
            else -> error("not a media forward entry")
        }
        val sender = when {
            row.outgoing -> ownAccount
            isGroupThread(sourceThread) -> forwardSender(row) ?: sourceThread
            else -> sourceThread
        }
        val payload = JSONObject().put("kind", kind).put("packet", media.packet)
        media.name?.let { payload.put("name", it) }
        media.digest?.let { payload.put("digest", it) }
        return JSONObject()
            .put("account", ownAccount)
            .put("source", sourceThread)
            .put("id", MessageActionRules.serverID(row) ?: "")
            .put("time", normalizeSeconds(row.timestamp).coerceIn(1L, 0xffff_ffffL))
            .put("sender", sender)
            .put("media", payload)
            .put("combined", combined)
    }
}

/**
 * 聊天页与宿主之间的动作通道。
 *
 * 宿主（`InboxScreen`）尚未把这几条动作接进 `InboxController`；传入为 null 时
 * 对应菜单项会置灰并写出原因，而不是静默失败。
 *
 * @param account 当前登录账号（转发 draft 与撤回意图体需要显式携带）。
 * @param call 宿主的能力调用入口，通常是 `InboxController::featureCall`
 *   （它负责注入 generation 与顶层 account，并在切换账号/前后台时拒绝调用）。
 * @param sendQuote 宿主自己的引用发送路径（经出站队列，具备幂等与持久化）；
 *   传 null 时待发引用条仍可用，但发送会被拦住并提示（不把引用悄悄丢掉）。
 *   宿主应使用 [ChatRequests.sendTextWithQuote] 构造请求体。
 * @param chooseForwardTarget 转发目标会话选择器：宿主弹自己的会话选择界面，
 *   返回目标会话 id（取消则返回 null）。返回后由 [ChatScreen] 用
 *   [ChatRequests.forwardPlan] 组装并派发，宿主只需提供「选谁」。
 * @param forwardEligible 媒体转发的纯本地资格探测（包装 `MediaNative.forwardSourceEligible`）：
 *   输入是 [ChatRequests.forwardSourceLookup] 组出的 `forward_media::Lookup` JSON，
 *   返回 true 表示该已保存媒体记录能在 Rust 侧重建为转发条目。传 null 时图片/视频/文件/
 *   表情的转发项置灰并写明原因（不在 Kotlin 侧重算 Rust 的判定）。
 * @param sendTyping 1:1「正在输入」指示的发送入口：`send(thread, active)`，宿主应调用
 *   `InboxController.featureCall`（action `send_typing`）。它是 best-effort，
 *   [TypingIndicatorController] 会吞掉这里抛出的异常；传 null 时聊天页不发指示。
 * @param loadContactChoices 「分享名片」候选联系人来源：读取本机目录缓存里的 ordinary
 *   联系人（排除自己、群、企业微信等）。传 null 时该菜单项置灰。
 */
internal class ChatActionHost(
    val account: String,
    val call: suspend (JSONObject) -> JSONObject,
    val sendQuote: ((String, QuoteTarget) -> Unit)? = null,
    val sendQuoteMentions: ((String, QuoteTarget, List<String>, Boolean) -> Unit)? = null,
    val chooseForwardTarget: (suspend (List<ChatRow>, String) -> String?)? = null,
    val forwardEligible: ((String) -> Boolean)? = null,
    val sendTyping: ((String, Boolean) -> Unit)? = null,
    val loadContactChoices: (suspend () -> List<ContactCardChoice>)? = null,
) {
    /** 能真正把转发发出去：需要「选择目标」+ 调用通道。 */
    val canForward: Boolean get() = chooseForwardTarget != null

    /** 能发「正在输入」指示：需要宿主提供发送入口。 */
    val canSendTyping: Boolean get() = sendTyping != null

    /** 能分享联系人名片：需要宿主提供联系人候选。 */
    val canShareContactCard: Boolean get() = loadContactChoices != null
}
