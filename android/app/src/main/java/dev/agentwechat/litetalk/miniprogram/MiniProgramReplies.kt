package dev.agentwechat.litetalk.miniprogram

import org.json.JSONObject

/*
 * 小程序回执解析（纯逻辑：不 import android.* / androidx.*）。
 *
 * 回执形状（rust/crates/protocol-bridge/src/native_session.rs、session_ffi.rs）：
 * - 列表：{"kind":"miniprogram_usage_list","account":…,"starred":[…],"recent":[…]}
 * - 搜索：{"kind":"miniprogram_search","account":…,"search_results":[…],
 *   "search_id":"…","next_offset":n,"has_more":bool}
 * - 启动：{"kind":"miniprogram_launch","account":…,"sessionId":…,"bootUrl":…,
 *   "launchInfo":…,"metadata":…,"appConfig":…,"logs":[…]}
 * - 启动失败：{"kind":"miniprogram_launch_error","account":…,"error":"…","logs":[…]}
 * - 进度：{"kind":"miniprogram_launch_progress","progress":{…}}（没有 progress 键 = 尚未登记）
 * - 资源：{"kind":"miniprogram_asset","mime":…,"bodyBase64":…}
 * - 桥：{"kind":"miniprogram_bridge","ok":bool,"result":…,"error":"…"}
 * - 元数据：{"kind":"miniprogram_attr","account":…,"metadata":{…}}
 * - 批量元数据：{"kind":"miniprogram_attr_batch","account":…,"items":[…]}
 * - 通用失败：{"kind":"error","error":"<code>"}
 */

/** 回执 `kind` 取值。 */
internal object MiniProgramReplyKind {
    const val USAGE_LIST = "miniprogram_usage_list"
    const val SEARCH = "miniprogram_search"
    const val LAUNCH = "miniprogram_launch"
    const val LAUNCH_ERROR = "miniprogram_launch_error"
    const val LAUNCH_PROGRESS = "miniprogram_launch_progress"
    const val ASSET = "miniprogram_asset"
    const val BRIDGE = "miniprogram_bridge"
    const val ATTR = "miniprogram_attr"
    const val ATTR_BATCH = "miniprogram_attr_batch"
    const val ERROR = "error"
}

/** Rust `problem(code)` 的错误码。 */
internal object MiniProgramErrorCodes {
    const val NOT_FOUND = "not_found"
    const val CANCELLED = "cancelled"
    const val TIMEOUT = "timeout"
    const val INVALID_PAGE = "invalid_page"
    const val INVALID_STATE = "invalid_state"
    const val INVALID_REQUEST = "invalid_request"
    const val BUSY = "busy"
}

/**
 * 一次拒绝。[code] 是回执里的 `error` 字符串；[kind] 只在 kind 不符时记录实际 kind。
 */
internal data class MiniProgramFailure(
    val code: String? = null,
    val kind: String? = null,
) {
    /** 展示/日志用的短码。 */
    val displayCode: String
        get() = code?.takeIf { it.isNotEmpty() }
            ?: kind?.takeIf { it.isNotEmpty() }?.let { "unexpected_kind:$it" }
            ?: "invalid_reply"

    /** 是否是「会话已结束」类错误（面板应停止轮询并回到列表）。 */
    val endsSession: Boolean get() = code in MiniProgramReplies.SESSION_ENDED_CODES

    /** 是否是「可重试的中断」（cancelled / timeout）。 */
    val isInterruption: Boolean get() = code in MiniProgramReplies.INTERRUPTION_CODES
}

/** 列表回执结果。 */
internal sealed interface MiniProgramUsageListOutcome {
    data class Loaded(
        val starred: List<MiniProgramUsageItem>,
        val recent: List<MiniProgramUsageItem>,
    ) : MiniProgramUsageListOutcome {
        /** 星标 + 最近（星标在前，按 id 去重）。 */
        val all: List<MiniProgramUsageItem> get() = (starred + recent).distinctBy { it.id }

        val isEmpty: Boolean get() = starred.isEmpty() && recent.isEmpty()
    }

    data class Rejected(val failure: MiniProgramFailure) : MiniProgramUsageListOutcome
}

/** 搜索回执结果。 */
internal sealed interface MiniProgramSearchOutcome {
    data class Page(
        val items: List<MiniProgramSearchItem>,
        val searchId: String,
        val nextOffset: Int,
        val hasMore: Boolean,
    ) : MiniProgramSearchOutcome

    data class Rejected(val failure: MiniProgramFailure) : MiniProgramSearchOutcome
}

