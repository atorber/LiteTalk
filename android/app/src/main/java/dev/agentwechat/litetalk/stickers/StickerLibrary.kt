package dev.agentwechat.litetalk.stickers

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import dev.agentwechat.litetalk.i18n.tr

/**
 * 表情库控制面（Rust sticker_library.rs）的请求构造、回执解析与编辑语义。
 *
 * Command 是 #[serde(tag = "command", rename_all = "snake_case", deny_unknown_fields)]：
 * 多余键整包被拒；Option 字段可以省略（serde 对缺失的 Option 走 missing_field → None），
 * 所以这里只在有值时写入。请求外壳是 {"action":"sticker_library","query":{...}}，
 * 而 Rust handler 只允许 reconcile 携带 generation（其余命令带 generation 直接
 * invalid_request），因此 [request] 只在 reconcile 时写 generation。
 */
internal object StickerLibrary {
    const val MAX_ITEMS = 1024
    const val MAX_PACK_BYTES = 1024
    const val MAX_CONTROL_BYTES = 4096

    private val OPERATION =
        Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val DIGEST = Regex("^[0-9a-f]{32}$")

    fun newOperation(): String = UUID.randomUUID().toString()

    fun validOperation(value: String): Boolean = OPERATION.matches(value)

    /** StickerId::parse 的镜像：32 位小写十六进制，且必须是规范形式。 */
    fun validDigest(id: String): Boolean = DIGEST.matches(id)

    /** StickerPackId::parse 的镜像：非空、已 trim、≤1024 字节、无控制字符。 */
    fun validPack(pack: String): Boolean {
        if (pack.isEmpty() || pack != pack.trim()) return false
        if (pack.toByteArray(Charsets.UTF_8).size > MAX_PACK_BYTES) return false
        return pack.none { it.isISOControl() }
    }

    fun saved(): JSONObject = JSONObject().put("command", "saved")

    fun reconcile(): JSONObject = JSONObject().put("command", "reconcile")

    fun packs(added: Boolean, more: Boolean = false): JSONObject =
        JSONObject().put("command", "packs").put("added", added).put("more", more)

    fun detail(pack: String): JSONObject = JSONObject().put("command", "detail").put("pack", pack)

    fun moveSaved(operation: String, id: String, anchor: String?, expectedOrder: List<String>?): JSONObject {
        val json = JSONObject().put("command", "move_saved").put("operation", operation).put("id", id)
        if (anchor != null) json.put("anchor", anchor)
        if (expectedOrder != null) json.put("expected_order", JSONArray(expectedOrder))
        return json
    }

    fun removeSaved(operation: String, id: String, expectedOrder: List<String>?): JSONObject {
        val json = JSONObject().put("command", "remove_saved").put("operation", operation).put("id", id)
        if (expectedOrder != null) json.put("expected_order", JSONArray(expectedOrder))
        return json
    }

    fun setPack(operation: String, pack: String, added: Boolean): JSONObject =
        JSONObject().put("command", "set_pack").put("operation", operation).put("pack", pack).put("added", added)

    /** 从收到的表情收藏（需要消息行给出的 thread / server_id / packet）。 */
    fun saveReceived(operation: String, id: String, thread: String, serverId: String, packet: String): JSONObject =
        JSONObject()
            .put("command", "save_received")
            .put("operation", operation)
            .put("id", id)
            .put("thread", thread)
            .put("server_id", serverId)
            .put("packet", packet)

    /** generation 只在 reconcile 时给出（必须是当前前台租约）。 */
    fun request(query: JSONObject, generation: Long? = null): JSONObject {
        val json = JSONObject().put("action", "sticker_library").put("query", query)
        if (generation != null) json.put("generation", generation)
        return json
    }

    /** Asset：读取收藏表情或已添加表情包条目的原图。 */
    fun asset(id: String, pack: String? = null, packIcon: Boolean = false): JSONObject {
        val json = JSONObject().put("id", id)
        if (pack != null) json.put("pack", pack)
        json.put("pack_icon", packIcon)
        return json
    }

    /** MakerOptions：只允许 160 / 240 / 320 / 512，trim 本期不使用。 */
    fun makerOptions(edge: Int): JSONObject? =
        if (edge in listOf(160, 240, 320, 512)) JSONObject().put("edge", edge) else null

    /** PreparedSave：operation + 收藏 id（必须等于 GIF 内容摘要）。 */
    fun preparedSave(operation: String, id: String): JSONObject =
        JSONObject().put("operation", operation).put("id", id)
}

internal data class StickerPackRow(
    val id: String,
    val name: String,
    val caption: String,
    val eligible: Boolean,
    val hasIcon: Boolean,
)

internal data class StickerPackEntry(
    val id: String,
    val isLoadable: Boolean,
    val caption: String,
)

