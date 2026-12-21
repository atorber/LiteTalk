package dev.agentwechat.litetalk.settings

import dev.agentwechat.litetalk.i18n.tr

/**
 * 账号级自动下载阈值（纯 Kotlin，无 Compose / Android 依赖）。
 *
 * 网页端把阈值存在账号设置里（`autoDownloadMaxBytes`，0–512MB，0 = 关闭）。
 * 安卓这一轮把同一语义落在 [AppPreferences] 的本地账号作用域键上，
 * 因此先在这里定义边界与判定，宿主（`InboxController`，不归本轮改）与
 * 设置页共用同一份规则。
 */
internal const val AUTO_DOWNLOAD_MB = 1024L * 1024L

/** 上限 512MB（与网页端 `max="512"` 一致）。 */
internal const val AUTO_DOWNLOAD_MAX_BYTES = 512L * AUTO_DOWNLOAD_MB

/** 设置页给的档位；`UNLIMITED` 即 512MB 上限，不是真正无限制。 */
internal enum class AutoDownloadLimit(val bytes: Long, private val rawTitle: String) {
    OFF(0L, "关闭"),
    ONE_MB(1L * AUTO_DOWNLOAD_MB, "1MB"),
    FIVE_MB(5L * AUTO_DOWNLOAD_MB, "5MB"),
    TWENTY_MB(20L * AUTO_DOWNLOAD_MB, "20MB"),
    HUNDRED_MB(100L * AUTO_DOWNLOAD_MB, "100MB"),
    UNLIMITED(AUTO_DOWNLOAD_MAX_BYTES, "不限");

    val title: String get() = tr(rawTitle)

    val enabled: Boolean get() = bytes > 0L

    companion object {
        /**
         * 把任意持久化值映射回档位：精确命中优先，否则取不超过它、最大的档位；
         * 负值 / 0 一律 OFF。这样被 clamp 过的历史值在 UI 上也有确定表示。
         */
        fun fromBytes(bytes: Long): AutoDownloadLimit {
            val clamped = AutoDownloadPolicy.clamp(bytes)
            entries.firstOrNull { it.bytes == clamped }?.let { return it }
            return entries.filter { it.bytes <= clamped }.maxByOrNull { it.bytes } ?: OFF
        }
    }
}

internal object AutoDownloadPolicy {
    /** 把任意输入收拢到 0..512MB；负数与 0 都表示关闭。 */
    fun clamp(bytes: Long): Long = when {
        bytes <= 0L -> 0L
        bytes > AUTO_DOWNLOAD_MAX_BYTES -> AUTO_DOWNLOAD_MAX_BYTES
        else -> bytes
    }

    fun isEnabled(maxBytes: Long): Boolean = clamp(maxBytes) > 0L

    /**
     * 打开会话时是否自动预取这条媒体。
     *
     * @param byteCount 该媒体已知的字节数；未知（null）时**不**自动下载，
     *   因为没有大小就无法保证不超过阈值。
     * @param maxBytes 账号级阈值（0 = 关闭）；越界值按 [clamp] 收拢。
     * @param onWifi 当前是否在计费网络之外（Wi-Fi / 以太网）。
     * @param wifiOnly 仅在 Wi-Fi 下自动下载（默认 false；设置页这一轮不暴露该开关，
     *   留给后续「仅 Wi-Fi」选项，宿主可先传 false）。
     * @return 等于阈值时**允许**（≤ 阈值即预取）。
     */
    fun shouldAutoDownload(
        byteCount: Long?,
        maxBytes: Long,
        onWifi: Boolean = true,
        wifiOnly: Boolean = false,
    ): Boolean {
        val threshold = clamp(maxBytes)
        if (threshold <= 0L) return false
        if (byteCount == null || byteCount <= 0L) return false
        if (byteCount > threshold) return false
        if (wifiOnly && !onWifi) return false
        return true
    }
}
