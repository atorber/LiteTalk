package dev.agentwechat.litetalk.moments.retention

import dev.agentwechat.litetalk.moments.MomentPost
import dev.agentwechat.litetalk.moments.MomentsSnapshot

/** [MomentsRetentionPolicy.merge] 的纯逻辑结果；records 仍是全量（含其他账号原样保留）。 */
internal data class MomentsRetentionMerge(
    val records: List<MomentsRetentionRecord>,
    val saved: Int,
    val skipped: Int,
    val evicted: Int,
)

/**
 * P02 的纯逻辑：500 活跃窗口、LRU 淘汰、账号隔离、隐藏标记与本地核验。
 * 不引用 android.*，可直接在宿主 JUnit 中执行；SQLite 只负责持久化这些结果。
 *
 * 窗口语义：每个账号最多保留 [ACTIVE_WINDOW] 行，按 [MomentsRetentionRecord.lastViewedAt]
 * 降序（最近看过的最优先）；同一时刻按动态编号（十进制 u64 数值）降序保留较新的动态。
 * 超出时从队尾（最久未看、同刻编号更小者）淘汰。总字节超过 [MAX_ACCOUNT_BYTES] 时
 * 同样从最久未看的一端继续淘汰。其他账号的行永不参与计算，也不会被改动。
 */
internal object MomentsRetentionPolicy {
    const val ACTIVE_WINDOW = 500
    const val MAX_ACCOUNT_BYTES = 24L * 1024 * 1024
    const val VERIFY_TARGET_LIMIT = 100

    /**
     * 把一次成功读取的 [incoming] 窗口并入 [records]（只影响 [account]）。
     * [now] 是本次查看/刷新时间；incoming 里每一条都记为刚看过。既有的本机隐藏标记保留。
     * 单条超过 [MomentsRetentionCodec.MAX_POST_BYTES]、编号/版本非法的条目计入 skipped，不会写入。
     */
    fun merge(
        account: String,
        records: List<MomentsRetentionRecord>,
        incoming: List<MomentPost>,
        now: Long,
        window: Int = ACTIVE_WINDOW,
        maxBytes: Long = MAX_ACCOUNT_BYTES,
    ): MomentsRetentionMerge {
        require(account.isNotBlank()) { "retention account must not be blank" }
        require(now >= 0) { "retention time must not be negative" }
        require(window > 0) { "retention window must be positive" }
        require(maxBytes > 0) { "retention byte budget must be positive" }
        require(incoming.map { it.id }.distinct().size == incoming.size) { "retention snapshot contains duplicate ids" }

        val others = records.filter { it.account != account }
        val mine = records.filter { it.account == account }.associateByTo(LinkedHashMap()) { it.postId }
        val previous = HashMap(mine)
        var saved = 0
        var skipped = 0
        for (post in incoming) {
            if (!MomentsRetentionCodec.canonicalId(post.id) || !MomentsRetentionCodec.validVersion(post.version)) {
                skipped++
                continue
            }
            val payload = try { MomentsRetentionCodec.encode(post) } catch (_: Exception) { null }
            if (payload == null || payload.toByteArray(Charsets.UTF_8).size > MomentsRetentionCodec.MAX_POST_BYTES) {
                skipped++
                continue
            }
            val prior = previous[post.id]
            // 本机隐藏的条目：仍然更新内容与版本，但保留 hidden 标记且不把查看时间推到最新，
            // 以免它重新占住活跃窗口的位置；窗口满时它会最先被淘汰。
            mine[post.id] = MomentsRetentionRecord(
                account = account,
                postId = post.id,
                postJson = payload,
                version = post.version,
                lastViewedAt = if (prior?.hidden == true) prior.lastViewedAt else now,
                hidden = prior?.hidden ?: false,
                hiddenAt = prior?.hiddenAt ?: 0L,
            )
            saved++
        }

        val ranked = mine.values.sortedWith(
            compareByDescending<MomentsRetentionRecord> { it.lastViewedAt }
                .thenComparator { a, b -> b.postId.toULong().compareTo(a.postId.toULong()) },
        )
        val kept = ranked.take(window).toMutableList()
        var bytes = kept.sumOf { it.payloadBytes.toLong() }
        while (kept.isNotEmpty() && bytes > maxBytes) {
            val removed = kept.removeAt(kept.size - 1)
            bytes -= removed.payloadBytes
        }
        val evicted = mine.size - kept.size
        return MomentsRetentionMerge(others + kept, saved, skipped, evicted)
    }

