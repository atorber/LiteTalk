package dev.agentwechat.litetalk.favorites

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import dev.agentwechat.litetalk.i18n.tr

/** A cloud note body: one text block per line, plus media kept by anchor. */
internal sealed interface FavoriteNoteBlock {
    data class Text(val text: String) : FavoriteNoteBlock
    /** sha256 of a media object's html id; an edit must keep it exactly once. */
    data class Keep(val anchor: String) : FavoriteNoteBlock
}

/** Optimistic concurrency for note edits: the (id, sequence, revision) the draft was based on. */
internal data class FavoriteNoteVersion(val id: Long, val sequence: Long, val revision: String) {
    val valid: Boolean get() = id in 1..FAVORITE_U32_MAX && sequence in 1..FAVORITE_U32_MAX && validSha256(revision)

    fun json(): JSONObject = JSONObject().put("id", id).put("sequence", sequence).put("revision", revision)

    companion object {
        fun parse(value: JSONObject): FavoriteNoteVersion? =
            FavoriteNoteVersion(value.favoriteLong("id"), value.favoriteLong("sequence"), value.optString("revision")).takeIf { it.valid }

        fun of(record: JSONObject): FavoriteNoteVersion? = if (!record.has("rich")) null else
            parse(JSONObject().put("id", record.favoriteLong("id")).put("sequence", record.favoriteLong("sequence"))
                .put("revision", record.getJSONObject("rich").optString("revision")))
    }
}

/** The same admission rules the wire validator applies to note create and edit plans. */
internal object FavoriteNoteRules {
    const val MAX_TEXT_CHARS = 100_000
    const val MAX_LINE_CHARS = 10_000
    const val MAX_BLOCKS = 61

    fun blocksProblem(blocks: List<FavoriteNoteBlock>): String? {
        if (blocks.isEmpty()) return tr("笔记内容不能为空.")
        if (blocks.size > MAX_BLOCKS) return tr("笔记最多 {0} 段（每行一段，媒体各占一段）.", MAX_BLOCKS)
        var chars = 0L
        val anchors = HashSet<String>()
        for (block in blocks) {
            when (block) {
                is FavoriteNoteBlock.Text -> {
                    chars += block.text.length
                    if (chars > MAX_TEXT_CHARS) return tr("笔记正文不能超过 {0} 字.", MAX_TEXT_CHARS)
                    if (block.text.any { it.isISOControl() && it != '\n' && it != '\t' && it != '\r' }) return tr("笔记不能包含控制字符.")
                    if (block.text.split('\n').any { it.length > MAX_LINE_CHARS }) return tr("笔记单行不能超过 {0} 字.", MAX_LINE_CHARS)
                }
                is FavoriteNoteBlock.Keep -> {
                    if (!validSha256(block.anchor)) return tr("笔记媒体锚点无效.")
                    if (!anchors.add(block.anchor)) return tr("笔记媒体不能重复保留.")
                }
            }
        }
        return null
    }

    /** One text block per line mirrors the body writer: a "<p>" per non-empty line, "<br/>" per empty line. */
    fun textBlocks(text: String): List<FavoriteNoteBlock> =
        text.split('\n').map { FavoriteNoteBlock.Text(it) as FavoriteNoteBlock }

    /** Text first, then the kept media: an edited note keeps its media at the end. */
    fun blocks(text: String, anchors: List<String>): List<FavoriteNoteBlock> =
        textBlocks(text) + anchors.map { FavoriteNoteBlock.Keep(it) as FavoriteNoteBlock }

    fun plainText(blocks: List<FavoriteNoteBlock>): String =
        blocks.filterIsInstance<FavoriteNoteBlock.Text>().joinToString("\n") { it.text }

    fun anchors(blocks: List<FavoriteNoteBlock>): List<String> =
        blocks.filterIsInstance<FavoriteNoteBlock.Keep>().map { it.anchor }
}

