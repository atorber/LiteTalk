package dev.agentwechat.litetalk.workspace

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 置顶 / 免打扰偏好状态机的纯函数测试（不发网络、不碰账号）：
 * 乐观预览 → 回执落定 / 回滚、置顶排序稳定性、协议 JSON 的解析与拒绝、目标合法性。
 */
class ThreadPreferencesTest {
    private val version = "f".repeat(64)
    private val otherVersion = "0".repeat(64)
    private val operation = "11111111-2222-3333-4444-555555555555"
    private val defaultVersion = "f".repeat(64)

    private fun attempt(
        kind: ThreadPreferenceKind,
        value: Boolean,
        thread: String = "peer_a",
        expected: String = version,
        requireUnfold: Boolean = false,
    ) = ThreadPreferenceAttempt(
        thread = thread,
        operation = operation,
        expectedVersion = expected,
        kind = kind,
        value = value,
        requireUnfold = requireUnfold,
    )

    private fun snapshot(
        thread: String = "peer_a",
        version: String = defaultVersion,
        pinned: Boolean? = false,
        muted: Boolean? = null,
        groupFolded: Boolean? = null,
        canPin: Boolean = true,
        canMute: Boolean = true,
    ) = ThreadPreferenceSnapshot(thread, version, pinned, muted, groupFolded, canPin, canMute)

    private fun conversation(id: String) = Conversation(id, "preview", 1_000L, false)

    // ---- 乐观预览 → 确认 ----

    @Test
    fun optimisticPreviewShowsTargetStateBeforeReceipt() {
        val confirmed = ThreadPreferenceEntry(version = version, pinned = false, muted = null)
        val preview = confirmed.preview(attempt(ThreadPreferenceKind.PIN, value = true))
        // 行上立刻显示图钉（乐观预览），但确认值还是 false，失败可回滚。
        assertTrue(preview.effectivePinned)
        assertFalse(preview.settled)
        assertEquals(false, preview.pinned)
    }

    @Test
    fun confirmedReceiptAdoptsObservedSnapshotAndClearsPending() {
        val confirmed = ThreadPreferenceEntry(version = version, pinned = false, muted = false)
        val attempt = attempt(ThreadPreferenceKind.PIN, value = true)
        val observed = snapshot(pinned = true, version = otherVersion)
        val outcome = ThreadPreferenceOutcome("confirmed", operation, approvalRequired = false, observed = observed)

        val settled = settleThreadPreference(confirmed, attempt, outcome)

        assertFalse(settled.failed)
        assertNull(settled.notice)
        assertEquals(true, settled.entry.pinned)
        assertNull(settled.entry.pending)
        assertEquals(otherVersion, settled.entry.version)
        assertTrue(settled.entry.settled)
    }

    @Test
    fun rejectedReceiptRollsBackPreviewWithReadableNotice() {
        val confirmed = ThreadPreferenceEntry(version = version, pinned = false, muted = false)
        val attempt = attempt(ThreadPreferenceKind.MUTE, value = true)
        val outcome = ThreadPreferenceOutcome("rejected", operation, approvalRequired = false, observed = null)

        val settled = settleThreadPreference(confirmed, attempt, outcome)

        assertTrue(settled.failed)
        assertEquals(REJECTED_NOTICE, settled.notice)
        assertNull(settled.entry.pending)
        assertEquals(false, settled.entry.muted)
        assertTrue(settled.entry.settled)
    }

    @Test
    fun staleReceiptAdoptsServerStateWithoutMarkingFailure() {
        val confirmed = ThreadPreferenceEntry(version = version, pinned = true, muted = false)
        // 别处已把置顶关掉：服务端回 stale + observed(pinned=false)。
        val attempt = attempt(ThreadPreferenceKind.PIN, value = true)
        val observed = snapshot(pinned = false, version = otherVersion)
        val outcome = ThreadPreferenceOutcome("stale", operation, approvalRequired = false, observed = observed)

        val settled = settleThreadPreference(confirmed, attempt, outcome)

        // stale 不算失败（本地没有错），但要把预览回滚成服务端的最新状态。
        assertFalse(settled.failed)
        assertEquals(STALE_NOTICE, settled.notice)
        assertEquals(false, settled.entry.pinned)
        assertEquals(otherVersion, settled.entry.version)
    }

