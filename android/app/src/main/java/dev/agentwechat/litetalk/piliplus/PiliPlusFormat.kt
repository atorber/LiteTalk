package dev.agentwechat.litetalk.piliplus

/**
 * 数值与文本格式化工具，对应 iOS `PiliFormat`。
 *
 * 需要面向用户文案的部分（数量单位「万 / 亿」、相对时间）只返回结构化结果，
 * 由界面层用 `tr(...)` 组装，本文件保持纯 JVM 可测。
 */

/**
 * 计数格式化结果。
 *
 * @property number 归一化后的数值：万 / 亿档位为保留一位小数的商，其余为原值向下取整。
 * @property unit 档位：原值、万、亿。
 */
internal data class PiliCountParts(val number: Double, val unit: PiliCountUnit)

/** 计数单位档位。 */
internal enum class PiliCountUnit { Plain, Wan, Yi }

internal object PiliFormat {

    /** 与 iOS `PiliFormat.count` 一致的分档规则（阈值 1 亿 / 1 万）。 */
    fun countParts(value: Long): PiliCountParts {
        if (value >= 100_000_000L) {
            return PiliCountParts(value / 100_000_000.0, PiliCountUnit.Yi)
        }
        if (value >= 10_000L) {
            return PiliCountParts(value / 10_000.0, PiliCountUnit.Wan)
        }
        return PiliCountParts(maxOf(0L, value).toDouble(), PiliCountUnit.Plain)
    }

    /** Int 重载，供调用方免于显式转型。 */
    fun countParts(value: Int): PiliCountParts = countParts(value.toLong())

    /** 与 iOS `PiliFormat.duration` 一致：h:mm:ss 或 mm:ss。 */
    fun duration(seconds: Int): String {
        val clamped = maxOf(0, seconds)
        val h = clamped / 3600
        val m = (clamped % 3600) / 60
        val s = clamped % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    /**
     * 相对时间分档结果（不含文案），由界面层用 `tr` 渲染。
     *
     * @property kind 分档：刚刚 / N 分钟前 / N 小时前 / N 天前 / 具体日期。
     * @property count 分钟 / 小时 / 天的数量（仅前几档有效）。
     * @property timestamp 原始时间戳（秒）。
     */
    sealed interface RelativeDateParts {
        val timestamp: Long

        /** 一分钟内。 */
        data class JustNow(override val timestamp: Long) : RelativeDateParts

        /** N 分钟前。 */
        data class MinutesAgo(override val timestamp: Long, val count: Int) : RelativeDateParts

        /** N 小时前。 */
        data class HoursAgo(override val timestamp: Long, val count: Int) : RelativeDateParts

        /** N 天前（一周内）。 */
        data class DaysAgo(override val timestamp: Long, val count: Int) : RelativeDateParts

        /** 超过一周：同一年用 M-d，跨年用 yyyy-M-d。 */
        data class Absolute(override val timestamp: Long, val text: String) : RelativeDateParts
    }

    /** 与 iOS `PiliFormat.relativeDate` 一致的分档规则；时间戳非正数时返回 null。 */
    fun relativeDateParts(timestamp: Long, nowSeconds: Long): RelativeDateParts? {
        if (timestamp <= 0) return null
        val diff = nowSeconds - timestamp
        if (diff < 0) return RelativeDateParts.Absolute(timestamp, formatAbsolute(timestamp, nowSeconds))
        if (diff < 60) return RelativeDateParts.JustNow(timestamp)
        if (diff < 3600) return RelativeDateParts.MinutesAgo(timestamp, (diff / 60).toInt())
        if (diff < 86400) return RelativeDateParts.HoursAgo(timestamp, (diff / 3600).toInt())
        if (diff < 86400L * 7L) return RelativeDateParts.DaysAgo(timestamp, (diff / 86400L).toInt())
        return RelativeDateParts.Absolute(timestamp, formatAbsolute(timestamp, nowSeconds))
    }

    /** 绝对日期：同年 M-d，跨年 yyyy-M-d（与 iOS zh_CN 格式一致）。 */
    private fun formatAbsolute(timestamp: Long, nowSeconds: Long): String {
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = timestamp * 1000L
        val now = java.util.Calendar.getInstance()
        now.timeInMillis = nowSeconds * 1000L
        val year = cal.get(java.util.Calendar.YEAR)
        val month = cal.get(java.util.Calendar.MONTH) + 1
        val day = cal.get(java.util.Calendar.DAY_OF_MONTH)
        return if (year == now.get(java.util.Calendar.YEAR)) {
            "$month-$day"
        } else {
            "$year-$month-$day"
        }
    }

    /** 与 iOS `PiliFormat.httpsURL` 一致：协议相对与 http 均归一为 https。 */
    fun httpsURL(raw: String): String {
        var value = raw.trim()
        if (value.startsWith("//")) {
            value = "https:$value"
        } else if (value.startsWith("http://")) {
            value = "https://" + value.removePrefix("http://")
        }
        return value
    }

    /** 与 iOS `PiliFormat.stripHTMLTags` 一致的顺序：先删标签，再解码五个实体。 */
    fun stripHTMLTags(raw: String): String {
        if (!raw.contains('<') && !raw.contains('&')) return raw
        var out = raw.replace(Regex("<[^>]+>"), "")
        out = out.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
        return out
    }

    /**
     * 与 iOS `parseDurationString` 一致：
     * `mm:ss` → m*60+s；`h:mm:ss` → h*3600+m*60+s；其余 0。
     */
    fun parseDurationString(raw: String): Int {
        val parts = raw.split(':')
        return when (parts.size) {
            2 -> (parts[0].toIntOrNull() ?: 0) * 60 + (parts[1].toIntOrNull() ?: 0)
            3 -> (parts[0].toIntOrNull() ?: 0) * 3600 + (parts[1].toIntOrNull() ?: 0) * 60 + (parts[2].toIntOrNull() ?: 0)
            else -> 0
        }
    }
}
