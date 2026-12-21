package dev.agentwechat.litetalk.emojistore

import dev.agentwechat.litetalk.i18n.tr

/** 表情商店专辑（对应 iOS EmojiStorePackPayload / Rust EmojiStorePack）。 */
internal data class EmojiStorePack(
    val productId: String,
    val packName: String = "",
    val packDesc: String = "",
    val iconUrl: String? = null,
    val coverUrl: String? = null,
    val price: String = "",
)

/** 表情商店单个表情（对应 iOS EmojiItemSummaryPayload / Rust EmojiItemSummary）。 */
internal data class EmojiStoreItem(
    val md5: String = "",
    val url: String? = null,
    val thumbUrl: String? = null,
    val encryptUrl: String? = null,
    val aesKey: String? = null,
    val externUrl: String? = null,
    val productId: String? = null,
    val meaning: String = "",
) {
    /** iOS 的 item.id：md5 优先，其次按 url/encryptUrl/thumbUrl/externUrl/meaning 回退。 */
    val id: String
        get() = md5.ifEmpty { url ?: encryptUrl ?: thumbUrl ?: externUrl ?: meaning }

    /** 行文案：meaning 为空时退到 md5（iOS 同款）。 */
    val displayMeaning: String
        get() = meaning.ifEmpty { md5 }

    /** 列表缩略图：thumbUrl 优先，其次 url（iOS 同款）。 */
    val previewUrl: String?
        get() = thumbUrl ?: url
}

/** emoji_store_action 回执里的 emojiStore 对象。 */
internal data class EmojiStoreReply(
    val packs: List<EmojiStorePack> = emptyList(),
    val items: List<EmojiStoreItem> = emptyList(),
    val detailPack: EmojiStorePack? = null,
    val hasMore: Boolean = false,
    val nextCursorBase64: String? = null,
    val sessionId: String? = null,
)

/** mobile_feature 回执的两层结果：Success 携带内容，Failure 携带原始 error 字符串或本地分类码。 */
internal sealed interface EmojiStoreOutcome<out T> {
    data class Success<T>(val value: T) : EmojiStoreOutcome<T>
    data class Failure(val code: String) : EmojiStoreOutcome<Nothing>
}

internal const val EMOJI_STORE_CODE_MALFORMED = "malformed"
internal const val EMOJI_STORE_CODE_UNEXPECTED_KIND = "unexpected_kind"
internal const val EMOJI_STORE_CODE_UNKNOWN = "unknown"

/**
 * iOS MobileFeatureError.friendly 的镜像。
 * 空串返回 null；无法识别的错误原样返回（调用方决定展示文案）。
 */
internal fun emojiStoreErrorMessage(raw: String?): String? {
    if (raw.isNullOrEmpty()) return null
    return when {
        raw == "invalid_page" -> tr("功能暂不可用，请更新后重试")
        raw == "approval_required" || raw == "session_rejected" -> tr("登录状态已失效，请重新连接微信账号")
        raw.contains("Native envelope returned -2") || raw.contains("(ret=-2)") ->
            tr("提交的数据格式被微信拒绝，请检查填写内容后重试")
        raw.contains("(ret=") && !raw.startsWith("微信服务") -> tr("微信服务拒绝了该请求：{0}", raw)
        else -> raw
    }
}

/** 一次「添加到我的表情库」的最终结果。 */
internal data class EmojiStoreInstallResult(
    val preparedCount: Int = 0,
    val failedCount: Int = 0,
    val downloadedCount: Int = 0,
    val totalCount: Int = 0,
    val notice: String? = null,
    val error: String? = null,
    val saved: Boolean = false,
)