    @Test
    fun confirmedWithoutMatchingObservedIsAmbiguousAndNotResubmitted() {
        val confirmed = ThreadPreferenceEntry(version = version, pinned = false, muted = null)
        // status=confirmed 但 observed 与请求不一致：含糊回执，回滚 + 提示，绝不重放。
        val attempt = attempt(ThreadPreferenceKind.PIN, value = true)
        val observed = snapshot(pinned = false, version = otherVersion)
        val outcome = ThreadPreferenceOutcome("confirmed", operation, approvalRequired = false, observed = observed)

        val settled = settleThreadPreference(confirmed, attempt, outcome)

        assertTrue(settled.failed)
        assertEquals(AMBIGUOUS_NOTICE, settled.notice)
        assertEquals(false, settled.entry.pinned)
        assertNull(settled.entry.pending)
    }

    @Test
    fun receiptForDifferentOperationIsAmbiguous() {
        val confirmed = ThreadPreferenceEntry(version = version)
        val attempt = attempt(ThreadPreferenceKind.PIN, value = true)
        val outcome = ThreadPreferenceOutcome("confirmed", "99999999-9999-9999-9999-999999999999", false, snapshot(pinned = true))

        val settled = settleThreadPreference(confirmed, attempt, outcome)

        assertTrue(settled.failed)
        assertEquals(AMBIGUOUS_NOTICE, settled.notice)
        assertNull(settled.entry.pending)
    }

    @Test
    fun approvalRequiredRollsBackWithNotice() {
        val confirmed = ThreadPreferenceEntry(version = version, pinned = false, muted = false)
        val attempt = attempt(ThreadPreferenceKind.MUTE, value = true)
        val outcome = ThreadPreferenceOutcome("confirmed", operation, approvalRequired = true, observed = null)

        val settled = settleThreadPreference(confirmed, attempt, outcome)

        assertTrue(settled.failed)
        assertEquals(APPROVAL_NOTICE, settled.notice)
        assertEquals(false, settled.entry.muted)
    }

    @Test
    fun mergeReadKeepsInFlightAttemptButSettledEntryAdoptsSnapshot() {
        val attempt = attempt(ThreadPreferenceKind.PIN, value = true)
        val pending = ThreadPreferenceEntry(version = version, pinned = false)
            .preview(attempt)
        // 在途时读到服务端快照：预览不能被冲掉（那次尝试还持有这一行）。
        assertEquals(pending, pending.mergeRead(snapshot(pinned = true, version = otherVersion)))
        // 已落定的条目读快照则直接采纳。
        val settled = ThreadPreferenceEntry(version = version, pinned = false)
        assertEquals(true, settled.mergeRead(snapshot(pinned = true, version = otherVersion)).pinned)
    }

    @Test
    fun rollbackDropsPreviewOnly() {
        val confirmed = ThreadPreferenceEntry(version = version, pinned = false, muted = true)
        val preview = confirmed.preview(attempt(ThreadPreferenceKind.PIN, value = true))
        val rolledBack = preview.rollback()
        assertEquals(confirmed, rolledBack)
        assertFalse(rolledBack.effectivePinned)
        assertTrue(rolledBack.effectiveMuted)
    }

    // ---- 置顶排序稳定性 ----

    @Test
    fun pinnedThreadsMoveToFrontKeepingStableOrder() {
        val a = conversation("peer_a")
        val b = conversation("peer_b")
        val c = conversation("peer_c")
        val d = conversation("peer_d")
        val ordered = orderThreads(listOf(a, b, c, d), pinned = setOf("peer_c", "peer_a"))
        // 置顶分组内保持原有顺序（a 在 c 前），未置顶分组同理（b 在 d 前）。
        assertEquals(listOf(a, c, b, d), ordered)
    }

    @Test
    fun emptyPinnedSetLeavesListUntouched() {
        val threads = listOf(conversation("peer_a"), conversation("peer_b"))
        assertEquals(threads, orderThreads(threads, pinned = emptySet()))
        // 未知 id 的置顶集合也不能重排列表。
        assertEquals(threads, orderThreads(threads, pinned = setOf("missing")))
    }

    // ---- 协议 JSON 解析 ----

    @Test
    fun snapshotWithInvalidVersionIsRejectedEntirely() {
        assertNull(parseThreadPreferenceSnapshot(JSONObject().put("thread", "peer_a").put("version", "abc")))
        assertNull(parseThreadPreferenceSnapshot(JSONObject().put("thread", "peer_a").put("version", version.uppercase())))
        assertNull(parseThreadPreferenceSnapshot(JSONObject().put("thread", "").put("version", version)))
    }

