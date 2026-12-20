package dev.agentwechat.litetalk

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agentwechat.litetalk.settings.AppAppearance
import dev.agentwechat.litetalk.settings.AppPreferences
import dev.agentwechat.litetalk.settings.AppTextSize
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Redirects even applicationContext access to a unique test preferences file. */
@RunWith(AndroidJUnit4::class)
class AppPreferencesTest {
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private val isolatedName = "app-preferences-test-${UUID.randomUUID()}"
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
        check(isolatedName.startsWith("app-preferences-test-"))
        check(isolatedName != "app_preferences_v1")
        // Only this test's random file is removed; never clear application preferences.
        base.deleteSharedPreferences(isolatedName)
    }

    @Test
    fun emptyPreferencesUseSystemDefaults() {
        val preferences = AppPreferences(context)
        assertEquals(AppAppearance.SYSTEM, preferences.snapshot().appearance)
        assertEquals(AppTextSize.SYSTEM, preferences.snapshot().textSize)
        assertEquals("", preferences.alias("alice"))
        assertTrue(storage.all.isEmpty())
    }

    @Test
    fun everyAppearanceAndTextSizeSurvivesNewPreferenceInstance() {
        val preferences = AppPreferences(context)
        for (appearance in AppAppearance.entries) {
            for (textSize in AppTextSize.entries) {
                preferences.setAppearance(appearance)
                preferences.setTextSize(textSize)
                flushWrites()
                val reopened = AppPreferences(context)
                assertEquals(appearance, reopened.snapshot().appearance)
                assertEquals(textSize, reopened.snapshot().textSize)
                assertEquals(appearance.value, storage.getString("appearance", null))
                assertEquals(textSize.value, storage.getString("text_size", null))
            }
        }
    }

    @Test
    fun aliasesTrimPersistLimitLengthAndStayAccountScoped() {
        val preferences = AppPreferences(context)
        preferences.setAlias("alice", " \n Alice 的备注 \t ")
        preferences.setAlias("bob", "Bob 的备注")
        preferences.setAlias("Alice", "大小写独立账号")
        flushWrites()

        val reopened = AppPreferences(context)
        assertEquals("Alice 的备注", reopened.alias("alice"))
        assertEquals("Bob 的备注", reopened.alias("bob"))
        assertEquals("大小写独立账号", reopened.alias("Alice"))
        assertEquals("", reopened.alias("unknown"))

        reopened.setAlias("alice", " \t${"备".repeat(45)}\n ")
        flushWrites()
        assertEquals("备".repeat(40), AppPreferences(context).alias("alice"))
        assertEquals("Bob 的备注", AppPreferences(context).alias("bob"))

        reopened.setAlias("alice", " \t\n ")
        flushWrites()
        assertEquals("", AppPreferences(context).alias("alice"))
        assertFalse(storage.contains("alias.alice"))
        assertEquals("Bob 的备注", AppPreferences(context).alias("bob"))
        assertEquals("大小写独立账号", AppPreferences(context).alias("Alice"))
    }

    @Test
    fun unknownPreferenceStringsFallBackIndependentlyWithoutRewritingStorage() {
        val preferences = AppPreferences(context)
        preferences.setAppearance(AppAppearance.DARK)
        assertTrue(storage.edit().putString("text_size", "future-size").commit())
        assertEquals(AppAppearance.DARK, AppPreferences(context).snapshot().appearance)
        assertEquals(AppTextSize.SYSTEM, AppPreferences(context).snapshot().textSize)

        preferences.setTextSize(AppTextSize.LARGE)
        assertTrue(storage.edit().putString("appearance", "future-theme").commit())
        assertEquals(AppAppearance.SYSTEM, AppPreferences(context).snapshot().appearance)
        assertEquals(AppTextSize.LARGE, AppPreferences(context).snapshot().textSize)
        assertEquals("future-theme", storage.getString("appearance", null))

        assertTrue(storage.edit().putString("appearance", "").putString("text_size", "").commit())
        assertEquals(AppAppearance.SYSTEM, AppPreferences(context).snapshot().appearance)
        assertEquals(AppTextSize.SYSTEM, AppPreferences(context).snapshot().textSize)
    }

    @Test
    fun wrongPreferenceTypesFallBackAndPreserveOriginalEntries() {
        assertTrue(storage.edit()
            .putInt("appearance", 42)
            .putBoolean("text_size", true)
            .putInt("alias.alice", 7)
            .putBoolean("alias.bob", false)
            .putString("alias.carol", "Carol")
            .commit())
        val preferences = AppPreferences(context)
        assertEquals(AppAppearance.SYSTEM, preferences.snapshot().appearance)
        assertEquals(AppTextSize.SYSTEM, preferences.snapshot().textSize)
        assertEquals("", preferences.alias("alice"))
        assertEquals("", preferences.alias("bob"))
        assertEquals("Carol", preferences.alias("carol"))
        assertEquals(42, storage.getInt("appearance", 0))
        assertTrue(storage.getBoolean("text_size", false))
        assertEquals(7, storage.getInt("alias.alice", 0))
        assertFalse(storage.getBoolean("alias.bob", true))

        assertTrue(storage.edit().putBoolean("appearance", false).putInt("text_size", 99).commit())
        assertEquals(AppAppearance.SYSTEM, AppPreferences(context).snapshot().appearance)
        assertEquals(AppTextSize.SYSTEM, AppPreferences(context).snapshot().textSize)
        assertFalse(storage.getBoolean("appearance", true))
        assertEquals(99, storage.getInt("text_size", 0))
    }

    private fun flushWrites() {
        // commit waits for earlier apply writes to this same isolated file to finish.
        assertTrue(storage.edit().putBoolean("test.flush", true).commit())
    }
}
