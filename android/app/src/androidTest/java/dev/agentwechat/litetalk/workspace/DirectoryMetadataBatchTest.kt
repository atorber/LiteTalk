package dev.agentwechat.litetalk.workspace

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批量会话元数据（`directory_names`）的纯逻辑测试：分批上限、非法目标跳过、
 * 一批失败即停、缺员补查，以及 pinned / muted 合并不覆盖在途 pending、不丢弃已有 version。
 * 用注入的 call / merge 代替真实会话，不发网络。
 */
class DirectoryMetadataBatchTest {
    private fun profile(id: String, pinned: Boolean? = null, muted: Boolean? = null): JSONObject =
        JSONObject().put("id", id).apply {
            pinned?.let { put("pinned", it) }
            muted?.let { put("muted", it) }
        }

    private fun reply(vararg profiles: JSONObject): JSONObject =
        JSONObject().put("directoryNames", JSONArray().apply { profiles.forEach { put(it) } })

    /** 记录每一次 call 的 peers，并可注入失败。 */
    private class Recorder(val respond: suspend (List<String>) -> JSONObject) {
        val calls = mutableListOf<List<String>>()
        var failOnCall: Int? = null
        suspend fun call(peers: List<String>): JSONObject {
            calls += peers
            failOnCall?.let { if (calls.size == it) throw IllegalStateException("injected failure") }
            return respond(peers)
        }
    }

    private fun fullRecorder() = Recorder { peers -> reply(*peers.map { profile(it) }.toTypedArray()) }

    @Test
    fun batchesCapAtTwoPeersAndSkipInvalidTargets() = runBlocking {
        val own = "self"
        val threads = listOf(
            "peer_a", "peer_b", "peer_c", "peer_d",
            // 非法目标：内置号、商业号、自己、畸形 id、成员名不合法的群。
            "filehelper", "gh_deadbeef", own, "", "@", "bad@@chatroom",
        )
        val recorder = fullRecorder()
        val merged = mutableListOf<JSONObject>()
        val applied = loadDirectoryBatches(threads, own, recorder::call, { merged += it })
        assertEquals(2, applied)
        // 两两一批、只发合法目标，且剔除重复。
        assertEquals(listOf(listOf("peer_a", "peer_b"), listOf("peer_c", "peer_d")), recorder.calls)
        assertEquals(4, merged.size)
    }

    @Test
    fun oneFailingBatchStopsTheRound() = runBlocking {
        val recorder = fullRecorder()
        recorder.failOnCall = 2
        val merged = mutableListOf<JSONObject>()
        val applied = loadDirectoryBatches(listOf("peer_a", "peer_b", "peer_c", "peer_d"), "self", recorder::call, { merged += it })
        // 第 1 批成功、第 2 批失败即停，之后不再发。
        assertEquals(1, applied)
        assertEquals(2, recorder.calls.size)
        assertEquals(2, merged.size)
    }

    @Test
    fun oneFailingCallStopsTheRound() = runBlocking {
        val recorder = fullRecorder()
        recorder.failOnCall = 1
        val applied = loadDirectoryBatches(listOf("peer_a", "peer_b"), "self", recorder::call, {})
        assertEquals(0, applied)
    }

    @Test
    fun replyWithoutDirectoryNamesStopsTheRound() = runBlocking {
        val recorder = Recorder { _ -> JSONObject().put("kind", "error") }
        val applied = loadDirectoryBatches(listOf("peer_a", "peer_b"), "self", recorder::call, {})
        assertEquals(0, applied)
    }

    @Test
    fun missingPeersGetOneFollowupLookup() = runBlocking {
        // 批量只回第一个 peer；单 peer 补查也只回自己。
        val recorder = Recorder { peers -> reply(profile(peers.first())) }
        val merged = mutableListOf<JSONObject>()
        val applied = loadDirectoryBatches(listOf("peer_a", "peer_b"), "self", recorder::call, { merged += it })
        assertEquals(1, applied)
        // 批量 [peer_a, peer_b] 之后，对缺员的 peer_b 各补查一次。
        assertEquals(listOf(listOf("peer_a", "peer_b"), listOf("peer_b")), recorder.calls)
        assertEquals(2, merged.size)
    }

