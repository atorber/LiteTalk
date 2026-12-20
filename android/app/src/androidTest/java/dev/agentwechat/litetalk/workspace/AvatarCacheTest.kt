package dev.agentwechat.litetalk.workspace

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
class AvatarCacheTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "avatar-cache-test-${System.nanoTime()}")

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    private fun makeJpeg(width: Int = 32, height: Int = 32, color: Int = Color.BLUE): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
        bmp.recycle()
        return out.toByteArray()
    }

    @Test
    fun targetValidationMirrorsRustRules() {
        val own = "wxid_self"
        assertFalse(isAvatarTargetValid("wxid_self", null, own))
        assertFalse(isAvatarTargetValid("WXID_SELF", null, own))
        assertFalse(isAvatarTargetValid("filehelper", null, own))
        assertFalse(isAvatarTargetValid("weixin", null, own))
        assertFalse(isAvatarTargetValid("", null, own))
        assertFalse(isAvatarTargetValid("peer/bad", null, own))
        assertFalse(isAvatarTargetValid("peer:bad", null, own))
        assertFalse(isAvatarTargetValid("peer bad", null, own))

        // 群聊头像仅允许 room == null。
        assertTrue(isAvatarTargetValid("123456@chatroom", null, own))
        assertFalse(isAvatarTargetValid("123456@chatroom", "123456@chatroom", own))
        assertFalse(isAvatarTargetValid("123456@chatroom", "other@chatroom", own))

        // 普通联系人、公众号与企业微信联系人。
        assertTrue(isAvatarTargetValid("wxid_alice", null, own))
        assertTrue(isAvatarTargetValid("gh_abc123", null, own))
        assertFalse(isAvatarTargetValid("gh_abc123", "123456@chatroom", own))
        assertTrue(isAvatarTargetValid("corp_user@openim", null, own))
        assertTrue(isAvatarTargetValid("corp_user@openim", "123456@chatroom", own))
        assertTrue(isAvatarTargetValid("wxid_member", "123456@chatroom", own))
        assertFalse(isAvatarTargetValid("wxid_member", "not-a-room", own))
    }

    @Test
    fun diskCacheIsolatesAccountsAndSkipsRoomScopedEntries() {
        var now = 1_000_000L
        val cacheA = AvatarDiskCache(root, "wxid_a", maxEntries = 3, clock = { now })
        val cacheB = AvatarDiskCache(root, "wxid_b", maxEntries = 3, clock = { now })
        assertNotEquals(cacheA.directory, cacheB.directory)

        val jpg = makeJpeg()
        cacheA.write("wxid_alice", jpg, room = null)
        assertNotNull(cacheA.read("wxid_alice", room = null))
        assertNull(cacheB.read("wxid_alice", room = null))

        // 群成员作用域绝不落盘。
        cacheA.write("wxid_bob", jpg, room = "room@chatroom")
        assertNull(cacheA.read("wxid_bob", room = "room@chatroom"))
        assertNull(cacheA.read("wxid_bob", room = null))

        // 超过 maxEntries 时淘汰最旧文件。
        now += 1_000L
        cacheA.write("wxid_p1", jpg)
        now += 1_000L
        cacheA.write("wxid_p2", jpg)
        now += 1_000L
        cacheA.write("wxid_p3", jpg)
        val remaining = cacheA.directory.listFiles { f -> f.isFile && f.name.endsWith(".jpg") }?.size ?: 0
        assertEquals(3, remaining)
        assertNull(cacheA.read("wxid_alice"))
        assertNotNull(cacheA.read("wxid_p3"))
    }

    @Test
    fun loaderCachesValidAvatarAndAppliesCooldownForUnavailableAndOversized() = runBlocking {
        var now = 10_000_000L
        var calls = 0
        val valid = makeJpeg(48, 48, Color.GREEN)
        val oversized = makeJpeg(300, 300, Color.RED)
        val responses = mutableMapOf<String, AvatarWireOutcome>(
            "wxid_ok" to AvatarWireOutcome.Pixels(valid),
            "wxid_big" to AvatarWireOutcome.Pixels(oversized),
            "wxid_missing" to AvatarWireOutcome.Unavailable,
        )
        val loader = AccountAvatarLoader(
            cacheRoot = root,
            account = "wxid_me",
            fetcher = { peer, _ ->
                calls++
                responses[peer] ?: AvatarWireOutcome.Unavailable
            },
            clock = { now },
            debounceMillis = 0L,
        )

        val first = loader.load("wxid_ok")
        assertNotNull(first)
        assertEquals(1, calls)
        assertNotNull(loader.peek("wxid_ok"))
        // 群成员视角可直接复用已缓存的联系人头像。
        assertNotNull(loader.peek("wxid_ok", "room@chatroom"))
        assertNotNull(loader.load("wxid_ok", "room@chatroom"))
        assertEquals(1, calls)

        // 超过 256px 必须被拒绝并进入负缓存冷却。
        assertNull(loader.load("wxid_big"))
        assertEquals(2, calls)
        assertNull(loader.load("wxid_big"))
        assertEquals(2, calls)

        // Unavailable 进入 15 分钟冷却；forceRefresh 跳过冷却。
        assertNull(loader.load("wxid_missing"))
        assertEquals(3, calls)
        assertNull(loader.load("wxid_missing"))
        assertEquals(3, calls)

        responses["wxid_missing"] = AvatarWireOutcome.Pixels(valid)
        assertNotNull(loader.load("wxid_missing", forceRefresh = true))
        assertEquals(4, calls)
    }
}
