package dev.agentwechat.litetalk.workspace

/**
 * Rust `directory::valid_name_peers`（rust/crates/protocol-bridge/src/directory.rs:267）的 Kotlin 镜像。
 *
 * 契约：每批 1..=2 个 peer，去重；合法标识（非空、≤256 字节、无空白/控制符）；不能是本人；
 * 不能是内置号；含 '@' 时后缀只能是 openim | kefu.openim | app（这三种必须单独一批）|
 * chatroom | im.chatroom | qy_g。
 *
 * 违反这些规则时 Rust 返回 `invalid_page`，整批失败，客户端绝不能把未过滤的会话 id 直接打包。
 */
internal object DirectoryNamePeers {
    private val soloSuffixes = setOf("openim", "kefu.openim", "app")
    private val groupSuffixes = setOf("chatroom", "im.chatroom", "qy_g")

    fun eligible(id: String, own: String?): Boolean {
        if (id.isEmpty() || id.toByteArray(Charsets.UTF_8).size > 256) return false
        if (id.any { it.isWhitespace() || it.isISOControl() }) return false
        if (own != null && id.equals(own, ignoreCase = true)) return false
        if (conversationPeerFamily(id) == 1) return false
        val at = id.indexOf('@')
        if (at < 0) return true
        if (at == 0) return false
        val suffix = id.substring(at + 1)
        return suffix in soloSuffixes || suffix in groupSuffixes
    }

    /** OpenIM / 企业微信客服 / 小程序：Rust 要求 `peers.len() == 1`。 */
    fun solo(id: String): Boolean = id.substringAfter('@', "") in soloSuffixes

    /** 过滤并按 Rust 规则分批（默认每批最多 2 个；solo 后缀独占一批）。 */
    fun batches(ids: List<String>, own: String?, max: Int = 2): List<List<String>> {
        require(max in 1..2) { "directory_names 每批最多 2 个 peer" }
        val candidates = ids.filter { eligible(it, own) }.distinct()
        val result = ArrayList<List<String>>()
        var index = 0
        while (index < candidates.size) {
            val first = candidates[index]
            if (max == 1 || solo(first)) {
                result += listOf(first)
                index += 1
                continue
            }
            val second = candidates.getOrNull(index + 1)
            if (second != null && !solo(second)) {
                result += listOf(first, second)
                index += 2
            } else {
                result += listOf(first)
                index += 1
            }
        }
        return result
    }

    /** `directory::valid_conversation_peers`（directory.rs:351）：1..=2 个 business_candidate。 */
    fun conversationContactEligible(id: String, own: String?): Boolean {
        if (own != null && id.equals(own, ignoreCase = true)) return false
        return conversationPeerFamily(id) == 3
    }

    fun conversationContactBatches(ids: List<String>, own: String?, max: Int = 2): List<List<String>> {
        require(max in 1..2) { "conversation_contacts 每批最多 2 个 peer" }
        return ids.filter { conversationContactEligible(it, own) }.distinct().chunked(max)
    }
}
