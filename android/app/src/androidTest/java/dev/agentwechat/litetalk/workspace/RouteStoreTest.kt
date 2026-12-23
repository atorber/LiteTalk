package dev.agentwechat.litetalk.workspace

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 已保存账号绑定读取的真机单测。LoginController 写入的 SharedPreferences 键值形状
 * （account.<小写账号> → {version, accepted, account, pairedProfile=route JSON 的 base64}）
 * 只有在应用 Context 下才能读回；这里用目标包 Context，但把文件名加上 `test_` 前缀，
 * 绝不读写应用真实的 discovered_routes。
 */
@RunWith(AndroidJUnit4::class)
class RouteStoreTest {
    private val context: Context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            super.getSharedPreferences(TEST_PREFIX + name, mode)
    }
    private val preferences get() = context.getSharedPreferences("discovered_routes", Context.MODE_PRIVATE)

    @Before
    fun clearTestStore() {
        preferences.edit().clear().commit()
    }

    @After
    fun wipe() {
        preferences.edit().clear().commit()
        context.deleteSharedPreferences(TEST_PREFIX + "discovered_routes")
    }

    private fun route(account: String, pad: Int = 0): String {
        val json = JSONObject().put("account", account).put("host", "10.0.0.1")
        if (pad > 0) json.put("pad", "x".repeat(pad))
        return json.toString()
    }

    private fun binding(
        account: String,
        accepted: Boolean = true,
        version: Int = 1,
        profile: String = route(account),
    ): String = JSONObject()
        .put("version", version)
        .put("accepted", accepted)
        .put("account", account)
        .put("pairedProfile", Base64.encodeToString(profile.toByteArray(Charsets.UTF_8), Base64.DEFAULT))
        .toString()

    private fun put(key: String, value: String) {
        assertTrue(key, preferences.edit().putString(key, value).commit())
    }

    private fun padded(account: String, size: Int): String {
        val prefix = "{\"account\":\"" + account + "\",\"pad\":\""
        val suffix = "\"}"
        return prefix + "x".repeat(size - prefix.length - suffix.length) + suffix
    }

    @Test
    fun acceptedReadsBindingsSortedByLowercaseAccount() {
        put("account.wxid_bob", binding("wxid_bob"))
        put("account.wxid_alice", binding("wxid_alice"))
        put("account.wxid_me", binding("wxid_me", accepted = false))
        put("uuid", "irrelevant")

        val saved = RouteStore.accepted(context)
        assertEquals(listOf("wxid_alice", "wxid_bob"), saved.map { it.account })
        assertEquals(route("wxid_alice"), String(saved.first().profile, Charsets.UTF_8))
        assertArrayEquals(saved.first().profile, saved.first().vault)
    }

    @Test
    fun keysMustEqualTheLowercaseAccountAndSortingIgnoresCase() {
        put("account.WXID_Alice", binding("wxid_Alice"))
        put("account.wxid_alice", binding("wxid_Alice"))
        put("account.wxid_bob", binding("wxid_Bob"))

        val saved = RouteStore.accepted(context)
        assertEquals(listOf("wxid_Alice", "wxid_Bob"), saved.map { it.account })
        assertEquals(route("wxid_Alice"), String(saved.first().profile, Charsets.UTF_8))
    }

    @Test
    fun rejectsEveryBindingThatIsNotCanonical() {
        put("account.wxid_ok", binding("wxid_ok"))
        put("account.wxid_version", binding("wxid_version", version = 2))
        put("account.wxid_pending", binding("wxid_pending", accepted = false))
        put(
            "account.wxid_missing",
            JSONObject()
                .put("version", 1)
                .put("account", "wxid_missing")
                .put("pairedProfile", Base64.encodeToString(route("wxid_missing").toByteArray(Charsets.UTF_8), Base64.DEFAULT))
                .toString(),
        )
        put("account.wxid space", binding("wxid space"))
        put("account." + "x".repeat(129), binding("x".repeat(129)))
        put("account.wxid_other", binding("wxid_mismatch"))
        put("account.wxid_empty", binding("wxid_empty", profile = ""))
        put("account.wxid_blank", binding("wxid_blank", profile = "   "))
        put("account.wxid_foreign", binding("wxid_foreign", profile = route("wxid_someone_else")))
        put("account.wxid_garbage", binding("wxid_garbage", profile = "not json"))
        put("account.wxid_broken", "{")
        put("account.wxid_noprofile", JSONObject().put("version", 1).put("accepted", true).put("account", "wxid_noprofile").toString())
        put("account.wxid_encoded", binding("wxid_encoded", profile = "x".repeat(24_577)))
        assertTrue(preferences.edit().putInt("account.wxid_int", 1).commit())

        assertEquals(listOf("wxid_ok"), RouteStore.accepted(context).map { it.account })
    }

    @Test
    fun profileSizeLimitIsExact() {
        put("account.wxid_16k", binding("wxid_16k", profile = padded("wxid_16k", 16 * 1024)))
        put("account.wxid_16k1", binding("wxid_16k1", profile = padded("wxid_16k1", 16 * 1024 + 1)))

        val saved = RouteStore.accepted(context)
        assertEquals(listOf("wxid_16k"), saved.map { it.account })
        assertEquals(16 * 1024, saved.single().profile.size)
    }

    @Test
    fun noBindingsMeansNoAccounts() {
        assertTrue(RouteStore.accepted(context).isEmpty())
        put("uuid", "only-unrelated")
        put("account.", binding("wxid_unkeyed"))
        assertTrue(RouteStore.accepted(context).isEmpty())
    }

    private companion object {
        const val TEST_PREFIX = "test_"
    }
}