internal object FavoriteNoteReader {
    /**
     * Strict inverse of the body writer: "<p>" paragraphs and "<br/>" empty lines only, plus
     * media "<object>" anchors the detail lists. Any other markup makes the note read-only, so
     * an edit can never silently drop formatting it does not understand.
     */
    fun read(html: String, anchors: Set<String>): List<FavoriteNoteBlock>? {
        val blocks = ArrayList<FavoriteNoteBlock>()
        val text = StringBuilder()
        fun line() {
            blocks.add(FavoriteNoteBlock.Text(unescape(text.toString())))
            text.setLength(0)
        }
        var index = 0
        while (index < html.length) {
            if (html[index] != '<') { text.append(html[index]); index++; continue }
            val end = html.indexOf('>', index)
            if (end < 0) return null
            val tag = html.substring(index, end + 1)
            index = end + 1
            when {
                tag == "<p>" -> if (text.isNotBlank()) return null else text.setLength(0)
                tag == "</p>" -> line()
                tag == "<br/>" || tag == "<br>" || tag == "<br />" -> if (text.isNotBlank()) return null else blocks.add(FavoriteNoteBlock.Text("")).also { text.setLength(0) }
                tag.startsWith("<object") -> {
                    if (text.isNotBlank()) return null
                    text.setLength(0)
                    val anchor = attribute(tag, "id")?.let(::anchorOf) ?: return null
                    if (anchor !in anchors) return null
                    if (!tag.endsWith("/>")) {
                        val close = html.indexOf("</object>", index)
                        if (close < 0 || html.substring(index, close).isNotBlank()) return null
                        index = close + "</object>".length
                    }
                    blocks.add(FavoriteNoteBlock.Keep(anchor))
                }
                else -> return null
            }
        }
        return if (text.isBlank()) blocks else null
    }

    /** Rust keeps media by the lowercase hex SHA-256 of the object's html id. */
    fun anchorOf(htmlID: String): String =
        MessageDigest.getInstance("SHA-256").digest(htmlID.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun attribute(tag: String, name: String): String? {
        val marker = name + "=\""
        val start = tag.indexOf(marker)
        if (start < 0) return null
        val from = start + marker.length
        val stop = tag.indexOf('"', from)
        return if (stop < 0) null else tag.substring(from, stop)
    }

    private fun unescape(value: String): String = value
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&apos;", "'").replace("&nbsp;", " ").replace("&#160;", " ")
        .replace("&amp;", "&")
}

/** Requests for "xm_session_favorite_upload", which reads "favorite_notes::Request" directly. */
internal object FavoriteNoteRequests {
    const val MAX_CONTROL_BYTES = 1024 * 1024

    fun create(account: String, operation: String, blocks: List<FavoriteNoteBlock>): JSONObject =
        plan(account, operation, JSONObject().put("kind", "create").put("blocks", blocksJson(blocks)))

    fun edit(account: String, operation: String, version: FavoriteNoteVersion, blocks: List<FavoriteNoteBlock>): JSONObject =
        plan(account, operation, JSONObject().put("kind", "edit").put("version", version.json()).put("blocks", blocksJson(blocks)))

    /** The host adds its foreground lease; the request carries it as "generation". */
    fun bind(request: JSONObject, generation: Long): JSONObject = JSONObject(request.toString()).put("generation", generation)

    private fun plan(account: String, operation: String, plan: JSONObject): JSONObject {
        require(validFavoriteOperation(operation)) { tr("笔记操作号无效") }
        val request = JSONObject().put("account", account).put("operation", operation).put("plan", plan)
        require(request.toString().toByteArray().size <= MAX_CONTROL_BYTES) { tr("笔记请求过大") }
        return request
    }

    fun blocksJson(blocks: List<FavoriteNoteBlock>): JSONArray = JSONArray().apply {
        blocks.forEach { block ->
            put(
                when (block) {
                    is FavoriteNoteBlock.Text -> JSONObject().put("kind", "text").put("text", block.text)
                    is FavoriteNoteBlock.Keep -> JSONObject().put("kind", "keep").put("anchor", block.anchor)
                },
            )
        }
    }

    /** Inverse of [blocksJson]; used to validate a restored journal entry. */
    fun parseBlocks(array: JSONArray): List<FavoriteNoteBlock> = List(array.length()) { index ->
        val item = array.getJSONObject(index)
        when (val kind = item.getString("kind")) {
            "text" -> FavoriteNoteBlock.Text(item.getString("text")) as FavoriteNoteBlock
            "keep" -> FavoriteNoteBlock.Keep(item.getString("anchor")) as FavoriteNoteBlock
            else -> throw IllegalArgumentException(tr("未知笔记段落 {0}", kind))
        }
    }
}