/** library 回执投影；未出现的键一律为 null，调用方必须按「有没有」而不是「真不真」判断。 */
internal data class StickerLibraryResult(
    val saved: List<String>?,
    val packs: List<StickerPackRow>?,
    val addedFeed: Boolean?,
    val complete: Boolean?,
    val detail: StickerPackRow?,
    val isAdded: Boolean?,
    val entries: List<StickerPackEntry>?,
    val mutation: String?,
)

internal sealed interface StickerLibraryReply {
    data class Ok(val result: StickerLibraryResult) : StickerLibraryReply
    data class Rejected(val code: Int) : StickerLibraryReply
    data class Failed(val error: String) : StickerLibraryReply
}

/** 回执解析：任何形状不符都归为 Failed，绝不把半份投影当成有效结果。 */
internal object StickerLibraryReplies {
    private val MUTATIONS = setOf("accepted", "rejected", "not_submitted", "needs_review")

    fun parse(reply: JSONObject): StickerLibraryReply {
        val kind = reply.optString("kind")
        if (kind == "error") {
            val error = reply.optString("error")
            if (error == "sticker_library_rejected") {
                return StickerLibraryReply.Rejected(reply.optInt("stickerServiceCode"))
            }
            return StickerLibraryReply.Failed(error.ifEmpty { "invalid_reply" })
        }
        if (kind != "library") return StickerLibraryReply.Failed("invalid_reply")
        val body = reply.optJSONObject("library") ?: return StickerLibraryReply.Failed("invalid_reply")
        val result = readResult(body) ?: return StickerLibraryReply.Failed("invalid_reply")
        return StickerLibraryReply.Ok(result)
    }

    private fun readResult(body: JSONObject): StickerLibraryResult? {
        var saved: List<String>? = null
        body.optJSONArray("saved")?.let { array ->
            if (array.length() > StickerLibrary.MAX_ITEMS) return null
            val ids = ArrayList<String>(array.length())
            for (index in 0 until array.length()) {
                val id = array.optString(index)
                if (!StickerLibrary.validDigest(id)) return null
                ids.add(id)
            }
            saved = ids
        }
        var packs: List<StickerPackRow>? = null
        body.optJSONArray("packs")?.let { array ->
            if (array.length() > StickerLibrary.MAX_ITEMS) return null
            val rows = ArrayList<StickerPackRow>(array.length())
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: return null
                rows.add(readPackRow(row) ?: return null)
            }
            packs = rows
        }
        var detail: StickerPackRow? = null
        body.optJSONObject("detail")?.let { row -> detail = readPackRow(row) ?: return null }
        var entries: List<StickerPackEntry>? = null
        body.optJSONArray("entries")?.let { array ->
            if (array.length() > StickerLibrary.MAX_ITEMS) return null
            val rows = ArrayList<StickerPackEntry>(array.length())
            for (index in 0 until array.length()) {
                val row = array.optJSONObject(index) ?: return null
                val id = row.optString("id")
                if (!StickerLibrary.validDigest(id)) return null
                rows.add(StickerPackEntry(id, row.optBoolean("isLoadable"), row.optString("caption")))
            }
            entries = rows
        }
        val mutation = optionalText(body, "mutation")
        if (mutation != null && mutation !in MUTATIONS) return null
        val addedFeed = optionalBoolean(body, "addedFeed")
        val complete = optionalBoolean(body, "complete")
        val isAdded = optionalBoolean(body, "isAdded")
        if (saved == null && packs == null && detail == null && entries == null && mutation == null) return null
        return StickerLibraryResult(saved, packs, addedFeed, complete, detail, isAdded, entries, mutation)
    }

    private fun readPackRow(row: JSONObject): StickerPackRow? {
        val id = row.optString("id")
        if (!StickerLibrary.validPack(id)) return null
        return StickerPackRow(
            id,
            row.optString("name"),
            row.optString("caption"),
            row.optBoolean("eligible"),
            row.optBoolean("hasIcon"),
        )
    }

    private fun optionalText(body: JSONObject, key: String): String? =
        if (body.has(key) && !body.isNull(key)) body.optString(key) else null

    private fun optionalBoolean(body: JSONObject, key: String): Boolean? =
        if (body.has(key) && !body.isNull(key)) body.optBoolean(key) else null

    fun mutationLabel(mutation: String?): String? = when (mutation) {
        "accepted" -> tr("已同步。")
        "rejected" -> tr("服务端拒绝了此操作。")
        "not_submitted" -> tr("未提交。请刷新列表后检查。")
        "needs_review" -> tr("结果待确认。请刷新列表，勿重复操作。")
        else -> null
    }

    fun message(reply: StickerLibraryReply): String = when (reply) {
        is StickerLibraryReply.Ok -> mutationLabel(reply.result.mutation) ?: tr("已读取。")
        is StickerLibraryReply.Rejected -> tr("服务端拒绝了此操作（") + reply.code + "）。"
        is StickerLibraryReply.Failed -> when (reply.error) {
            "cancelled" -> tr("操作已取消。")
            "invalid_state" -> tr("连接尚未就绪。")
            "busy" -> tr("上一个操作仍在进行，请稍后再试。")
            "expired" -> tr("登录已过期，请重新登录。")
            else -> tr("未能读取微信表情库，可稍后重试。")
        }
    }

    /** 这些错误保证命令没有提交（Rust 在任何网络副作用之前返回），可以安全销账。 */
    private val NOT_SUBMITTED = setOf("cancelled", "invalid_request", "invalid_state", "busy", "expired")

    fun guaranteesNotSubmitted(reply: StickerLibraryReply): Boolean = when (reply) {
        is StickerLibraryReply.Ok ->
            reply.result.mutation == "not_submitted" || reply.result.mutation == "rejected"
        is StickerLibraryReply.Rejected -> true
        is StickerLibraryReply.Failed -> reply.error in NOT_SUBMITTED
    }

    /** stickers.rs ReadError 的可读文案；0 表示成功。 */
    fun readStatusLabel(status: Int): String = when (status) {
        1 -> tr("表情源不可用。")
        2 -> tr("表情下载失败。")
        3 -> tr("表情数据校验失败。")
        4 -> tr("表情格式不受支持。")
        5 -> tr("读取已取消。")
        6 -> tr("表情地址未获授权。")
        7 -> tr("表情已过期。")
        8 -> tr("表情服务繁忙，请稍后再试。")
        9 -> tr("读取超时。")
        else -> tr("未能读取表情。")
    }
}