    @Test
    fun followupFailureIsIgnoredAndDoesNotStopTheRound() = runBlocking {
        // 批量成功、缺员补查抛错：补查失败不再重试，但也不终止后续批次。
        val recorder = Recorder { peers ->
            if (peers.size == 1) throw IllegalStateException("followup failure")
            reply(profile(peers.first()))
        }
        val merged = mutableListOf<JSONObject>()
        val applied = loadDirectoryBatches(listOf("peer_a", "peer_b", "peer_c", "peer_d"), "self", recorder::call, { merged += it })
        assertEquals(2, applied)
        assertEquals(listOf(listOf("peer_a", "peer_b"), listOf("peer_b"), listOf("peer_c", "peer_d"), listOf("peer_d")), recorder.calls)
        assertEquals(2, merged.size)
    }

    @Test
    fun batchLimitBoundsTheRound() = runBlocking {
        val recorder = fullRecorder()
        val applied = loadDirectoryBatches(
            listOf("peer_a", "peer_b", "peer_c", "peer_d"), "self", recorder::call, {}, batchLimit = 1,
        )
        assertEquals(1, applied)
        assertEquals(1, recorder.calls.size)
    }

    @Test
    fun invalidBatchSizesAreRejected() = runBlocking {
        var rejected = 0
        for (size in listOf(0, 3)) {
            try {
                loadDirectoryBatches(listOf("peer_a"), "self", { reply() }, {}, batchSize = size)
            } catch (_: IllegalArgumentException) {
                rejected++
            }
        }
        assertEquals(2, rejected)
    }

    @Test
    fun mergeAppliesDisplayBooleansWithoutClobberingPendingOrVersion() {
        val entries = mutableMapOf<String, ThreadPreferenceEntry>()
        // 在途乐观预览：那次尝试持有这一行，批量值必须整条不动。
        val pendingAttempt = ThreadPreferenceAttempt(
            thread = "peer_a", operation = "op", expectedVersion = "", kind = ThreadPreferenceKind.PIN,
            value = true, requireUnfold = false,
        )
        entries["peer_a"] = ThreadPreferenceEntry(pinned = false).preview(pendingAttempt)
        // 已确认行：version / canPin / canMute / groupFolded 必须保留，只覆盖展示布尔。
        entries["peer_b"] = ThreadPreferenceEntry(version = "v1", pinned = false, muted = false, canPin = false, canMute = false)
        // 全新行：默认骨架上直接落展示值。
        val updated = mergeDirectoryPreferences(
            entries,
            listOf(profile("peer_a", pinned = true, muted = true), profile("peer_b", pinned = true, muted = true), profile("peer_new", pinned = true)),
            "self",
        )
        assertEquals(2, updated)
        assertEquals(ThreadPreferenceEntry(pinned = false).preview(pendingAttempt), entries["peer_a"])
        assertEquals(
            ThreadPreferenceEntry(version = "v1", pinned = true, muted = true, canPin = false, canMute = false),
            entries["peer_b"],
        )
        assertEquals(ThreadPreferenceEntry(pinned = true), entries["peer_new"])
    }

    @Test
    fun mergeKeepsAbsentBooleansAndSkipsInvalidThreads() {
        val entries = mutableMapOf(
            "peer_a" to ThreadPreferenceEntry(pinned = true, muted = true),
            "gh_official" to ThreadPreferenceEntry(pinned = true),
        )
        // 只带 muted（不带 pinned）的 profile：pinned 保持原值；gh_ 目标整条跳过。
        val updated = mergeDirectoryPreferences(
            entries, listOf(profile("peer_a", muted = false), profile("gh_official", muted = false)), "self",
        )
        assertEquals(1, updated)
        assertEquals(ThreadPreferenceEntry(pinned = true, muted = false), entries["peer_a"])
        assertEquals(ThreadPreferenceEntry(pinned = true), entries["gh_official"])
    }

    @Test
    fun mergeIgnoresProfilesWithoutDisplayBooleans() {
        val entries = mutableMapOf("peer_a" to ThreadPreferenceEntry())
        assertEquals(0, mergeDirectoryPreferences(entries, listOf(profile("peer_a")), "self"))
        assertEquals(ThreadPreferenceEntry(), entries["peer_a"])
    }

    @Test
    fun mergeSkipsUnknownTargetsThatAreNotPreferenceTargets() {
        // `@im.chatroom` 只在 read_sync::valid_target 里放宽；偏好目标判定（thread_preferences
        // 的 valid_target）不含它，合并入口与批量入口用同一判定，此处同样跳过。
        val entries = mutableMapOf<String, ThreadPreferenceEntry>()
        assertEquals(0, mergeDirectoryPreferences(entries, listOf(profile("room@im.chatroom", pinned = true)), "self"))
        assertTrue(entries.isEmpty())
    }
}
