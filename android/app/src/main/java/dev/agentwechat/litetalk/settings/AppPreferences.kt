package dev.agentwechat.litetalk.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.agentwechat.litetalk.pyui.PyTheme

internal enum class AppAppearance(val value: String, val title: String) {
    SYSTEM("system", "跟随系统"), LIGHT("light", "浅色"), DARK("dark", "深色");
}

internal enum class AppTextSize(val value: String, val title: String, val multiplier: Float) {
    SYSTEM("system", "跟随系统", 1f), COMPACT("compact", "紧凑", 0.9f), LARGE("large", "大字", 1.15f);
}

internal enum class AppLanguage(val value: String, val title: String) {
    SYSTEM("system", "跟随系统"), ZH_HANS("zh-Hans", "简体中文"), EN("en", "English");
}

internal data class PreferenceSnapshot(
    val appearance: AppAppearance,
    val textSize: AppTextSize,
)

/** Non-secret display preferences. Never writes account routes or credential storage. */
internal class AppPreferences(context: Context) {
    private val storage = context.applicationContext.getSharedPreferences("app_preferences_v1", Context.MODE_PRIVATE)

    fun snapshot() = PreferenceSnapshot(
        AppAppearance.entries.firstOrNull { it.value == stringValue("appearance") } ?: AppAppearance.SYSTEM,
        AppTextSize.entries.firstOrNull { it.value == stringValue("text_size") } ?: AppTextSize.SYSTEM,
    )

    fun setAppearance(value: AppAppearance) { storage.edit().putString("appearance", value.value).apply() }
    fun setTextSize(value: AppTextSize) { storage.edit().putString("text_size", value.value).apply() }
    fun alias(account: String): String = stringValue("alias.$account").orEmpty()

    // Older or malformed entries must not crash a screen; retain their original values.
    private fun stringValue(key: String): String? = try {
        storage.getString(key, null)
    } catch (_: ClassCastException) {
        null
    }

    fun setAlias(account: String, value: String) {
        val alias = value.trim().take(40)
        storage.edit().apply {
            if (alias.isEmpty()) remove("alias.$account") else putString("alias.$account", alias)
        }.apply()
    }

    /**
     * 账号级自动下载阈值（字节）。0 = 关闭，上限 [AUTO_DOWNLOAD_MAX_BYTES]。
     *
     * 与网页端的账号设置 `autoDownloadMaxBytes` 同语义，但这一轮只存在本机：
     * 云端同步需要协议侧新增能力（见报告）。
     */
    fun autoDownloadMaxBytes(account: String): Long {
        if (!validAccount(account)) return 0L
        return AutoDownloadPolicy.clamp(longValue("auto_download_max_bytes.$account") ?: 0L)
    }

    /** 写入前统一 clamp（负数 / 超出 512MB 的调用方输入不会污染存储）。 */
    fun setAutoDownloadMaxBytes(account: String, bytes: Long) {
        if (!validAccount(account)) return
        storage.edit().putLong("auto_download_max_bytes.$account", AutoDownloadPolicy.clamp(bytes)).apply()
    }

    // 账号来自 RouteStore 的 [A-Za-z0-9_.-]{1,128}；越界输入不写、只读默认值。
    private fun validAccount(account: String): Boolean =
        account.isNotEmpty() && account.length <= 128 && account.none { it == '\n' || it == '\u0000' }

    // 旧版本或手改的类型错误不能崩设置页：只当作「未设置」。
    private fun longValue(key: String): Long? = try {
        if (storage.contains(key)) storage.getLong(key, 0L) else null
    } catch (_: ClassCastException) {
        null
    }

    fun notificationsEnabled(): Boolean = boolValue("notifications_enabled", true)
    fun setNotificationsEnabled(value: Boolean) { storage.edit().putBoolean("notifications_enabled", value).apply() }

    fun notificationsHidePreview(): Boolean = boolValue("notifications_hide_preview", false)
    fun setNotificationsHidePreview(value: Boolean) { storage.edit().putBoolean("notifications_hide_preview", value).apply() }

    fun backgroundSyncEnabled(): Boolean = boolValue("background_sync_enabled", false)
    fun setBackgroundSyncEnabled(value: Boolean) { storage.edit().putBoolean("background_sync_enabled", value).apply() }

    fun appSwitcherPrivacy(): Boolean = boolValue("app_switcher_privacy", false)
    fun setAppSwitcherPrivacy(value: Boolean) { storage.edit().putBoolean("app_switcher_privacy", value).apply() }

    fun appLanguage(): AppLanguage =
        AppLanguage.entries.firstOrNull { it.value == stringValue("app_language") } ?: AppLanguage.SYSTEM
    fun setAppLanguage(value: AppLanguage) { storage.edit().putString("app_language", value.value).apply() }

    private fun boolValue(key: String, default: Boolean): Boolean = try {
        if (storage.contains(key)) storage.getBoolean(key, default) else default
    } catch (_: ClassCastException) {
        default
    }

    fun observe(listener: SharedPreferences.OnSharedPreferenceChangeListener) = storage.registerOnSharedPreferenceChangeListener(listener)
    fun stopObserving(listener: SharedPreferences.OnSharedPreferenceChangeListener) = storage.unregisterOnSharedPreferenceChangeListener(listener)
}

@Composable
internal fun rememberAppPreferences(): AppPreferences {
    val context = LocalContext.current.applicationContext
    return remember(context) { AppPreferences(context) }
}

@Composable
internal fun AppPreferences.observeAsState(): PreferenceSnapshot {
    var value by remember(this) { mutableStateOf(snapshot()) }
    DisposableEffect(this) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> value = snapshot() }
        observe(listener)
        value = snapshot()
        onDispose { stopObserving(listener) }
    }
    return value
}

/**
 * Wrap the entire activity content, including its Scaffold, so every destination updates.
 *
 * Chat/web pages use the iOS-style design system in [PyTheme]; this wrapper stays as the
 * app-level entry point and delegates to it (same appearance / font-scale behaviour).
 */
@Composable
internal fun AppPreferencesTheme(
    preferences: AppPreferences = rememberAppPreferences(),
    content: @Composable () -> Unit,
) {
    PyTheme(preferences = preferences, content = content)
}