/**
 * 一次表情库写操作的语义：key 决定「同一对象同时只允许一条未决操作」，
 * verified 决定 accepted 回执是否真的兑现了这次编辑（未兑现就不能销账）。
 */
internal sealed interface StickerEdit {
    val key: String
    fun isValid(): Boolean
    fun verified(result: StickerLibraryResult): Boolean
    fun toJson(): JSONObject

    data class Save(val id: String) : StickerEdit {
        override val key: String get() = "saved:" + id
        override fun isValid(): Boolean = StickerLibrary.validDigest(id)
        override fun verified(result: StickerLibraryResult): Boolean = result.saved?.contains(id) == true
        override fun toJson(): JSONObject = JSONObject().put("kind", "save").put("id", id)
    }

    data class Remove(val id: String) : StickerEdit {
        override val key: String get() = "saved:" + id
        override fun isValid(): Boolean = StickerLibrary.validDigest(id)
        override fun verified(result: StickerLibraryResult): Boolean = result.saved?.contains(id) == false
        override fun toJson(): JSONObject = JSONObject().put("kind", "remove").put("id", id)
    }

    data class Move(val id: String, val anchor: String?) : StickerEdit {
        override val key: String get() = "saved:" + id
        override fun isValid(): Boolean =
            StickerLibrary.validDigest(id) &&
                (anchor == null || (anchor != id && StickerLibrary.validDigest(anchor)))

        override fun verified(result: StickerLibraryResult): Boolean {
            val order = result.saved ?: return false
            val target = anchor ?: return order.firstOrNull() == id
            val index = order.indexOf(target)
            return index >= 0 && order.getOrNull(index + 1) == id
        }

        override fun toJson(): JSONObject {
            val json = JSONObject().put("kind", "move").put("id", id)
            if (anchor != null) json.put("anchor", anchor)
            return json
        }
    }

    data class Pack(val id: String, val added: Boolean) : StickerEdit {
        override val key: String get() = "pack:" + id
        override fun isValid(): Boolean = StickerLibrary.validPack(id)
        override fun verified(result: StickerLibraryResult): Boolean =
            result.addedFeed == true && result.complete == true &&
                (result.packs?.any { it.id == id } == added)

        override fun toJson(): JSONObject =
            JSONObject().put("kind", "pack").put("id", id).put("added", added)
    }

    companion object {
        fun fromJson(json: JSONObject): StickerEdit? {
            val edit: StickerEdit? = when (json.optString("kind")) {
                "save" -> Save(json.optString("id"))
                "remove" -> Remove(json.optString("id"))
                "move" -> Move(
                    json.optString("id"),
                    if (json.has("anchor") && !json.isNull("anchor")) json.optString("anchor") else null,
                )
                "pack" -> Pack(json.optString("id"), json.optBoolean("added"))
                else -> null
            }
            return edit?.takeIf { it.isValid() }
        }
    }
}