    @Test
    fun snapshotParsesConfirmedFields() {
        val view = JSONObject()
            .put("thread", "peer_a")
            .put("version", version)
            .put("pinned", true)
            .put("groupFolded", false)
            .put("canMute", false)
        val parsed = parseThreadPreferenceSnapshot(view)!!
        assertEquals("peer_a", parsed.thread)
        assertEquals(version, parsed.version)
        assertEquals(true, parsed.pinned)
        assertNull(parsed.muted)
        assertEquals(false, parsed.groupFolded)
        assertTrue(parsed.canPin)
        assertFalse(parsed.canMute)
        assertFalse(parsed.supports(ThreadPreferenceKind.MUTE))
    }

    @Test
    fun outcomeParserRequiresExactEnvelope() {
        val good = JSONObject()
            .put("kind", "thread_preference_outcome")
            .put("threadPreferenceOutcome", JSONObject()
                .put("status", "confirmed")
                .put("operation", operation)
                .put("observed", JSONObject()
                    .put("thread", "peer_a")
                    .put("version", version)
                    .put("pinned", true)))
        val parsed = parseThreadPreferenceOutcome(good)!!
        assertEquals("confirmed", parsed.status)
        assertEquals(operation, parsed.operation)
        assertEquals(true, parsed.observed?.pinned)
        // 错的 kind、缺 status、缺嵌套对象都按「形状不对」返回 null。
        assertNull(parseThreadPreferenceOutcome(JSONObject().put("kind", "threadPreferences").put("threadPreferences", JSONObject())))
        assertNull(parseThreadPreferenceOutcome(JSONObject().put("kind", "thread_preference_outcome").put("threadPreferenceOutcome", JSONObject().put("status", ""))))
        assertNull(parseThreadPreferenceOutcome(JSONObject().put("kind", "thread_preference_outcome")))
    }

    @Test
    fun attemptIntentCarriesExactlyTheSevenProtocolKeys() {
        val account = "wxid_owner"
        val intent = attempt(ThreadPreferenceKind.PIN, value = true, requireUnfold = true).toIntent(account)
        val keys = mutableSetOf<String>()
        val iterator = intent.keys()
        while (iterator.hasNext()) keys.add(iterator.next())
        assertEquals(
            setOf("account", "thread", "operation", "expected_version", "kind", "value", "require_unfold"),
            keys,
        )
        assertEquals("pin", intent.getString("kind"))
        assertEquals(account, intent.getString("account"))
        assertTrue(intent.getBoolean("require_unfold"))
    }

    @Test
    fun foldedGroupRequiresUnfoldOnlyForTheOperationsThatNeedIt() {
        val folded = snapshot(groupFolded = true)
        // 折叠群置顶、或恢复提醒（mute=false）都必须带 require_unfold（rust needs_unfold 镜像）。
        assertTrue(folded.requiresUnfold(ThreadPreferenceKind.PIN, value = true))
        assertTrue(folded.requiresUnfold(ThreadPreferenceKind.MUTE, value = false))
        assertFalse(folded.requiresUnfold(ThreadPreferenceKind.PIN, value = false))
        assertFalse(folded.requiresUnfold(ThreadPreferenceKind.MUTE, value = true))
        assertFalse(snapshot(groupFolded = false).requiresUnfold(ThreadPreferenceKind.PIN, value = true))
    }

    // ---- 可编辑目标（少发注定失败的请求） ----

    @Test
    fun editableTargetsMirrorRustValidTarget() {
        assertTrue(isThreadPreferenceTarget("room@chatroom", "wxid_owner"))
        assertTrue(isThreadPreferenceTarget("wxid_friend", "wxid_owner"))
        assertTrue(isThreadPreferenceTarget("GHID_12ab", "wxid_owner"))
        assertFalse(isThreadPreferenceTarget("wxid_owner", "wxid_owner"))
        assertFalse(isThreadPreferenceTarget("filehelper", "wxid_owner"))
        assertFalse(isThreadPreferenceTarget("weixin", "wxid_owner"))
        assertFalse(isThreadPreferenceTarget("gh_abc123", "wxid_owner"))
        assertFalse(isThreadPreferenceTarget("bad@peer@chatroom", "wxid_owner"))
        assertFalse(isThreadPreferenceTarget("@chatroom", "wxid_owner"))
        assertFalse(isThreadPreferenceTarget("bad\nid", "wxid_owner"))
        assertFalse(isThreadPreferenceTarget("", "wxid_owner"))
    }

    @Test
    fun operationIdsAreCanonicalLowercaseUuids() {
        val generated = newPreferenceOperation()
        assertTrue(generated.matches(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")))
        assertNotEquals(newPreferenceOperation(), generated)
        assertTrue(VERSION_PATTERN.matches(version))
        assertFalse(VERSION_PATTERN.matches(version.substring(1)))
        assertFalse(VERSION_PATTERN.matches(version.uppercase()))
    }
}