/** 启动失败的原因分类，用于给用户不同提示。 */
internal enum class MiniProgramLaunchFailureKind {
    /** `miniprogram_launch_error`：Rust 侧下载/解析失败，`message` 是原因。 */
    SERVER_ERROR,

    /** `{"kind":"error"}`：权限、busy、cancelled 等。 */
    ERROR_KIND,

    /** 缺少 sessionId / bootUrl / launchInfo / metadata / appConfig。 */
    MISSING_FIELDS,

    /** 回执 account 与当前账号不符（被动推送残留）。 */
    ACCOUNT_MISMATCH,

    /** kind 不是 miniprogram_launch。 */
    UNEXPECTED_KIND,
}

/** 启动回执结果。 */
internal sealed interface MiniProgramLaunchOutcome {
    data class Launched(val session: MiniProgramSessionHandle) : MiniProgramLaunchOutcome

    data class Failed(
        val kind: MiniProgramLaunchFailureKind,
        val message: String,
        val logs: List<String> = emptyList(),
    ) : MiniProgramLaunchOutcome
}

/** 进度回执结果。 */
internal sealed interface MiniProgramProgressOutcome {
    /** 本次 launch_id 已有进度快照。 */
    data class Updated(val progress: MiniProgramLaunchProgress) : MiniProgramProgressOutcome

    /** 回执里没有 `progress` 键：Rust 还没登记（launch 可能未开始或已结束）。 */
    data object Absent : MiniProgramProgressOutcome

    data class Rejected(val failure: MiniProgramFailure) : MiniProgramProgressOutcome
}

/** 资源回执结果（面板不直接下载，只把请求描述交给宿主媒体通道）。 */
internal sealed interface MiniProgramAssetOutcome {
    data class Loaded(val mime: String, val bodyBase64: String) : MiniProgramAssetOutcome

    /** `error == "not_found"`：资源不存在，可退回占位。 */
    data object NotFound : MiniProgramAssetOutcome

    /** cancelled / timeout：会话还在，稍后可重试。 */
    data object Interrupted : MiniProgramAssetOutcome

    /** invalid_page / invalid_state：会话已失效，应回列表。 */
    data object SessionEnded : MiniProgramAssetOutcome

    data class Invalid(val failure: MiniProgramFailure) : MiniProgramAssetOutcome
}

/** 桥调用回执结果。 */
internal sealed interface MiniProgramBridgeOutcome {
    /** `ok` 为 false 时 [error] 给出原因，[resultJson] 可能为空对象。 */
    data class Answered(val ok: Boolean, val resultJson: JSONObject, val error: String?) : MiniProgramBridgeOutcome

    data class Rejected(val failure: MiniProgramFailure) : MiniProgramBridgeOutcome
}

/** 单个元数据回执结果。 */
internal sealed interface MiniProgramAttrOutcome {
    data class Loaded(val metadata: MiniProgramMetadata) : MiniProgramAttrOutcome

    data class Rejected(val failure: MiniProgramFailure) : MiniProgramAttrOutcome
}

/** 批量元数据回执结果。 */
internal sealed interface MiniProgramAttrBatchOutcome {
    data class Loaded(val items: List<MiniProgramMetadata>) : MiniProgramAttrBatchOutcome

    data class Rejected(val failure: MiniProgramFailure) : MiniProgramAttrBatchOutcome
}

/** 回执解析器集合。所有方法都不抛异常，坏回执统一变成 Rejected。 */
internal object MiniProgramReplies {
    /** 这些错误码表示会话/页面已失效。 */
    val SESSION_ENDED_CODES = setOf(MiniProgramErrorCodes.INVALID_PAGE, MiniProgramErrorCodes.INVALID_STATE)

    /** 这些错误码表示可重试的中断。 */
    val INTERRUPTION_CODES = setOf(MiniProgramErrorCodes.CANCELLED, MiniProgramErrorCodes.TIMEOUT)

    /** 回执的 `kind`；缺失返回空串。 */
    private fun kindOf(reply: JSONObject?): String = reply?.mpText("kind").orEmpty()

    /** 把 `{"kind":"error"}` 之类归一成失败，正常回执返回 null。 */
    private fun failureOf(reply: JSONObject?, expectedKind: String): MiniProgramFailure? {
        if (reply == null) return MiniProgramFailure(kind = "null_reply")
        val kind = kindOf(reply)
        if (kind == MiniProgramReplyKind.ERROR) return MiniProgramFailure(code = reply.mpTextOrNull("error"))
        if (kind != expectedKind) return MiniProgramFailure(kind = kind)
        return null
    }

