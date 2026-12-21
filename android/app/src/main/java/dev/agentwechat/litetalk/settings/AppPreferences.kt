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
import dev.agentwechat.litetalk.i18n.AppLanguage
import dev.agentwechat.litetalk.i18n.AppLocale
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.i18n.tr

/** 标题在读取时按当前语言解析（枚举常量只初始化一次，不能缓存译文）。 */
internal enum class AppAppearance(val value: String, private val label: String) {
    SYSTEM("system", "跟随系统"), LIGHT("light", "浅色"), DARK("dark", "深色");

    val title: String get() = tr(label)
}

internal enum class AppTextSize(val value: String, private val label: String, val multiplier: Float) {
    SYSTEM("system", "跟随系统", 1f), COMPACT("compact", "紧凑", 0.9f), LARGE("large", "大字", 1.15f);

    val title: String get() = tr(label)
}

internal data class PreferenceSnapshot(
    val appearance: AppAppearance,
    val textSize: AppTextSize,
    val language: AppLanguage,
)

/** Non-secret display preferences. Never writes account routes or credential storage. */
internal class AppPreferences(context: Context) {
    private val storage = context.applicationContext.getSharedPreferences("app_preferences_v1", Context.MODE_PRIVATE)

    fun snapshot() = PreferenceSnapshot(
        AppAppearance.entries.firstOrNull { it.value == stringValue("appearance") } ?: AppAppearance.SYSTEM,
        AppTextSize.entries.firstOrNull { it.value == stringValue("text_size") } ?: AppTextSize.SYSTEM,
        language(),
    )

    fun setAppearance(value: AppAppearance) { storage.edit().putString("appearance", value.value).apply() }
    fun setTextSize(value: AppTextSize) { storage.edit().putString("text_size", value.value).apply() }
    fun language(): AppLanguage = AppLanguage.of(stringValue("language"))
    /** 写入偏好并立即切到该语言；之后每次进程启动都按这里的选择显示。 */
    fun setLanguage(value: AppLanguage) {
        storage.edit().putString("language", value.value).apply()
        AppLocale.select(value)
    }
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

    /** "离开后继续接收消息"：按账号保存，默认关闭。 */
    fun backgroundReceive(account: String): Boolean =
        validAccount(account) && storage.getBoolean("background_receive.$account", false)

    fun setBackgroundReceive(account: String, enabled: Boolean) {
        if (!validAccount(account)) return
        storage.edit().putBoolean("background_receive.$account", enabled).apply()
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