    /** 由记录投影出可离线展示的快照：排除隐藏与坏行，按动态编号数值降序（新→旧）。 */
    fun snapshot(
        account: String,
        records: List<MomentsRetentionRecord>,
        more: Boolean = false,
        limited: Boolean? = null,
    ): MomentsSnapshot {
        val posts = visiblePosts(account, records)
        return MomentsSnapshot(posts, more, limited ?: (posts.size >= ACTIVE_WINDOW))
    }

    /** 该账号全部未隐藏、可解码的动态，按动态编号数值降序。 */
    fun visiblePosts(account: String, records: List<MomentsRetentionRecord>): List<MomentPost> =
        records.asSequence()
            .filter { it.account == account && !it.hidden }
            .mapNotNull { record ->
                runCatching { MomentsRetentionCodec.decode(record.postJson) }.getOrNull()
                    ?.takeIf { it.id == record.postId }
            }
            .sortedByDescending { it.id.toULong() }
            .toList()

    /** 只改指定账号、指定动态的隐藏标记；其他账号的行原样返回。找不到时原样返回。 */
    fun setHidden(
        records: List<MomentsRetentionRecord>,
        account: String,
        postId: String,
        hidden: Boolean,
        now: Long = 0L,
    ): List<MomentsRetentionRecord> {
        if (!MomentsRetentionCodec.canonicalId(postId)) return records
        return records.map { record ->
            if (record.account == account && record.postId == postId) {
                record.copy(hidden = hidden, hiddenAt = if (hidden) now else 0L)
            } else record
        }
    }

    /** 本机隐藏后从界面快照里拿掉该条（不影响 more/limited 等其他字段）。 */
    fun withoutPost(snapshot: MomentsSnapshot, postId: String): MomentsSnapshot =
        snapshot.copy(posts = snapshot.posts.filterNot { it.id == postId })

    /**
     * 本地核验：逐行解码并交叉比对 postId/version，统计有效、损坏、隐藏、超额与字节数。
     * 纯本地校验，不发任何请求，也不据此断言服务端是否已删除。
     */
    fun verification(
        account: String,
        records: List<MomentsRetentionRecord>,
        window: Int = ACTIVE_WINDOW,
        maxBytes: Long = MAX_ACCOUNT_BYTES,
    ): MomentsRetentionVerification {
        val mine = records.filter { it.account == account }
        val seen = HashSet<String>()
        var valid = 0
        var invalid = 0
        var hidden = 0
        var bytes = 0L
        var oldest: Long? = null
        var newest: Long? = null
        for (record in mine) {
            bytes += record.payloadBytes.toLong()
            if (record.hidden) hidden++
            val first = seen.add(record.postId)
            val ok = first && runCatching {
                val post = MomentsRetentionCodec.decode(record.postJson)
                post.id == record.postId && post.version == record.version
            }.getOrDefault(false)
            if (ok) valid++ else invalid++
            oldest = oldest?.let { minOf(it, record.lastViewedAt) } ?: record.lastViewedAt
            newest = newest?.let { maxOf(it, record.lastViewedAt) } ?: record.lastViewedAt
        }
        return MomentsRetentionVerification(
            account = account,
            total = mine.size,
            valid = valid,
            invalid = invalid,
            hidden = hidden,
            excess = maxOf(0, mine.size - window),
            bytes = bytes,
            withinBudget = bytes <= maxBytes,
            oldestViewedAt = oldest,
            newestViewedAt = newest,
        )
    }

    /** 核验候选：未隐藏、未标记 deleted 的前 [limit] 条（默认 100，与 iOS 相同）。 */
    fun verificationTargets(
        account: String,
        records: List<MomentsRetentionRecord>,
        limit: Int = VERIFY_TARGET_LIMIT,
    ): List<MomentPost> {
        require(limit >= 0) { "verification limit must not be negative" }
        return visiblePosts(account, records).asSequence().filter { !it.deleted }.take(limit).toList()
    }
}
