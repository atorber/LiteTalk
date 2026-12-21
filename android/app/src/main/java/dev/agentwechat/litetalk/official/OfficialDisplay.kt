package dev.agentwechat.litetalk.official

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 公众号中心的纯 JVM 显示规则（只算数值与日期，不含任何文案）。
 *
 * 文案一律留在 UI 层用 [dev.agentwechat.litetalk.i18n.tr] 拼，所以这里可以脱离 Android 框架
 * 做宿主单测；对齐 iOS 的 formatWeChatCount / formatPushDate / isLikelyBase64Blob。
 */
sealed interface OfficialCountLabel {
    /** 一万以下：直接显示原数字。 */
    data class Plain(val value: Long) : OfficialCountLabel

    /** 一万到十万之间：保留一位小数（尾数 .0 省略）后加「万」。 */
    data class Wan(val tenths: Int) : OfficialCountLabel

    /** 十万及以上：固定显示「10万+」。 */
    object TenWanPlus : OfficialCountLabel
}

/** 微信口径的阅读 / 点赞数缩写。 */
object OfficialCounts {
    const val TEN_THOUSAND = 10_000L
    const val HUNDRED_THOUSAND = 100_000L

    /** 负数按 0 处理。 */
    fun label(value: Long): OfficialCountLabel {
        val count = if (value < 0L) 0L else value
        return when {
            count >= HUNDRED_THOUSAND -> OfficialCountLabel.TenWanPlus
            count >= TEN_THOUSAND -> OfficialCountLabel.Wan(((count + 500L) / 1000L).toInt())
            else -> OfficialCountLabel.Plain(count)
        }
    }

    /** 把 [OfficialCountLabel.Wan] 的十分位还原成「1.2」/「2」这样的数字串。 */
    fun tenthsText(tenths: Int): String {
        val whole = tenths / 10
        val rest = tenths % 10
        return if (rest == 0) whole.toString() else "$whole.$rest"
    }
}

/** 一篇文章的阅读 / 点赞（两者都为 0 时整行不显示，对齐 iOS articleStatsText）。 */
data class OfficialArticleStats(
    val reads: OfficialCountLabel,
    val likes: OfficialCountLabel,
)

/** 文章统计行的取值规则。 */
object OfficialStats {
    fun of(readNum: Long, likeNum: Long): OfficialArticleStats? =
        if (readNum == 0L && likeNum == 0L) {
            null
        } else {
            OfficialArticleStats(reads = OfficialCounts.label(readNum), likes = OfficialCounts.label(likeNum))
        }
}

/** 推送时间的显示粒度（今天 / 昨天 / 星期 / 月日 / 年月日）。 */
sealed interface OfficialDateLabel {
    /** 没有可用时间。 */
    object None : OfficialDateLabel

    object Today : OfficialDateLabel

    object Yesterday : OfficialDateLabel

    /** 一周以内：星期名，如「星期三」。 */
    data class Weekday(val name: String) : OfficialDateLabel

    /** 同年更早：月与日。 */
    data class MonthDay(val month: Int, val day: Int) : OfficialDateLabel

    /** 跨年：年、月、日。 */
    data class FullDate(val year: Int, val month: Int, val day: Int) : OfficialDateLabel
}

/** 推送时间换算（createTime 是秒）。 */
object OfficialDates {
    /** 一周以内显示星期。 */
    const val RECENT_DAYS = 6

    private const val WEEKDAY_PATTERN = "EEE"
    private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L