    /** 账号不匹配（被动推送残留）时视为失败。 */
    private fun accountMismatch(reply: JSONObject, account: String?): Boolean {
        if (account.isNullOrEmpty()) return false
        val actual = reply.mpTextOrNull("account") ?: return false
        return actual != account
    }

    /** 解析「我的 / 最近使用」回执。 */
    fun parseUsageList(reply: JSONObject?, account: String? = null): MiniProgramUsageListOutcome {
        failureOf(reply, MiniProgramReplyKind.USAGE_LIST)?.let { return MiniProgramUsageListOutcome.Rejected(it) }
        val body = reply!!
        if (accountMismatch(body, account)) {
            return MiniProgramUsageListOutcome.Rejected(MiniProgramFailure(code = "account_mismatch"))
        }
        return MiniProgramUsageListOutcome.Loaded(
            starred = MiniProgramUsageItem.listFromJson(body.mpArrayOrNull("starred")),
            recent = MiniProgramUsageItem.listFromJson(body.mpArrayOrNull("recent")),
        )
    }

    /**
     * 解析搜索回执。
     *
     * `search_id` / `next_offset` / `has_more` 缺失时按本次请求回退，
     * 保证分页状态机不会因为一个缺字段就停在第一页。
     *
     * @param query 本次请求的关键词；空白时按 iOS 行为直接返回空 Page。
     */
    fun parseSearch(
        reply: JSONObject?,
        requestOffset: Int = 0,
        requestSearchId: String = "",
        query: String? = null,
    ): MiniProgramSearchOutcome {
        if (query != null && query.isBlank()) {
            // 空白查询 iOS 侧也不发请求：直接空页，避免把 "" 当成已搜到的空结果。
            return MiniProgramSearchOutcome.Page(emptyList(), requestSearchId, requestOffset, false)
        }
        failureOf(reply, MiniProgramReplyKind.SEARCH)?.let { return MiniProgramSearchOutcome.Rejected(it) }
        val body = reply!!
        val items = MiniProgramSearchItem.listFromJson(body.mpArrayOrNull("search_results"))
        val searchId = body.mpTextOrNull("search_id") ?: requestSearchId
        val nextOffset = if (body.has("next_offset")) body.mpInt("next_offset", requestOffset + items.size) else requestOffset + items.size
        val hasMore = body.mpBool("has_more", false)
        return MiniProgramSearchOutcome.Page(items, searchId, nextOffset, hasMore)
    }

    /**
     * 解析启动回执。
     *
     * 成功要求 kind 正确、必需字段齐全、account 与当前账号一致。
     */
    fun parseLaunch(reply: JSONObject?, account: String? = null): MiniProgramLaunchOutcome {
        if (reply == null) {
            return MiniProgramLaunchOutcome.Failed(MiniProgramLaunchFailureKind.UNEXPECTED_KIND, "null_reply")
        }
        val kind = kindOf(reply)
        val logs = reply.mpArrayOrNull("logs")?.mpStrings() ?: emptyList()
        if (kind == MiniProgramReplyKind.LAUNCH_ERROR) {
            return MiniProgramLaunchOutcome.Failed(
                kind = MiniProgramLaunchFailureKind.SERVER_ERROR,
                message = reply.mpText("error").ifEmpty { "launch_failed" },
                logs = logs,
            )
        }
        if (kind == MiniProgramReplyKind.ERROR) {
            return MiniProgramLaunchOutcome.Failed(
                kind = MiniProgramLaunchFailureKind.ERROR_KIND,
                message = reply.mpText("error").ifEmpty { "unknown" },
                logs = logs,
            )
        }
        if (kind != MiniProgramReplyKind.LAUNCH) {
            return MiniProgramLaunchOutcome.Failed(
                kind = MiniProgramLaunchFailureKind.UNEXPECTED_KIND,
                message = kind,
                logs = logs,
            )
        }
        if (accountMismatch(reply, account)) {
            return MiniProgramLaunchOutcome.Failed(
                kind = MiniProgramLaunchFailureKind.ACCOUNT_MISMATCH,
                message = reply.mpText("account"),
                logs = logs,
            )
        }
        val sessionId = reply.mpTextOrNull("sessionId")
        val bootUrl = reply.mpTextOrNull("bootUrl")
        val launchInfo = MiniProgramLaunchContext.fromJson(reply.mpObjectOrNull("launchInfo"))
        val metadata = MiniProgramMetadata.fromJson(reply.mpObjectOrNull("metadata"))
        val appConfig = reply.mpObjectOrNull("appConfig")
        val missing = buildList {
            if (sessionId == null) add("sessionId")
            if (bootUrl == null) add("bootUrl")
            if (launchInfo == null) add("launchInfo")
            if (metadata == null) add("metadata")
            if (appConfig == null) add("appConfig")
        }
        if (missing.isNotEmpty()) {
            return MiniProgramLaunchOutcome.Failed(
                kind = MiniProgramLaunchFailureKind.MISSING_FIELDS,
                message = missing.joinToString(","),
                logs = logs,
            )
        }
        return MiniProgramLaunchOutcome.Launched(
            MiniProgramSessionHandle(
                sessionId = sessionId!!,
                bootUrl = bootUrl!!,
                launchInfo = launchInfo!!,
                metadata = metadata!!,
                appConfig = appConfig!!,
                logs = logs,
            ),
        )
    }

