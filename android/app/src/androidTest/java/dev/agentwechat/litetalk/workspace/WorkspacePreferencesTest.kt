package dev.agentwechat.litetalk.workspace

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * WorkspacePreferences 的持久化测试：分类筛选与已确认的会话偏好跨实例（= 进程重启）恢复，
 * 坏缓存安全退回默认，账号之间互不串数据。全部只碰 SharedPreferences，不发网络。
 */
@RunWith(AndroidJUnit4::class)
class WorkspacePreferencesTest {
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private val isolatedName = "workspace-preferences-test-${UUID.randomUUID()}"
    private val context = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            check(name == "app_preferences_v1") { "Unexpected preferences request: $name" }
            return base.getSharedPreferences(isolatedName, mode)
        }
    }
    private val storage: SharedPreferences
        get() = context.getSharedPreferences("app_preferences_v1", Context.MODE_PRIVATE)

    @After
    fun cleanup() {
        check(isolatedName.startsWith("workspace-preferences-test-"))
        check(isolatedName != "app_preferences_v1")
        // Only this test's random file is removed; never clear application preferences.
        base.deleteSharedPreferences(isolatedName)
    }

    private fun flushWrites() {
        // commit waits for earlier apply writes to this same isolated file to finish.
        assertTrue(storage.edit().putBoolean("test.flush", true).commit())
    }

    private fun preferenceKeyFor(account: String): String {
        // 发现本测试写入的偏好键（workspace_<account>-<hash>.preferences），用于注入坏缓存。
        val preferences = WorkspacePreferences(context, account)
        preferences.writePreferences(
            mapOf("peer_a" to ThreadPreferenceEntry(version = "f".repeat(64), pinned = true, muted = false)),
        )
        flushWrites()
        return storage.all.keys.single { it.endsWith(".preferences") }
    }

    @Test
    fun emptyStorageStartsWithDefaultsAndWritesNothing() {
        val preferences = WorkspacePreferences(context, "wxid_owner")
        assertEquals(emptySet<ConversationCategory>(), preferences.readFilter())
        assertTrue(preferences.readPreferences().isEmpty())
        assertTrue(storage.all.isEmpty())
    }

    @Test
    fun filterSelectionSurvivesNewInstance() {
        val preferences = WorkspacePreferences(context, "wxid_owner")
        preferences.writeFilter(setOf(ConversationCategory.DIRECT, ConversationCategory.OFFICIAL))
        flushWrites()
        assertEquals(
            setOf(ConversationCategory.DIRECT, ConversationCategory.OFFICIAL),
            WorkspacePreferences(context, "wxid_owner").readFilter(),
        )
        // 写回空选择（「全部」）同样持久。
        preferences.writeFilter(emptySet())
        flushWrites()
        assertEquals(emptySet<ConversationCategory>(), WorkspacePreferences(context, "wxid_owner").readFilter())
    }

    @Test
    fun corruptedFilterFallsBackToEmptySelection() {
        val key = preferenceKeyFor("wxid_owner").let { it.removeSuffix(".preferences") + ".filter" }
        assertTrue(storage.edit().putString(key, "not json").commit())
        assertEquals(emptySet<ConversationCategory>(), WorkspacePreferences(context, "wxid_owner").readFilter())
        assertTrue(storage.edit().putString(key, "").commit())
        assertEquals(emptySet<ConversationCategory>(), WorkspacePreferences(context, "wxid_owner").readFilter())
    }

    @Test
    fun confirmedPreferencesSurviveNewInstanceAndKeepDefaultsForMissingFields() {
        val version = "f".repeat(64)
        val other = "0".repeat(64)
        val preferences = WorkspacePreferences(context, "wxid_owner")
        preferences.writePreferences(
            mapOf(
                "peer_a" to ThreadPreferenceEntry(version = version, pinned = true, muted = false, groupFolded = false, canPin = true, canMute = false),
                "room@chatroom" to ThreadPreferenceEntry(version = other, pinned = false, muted = true),
            ),
        )
        flushWrites()

        val restored = WorkspacePreferences(context, "wxid_owner").readPreferences()
        assertEquals(
            ThreadPreferenceEntry(version = version, pinned = true, muted = false, groupFolded = false, canPin = true, canMute = false),
            restored["peer_a"],
        )
        // 写入侧省略的布尔字段（null = 未知）保持 null，canPin/canMute 默认 true。
        assertEquals(ThreadPreferenceEntry(version = other, pinned = false, muted = true), restored["room@chatroom"])
        // 重启后没有在途预览：pending 永不落盘。
        assertTrue(restored.values.all { it.pending == null })
    }

    @Test
    fun pendingAttemptsAndUnknownVersionsAreNeverPersisted() {
        val version = "f".repeat(64)
        val attempt = ThreadPreferenceAttempt(
            thread = "peer_a",
            operation = "11111111-2222-3333-4444-555555555555",
            expectedVersion = version,
            kind = ThreadPreferenceKind.MUTE,
            value = true,
            requireUnfold = false,
        )
        val preferences = WorkspacePreferences(context, "wxid_owner")
        preferences.writePreferences(
            mapOf(
                // 在途乐观预览：落盘会制造「图标在但服务端没生效」的假状态，必须跳过。
                "peer_a" to ThreadPreferenceEntry(version = version, pinned = false, muted = false).preview(attempt),
                // 还没读到版本的会话：跳过。
                "peer_b" to ThreadPreferenceEntry(version = null, pinned = true, muted = false),
                "peer_c" to ThreadPreferenceEntry(version = version, pinned = true, muted = true),
            ),
        )
        flushWrites()

        val restored = WorkspacePreferences(context, "wxid_owner").readPreferences()
        assertEquals(setOf("peer_c"), restored.keys)
        assertEquals(true, restored["peer_c"]?.pinned)
        assertEquals(true, restored["peer_c"]?.muted)
    }

    @Test
    fun corruptedPreferenceEntriesAreDroppedIndividually() {
        val version = "f".repeat(64)
        val key = preferenceKeyFor("wxid_owner")
        // 手工注入：一条坏 version + 一条好条目 + 一个非对象成员。
        val raw = JSONObject()
            .put("peer_bad", JSONObject().put("version", "not-a-version").put("pinned", true))
            .put("peer_empty", JSONObject().put("version", ""))
            .put("peer_good", JSONObject().put("version", version).put("pinned", true))
            .put("not_an_object", "garbage")
        assertTrue(storage.edit().putString(key, raw.toString()).commit())
        val restored = WorkspacePreferences(context, "wxid_owner").readPreferences()
        assertEquals(setOf("peer_good"), restored.keys)
        assertEquals(true, restored["peer_good"]?.pinned)
        // 整个值不是 JSON 时，全部退回空（不影响列表显示）。
        assertTrue(storage.edit().putString(key, "{broken json").commit())
        assertTrue(WorkspacePreferences(context, "wxid_owner").readPreferences().isEmpty())
    }

    @Test
    fun accountsStayIsolated() {
        val version = "f".repeat(64)
        val alice = WorkspacePreferences(context, "wxid_alice")
        val bob = WorkspacePreferences(context, "wxid_bob")
        alice.writeFilter(setOf(ConversationCategory.GROUP))
        alice.writePreferences(mapOf("peer_a" to ThreadPreferenceEntry(version = version, pinned = true)))
        flushWrites()

        // 同一进程里另一个账号什么也读不到；写也不会碰 alice 的键。
        bob.writeFilter(setOf(ConversationCategory.DIRECT))
        bob.writePreferences(mapOf("peer_b" to ThreadPreferenceEntry(version = version, muted = true)))
        flushWrites()

        assertEquals(setOf(ConversationCategory.GROUP), WorkspacePreferences(context, "wxid_alice").readFilter())
        assertEquals(setOf(ConversationCategory.DIRECT), WorkspacePreferences(context, "wxid_bob").readFilter())
        val alicePreferences = WorkspacePreferences(context, "wxid_alice").readPreferences()
        assertEquals(setOf("peer_a"), alicePreferences.keys)
        assertEquals(setOf("peer_b"), WorkspacePreferences(context, "wxid_bob").readPreferences().keys)
        // 两个账号各写了两个键（filter + preferences），互不覆盖。
        assertEquals(4, storage.all.keys.count { it.startsWith("workspace_") })
    }
}