    /**
     * @param seconds 文章 createTime（秒），非正数视为没有时间。
     * @param nowMillis 当前时刻，单测里注入固定值。
     * @param zone 判定「今天 / 昨天」用的时区。
     * @param locale 星期名用的语言。
     */
    fun label(
        seconds: Long,
        nowMillis: Long = System.currentTimeMillis(),
        zone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.getDefault(),
    ): OfficialDateLabel {
        if (seconds <= 0L) return OfficialDateLabel.None
        val millis = seconds * 1000L
        val target = calendar(millis, zone)
        val now = calendar(nowMillis, zone)
        val sameYear = target.get(Calendar.YEAR) == now.get(Calendar.YEAR)
        val targetDay = dayStart(target)
        val nowDay = dayStart(now)
        if (targetDay == nowDay) return OfficialDateLabel.Today
        if (targetDay == nowDay - MILLIS_PER_DAY) return OfficialDateLabel.Yesterday
        val dayDistance = (nowDay - targetDay) / MILLIS_PER_DAY
        if (dayDistance in 0..RECENT_DAYS.toLong()) {
            val weekday = SimpleDateFormat(WEEKDAY_PATTERN, locale).format(Date(millis))
            return OfficialDateLabel.Weekday(weekday)
        }
        val month = target.get(Calendar.MONTH) + 1
        val day = target.get(Calendar.DAY_OF_MONTH)
        if (sameYear) return OfficialDateLabel.MonthDay(month = month, day = day)
        return OfficialDateLabel.FullDate(year = target.get(Calendar.YEAR), month = month, day = day)
    }

    private fun calendar(millis: Long, zone: TimeZone): Calendar {
        val calendar = Calendar.getInstance(zone, Locale.ROOT)
        calendar.timeInMillis = millis
        return calendar
    }

    private fun dayStart(calendar: Calendar): Long {
        val year = calendar.get(Calendar.YEAR)
        val month = calendar.get(Calendar.MONTH)
        val day = calendar.get(Calendar.DAY_OF_MONTH)
        val start = Calendar.getInstance(calendar.timeZone, Locale.ROOT)
        start.clear()
        start.set(year, month, day)
        return start.timeInMillis
    }
}

/** 资料页标题 / 地区 / 签名 / 认证的取值与过滤规则。 */
object OfficialProfileDisplay {
    /** base64 blob 的最小长度（iOS 用 24）。 */
    const val BASE64_MIN_LENGTH = 24

    /** 展示名优先级：昵称非空用昵称，否则用调用方给的兜底标题。 */
    fun title(nickname: String?, fallback: String): String {
        val trimmed = nickname?.trim().orEmpty()
        return if (trimmed.isEmpty()) fallback else trimmed
    }

    /**
     * 地区：资料自带的 region 优先，否则由通讯录的省市拼起来（空格分隔）。
     */
    fun region(profileRegion: String?, province: String?, city: String?): String? {
        val direct = profileRegion?.trim().orEmpty()
        if (direct.isNotEmpty()) return direct
        val parts = listOfNotNull(province, city).map { it.trim() }.filter { it.isNotEmpty() }
        return if (parts.isEmpty()) null else parts.joinToString(" ")
    }

    /**
     * 疑似 base64 数据块：长度大于 [BASE64_MIN_LENGTH] 且全部落在 base64url 字符集里。
     * 这类签名是上游把二进制塞进文本字段，iOS 会直接丢掉，这里保持一致。
     */
    fun isLikelyBase64Blob(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.length < BASE64_MIN_LENGTH) return false
        return trimmed.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' || it == '-' || it == '_' }
    }

    /** 签名：资料自带优先，通讯录兜底；空串与 base64 blob 都丢弃。 */
    fun signature(raw: String?, alternate: String? = null): String? {
        for (candidate in listOf(raw, alternate)) {
            val trimmed = candidate?.trim().orEmpty()
            if (trimmed.isEmpty()) continue
            if (isLikelyBase64Blob(trimmed)) continue
            return trimmed
        }
        return null
    }

    /** 资料页标题栏的「服务号 / 公众号」判定：资料声明 serviceType 为 1 即服务号。 */
    fun isServiceAccount(serviceType: Int): Boolean = serviceType == OfficialProfile.SERVICE_TYPE
}