    /** 解析进度回执。没有 `progress` 键即 [MiniProgramProgressOutcome.Absent]。 */
    fun parseLaunchProgress(reply: JSONObject?): MiniProgramProgressOutcome {
        failureOf(reply, MiniProgramReplyKind.LAUNCH_PROGRESS)
            ?.let { return MiniProgramProgressOutcome.Rejected(it) }
        val progress = MiniProgramLaunchProgress.fromJson(reply!!.mpObjectOrNull("progress"))
        return if (progress == null) MiniProgramProgressOutcome.Absent else MiniProgramProgressOutcome.Updated(progress)
    }

    /** 解析资源回执，按 iOS WorkspaceDirectory.swift:1778-1788 的错误码映射分类。 */
    fun parseAsset(reply: JSONObject?): MiniProgramAssetOutcome {
        if (reply == null) return MiniProgramAssetOutcome.Invalid(MiniProgramFailure(kind = "null_reply"))
        val kind = kindOf(reply)
        if (kind == MiniProgramReplyKind.ERROR) {
            val code = reply.mpTextOrNull("error")
            if (code == MiniProgramErrorCodes.NOT_FOUND) return MiniProgramAssetOutcome.NotFound
            if (code in INTERRUPTION_CODES) return MiniProgramAssetOutcome.Interrupted
            if (code in SESSION_ENDED_CODES) return MiniProgramAssetOutcome.SessionEnded
            return MiniProgramAssetOutcome.Invalid(MiniProgramFailure(code = code))
        }
        if (kind != MiniProgramReplyKind.ASSET) {
            return MiniProgramAssetOutcome.Invalid(MiniProgramFailure(kind = kind))
        }
        val mime = reply.mpTextOrNull("mime")
        val body = reply.mpTextOrNull("bodyBase64")
        if (mime == null || body == null) {
            return MiniProgramAssetOutcome.Invalid(MiniProgramFailure(code = "invalid_reply"))
        }
        return MiniProgramAssetOutcome.Loaded(mime = mime, bodyBase64 = body)
    }

    /** 解析桥调用回执。`result` 缺失时给空对象。 */
    fun parseBridge(reply: JSONObject?): MiniProgramBridgeOutcome {
        failureOf(reply, MiniProgramReplyKind.BRIDGE)?.let { return MiniProgramBridgeOutcome.Rejected(it) }
        val body = reply!!
        return MiniProgramBridgeOutcome.Answered(
            ok = body.mpBool("ok", false),
            resultJson = body.mpObjectOrNull("result") ?: JSONObject(),
            error = body.mpTextOrNull("error"),
        )
    }

    /** 解析单个元数据回执。 */
    fun parseAttrLookup(reply: JSONObject?, account: String? = null): MiniProgramAttrOutcome {
        failureOf(reply, MiniProgramReplyKind.ATTR)?.let { return MiniProgramAttrOutcome.Rejected(it) }
        val body = reply!!
        if (accountMismatch(body, account)) {
            return MiniProgramAttrOutcome.Rejected(MiniProgramFailure(code = "account_mismatch"))
        }
        val metadata = MiniProgramMetadata.fromJson(body.mpObjectOrNull("metadata"))
            ?: return MiniProgramAttrOutcome.Rejected(MiniProgramFailure(code = "missing_metadata"))
        return MiniProgramAttrOutcome.Loaded(metadata)
    }

    /** 解析批量元数据回执。 */
    fun parseAttrBatch(reply: JSONObject?, account: String? = null): MiniProgramAttrBatchOutcome {
        failureOf(reply, MiniProgramReplyKind.ATTR_BATCH)?.let { return MiniProgramAttrBatchOutcome.Rejected(it) }
        val body = reply!!
        if (accountMismatch(body, account)) {
            return MiniProgramAttrBatchOutcome.Rejected(MiniProgramFailure(code = "account_mismatch"))
        }
        return MiniProgramAttrBatchOutcome.Loaded(MiniProgramMetadata.listFromJson(body.mpArrayOrNull("items")))
    }
}
