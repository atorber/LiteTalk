package dev.agentwechat.litetalk.settings

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** 新的账号级自动下载键：默认关闭、按账号隔离、持久化与越界 clamp。 */
@RunWith(AndroidJUnit4::class)
class AppPreferencesAutoDownloadTest {
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private val isolatedName = "app-preferences-autodl-test-${UUID.randomUUID()}"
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
        check(isolatedName.startsWith("app-preferences-autodl-test-"))
        check(isolatedName != "app_preferences_v1")
        base.deleteSharedPreferences(isolatedName)
    }

    private fun flushWrites() {
        check(storage.edit().putBoolean("test.flush", true).commit())
    }

    @Test
    fun defaultIsOffAndReadingWritesNothing() {
        val preferences = AppPreferences(context)
        assertEquals(0L, preferences.autoDownloadMaxBytes("alice"))
        assertTrue(storage.all.isEmpty())
    }

    @Test
    fun valuePersistsAcrossInstancesAndIsAccountScoped() {
        val preferences = AppPreferences(context)
        preferences.setAutoDownloadMaxBytes("alice", 5L * AUTO_DOWNLOAD_MB)
        preferences.setAutoDownloadMaxBytes("bob", AUTO_DOWNLOAD_MAX_BYTES)
        flushWrites()

        val reopened = AppPreferences(context)
        assertEquals(5L * AUTO_DOWNLOAD_MB, reopened.autoDownloadMaxBytes("alice"))
        assertEquals(AUTO_DOWNLOAD_MAX_BYTES, reopened.autoDownloadMaxBytes("bob"))
        assertEquals(0L, reopened.autoDownloadMaxBytes("Alice"))
        assertEquals(0L, reopened.autoDownloadMaxBytes("unknown"))
        assertEquals(5L * AUTO_DOWNLOAD_MB, storage.getLong("auto_download_max_bytes.alice", -1L))

        reopened.setAutoDownloadMaxBytes("alice", 0L)
        flushWrites()
        assertEquals(0L, AppPreferences(context).autoDownloadMaxBytes("alice"))
        assertEquals(AUTO_DOWNLOAD_MAX_BYTES, AppPreferences(context).autoDownloadMaxBytes("bob"))
    }

    @Test
    fun outOfRangeValuesAreClampedOnWriteAndOnRead() {
        val preferences = AppPreferences(context)
        preferences.setAutoDownloadMaxBytes("alice", -5L)
        preferences.setAutoDownloadMaxBytes("bob", AUTO_DOWNLOAD_MAX_BYTES + 999L)
        preferences.setAutoDownloadMaxBytes("carol", Long.MAX_VALUE)
        flushWrites()

        assertEquals(0L, preferences.autoDownloadMaxBytes("alice"))
        assertEquals(AUTO_DOWNLOAD_MAX_BYTES, preferences.autoDownloadMaxBytes("bob"))
        assertEquals(AUTO_DOWNLOAD_MAX_BYTES, preferences.autoDownloadMaxBytes("carol"))
        assertEquals(0L, storage.getLong("auto_download_max_bytes.alice", -1L))
        assertEquals(AUTO_DOWNLOAD_MAX_BYTES, storage.getLong("auto_download_max_bytes.bob", -1L))

        // 手改 / 旧版本写下的越界值在读取时也被收拢，但原值不丢。
        assertTrue(storage.edit()
            .putLong("auto_download_max_bytes.hand", AUTO_DOWNLOAD_MAX_BYTES * 4)
            .putLong("auto_download_max_bytes.negative", -1L)
            .commit())
        assertEquals(AUTO_DOWNLOAD_MAX_BYTES, AppPreferences(context).autoDownloadMaxBytes("hand"))
        assertEquals(0L, AppPreferences(context).autoDownloadMaxBytes("negative"))
        assertEquals(AUTO_DOWNLOAD_MAX_BYTES * 4, storage.getLong("auto_download_max_bytes.hand", -1L))
    }

    @Test
    fun wrongTypeFallsBackToOffWithoutRewriting() {
        assertTrue(storage.edit()
            .putString("auto_download_max_bytes.alice", "5MB")
            .putBoolean("auto_download_max_bytes.bob", true)
            .commit())
        val preferences = AppPreferences(context)
        assertEquals(0L, preferences.autoDownloadMaxBytes("alice"))
        assertEquals(0L, preferences.autoDownloadMaxBytes("bob"))
        assertEquals("5MB", storage.getString("auto_download_max_bytes.alice", null))
        assertEquals(true, storage.getBoolean("auto_download_max_bytes.bob", false))
    }

    @Test
    fun invalidAccountKeysAreIgnored() {
        val preferences = AppPreferences(context)
        preferences.setAutoDownloadMaxBytes("", 1024L)
        preferences.setAutoDownloadMaxBytes("bad\nkey", 1024L)
        flushWrites()
        assertEquals(0L, preferences.autoDownloadMaxBytes(""))
        assertEquals(0L, preferences.autoDownloadMaxBytes("bad\nkey"))
        assertFalse(storage.contains("auto_download_max_bytes."))
    }

    @Test
    fun preExistingPreferencesAreUntouched() {
        val preferences = AppPreferences(context)
        preferences.setAppearance(AppAppearance.DARK)
        preferences.setAlias("alice", "Alice")
        preferences.setAutoDownloadMaxBytes("alice", AUTO_DOWNLOAD_LIMIT_PRESENT)
        flushWrites()
        val reopened = AppPreferences(context)
        assertEquals(AppAppearance.DARK, reopened.snapshot().appearance)
        assertEquals("Alice", reopened.alias("alice"))
        assertEquals(AUTO_DOWNLOAD_LIMIT_PRESENT, reopened.autoDownloadMaxBytes("alice"))
    }

    private companion object {
        const val AUTO_DOWNLOAD_LIMIT_PRESENT = 20L * AUTO_DOWNLOAD_MB
    }
}