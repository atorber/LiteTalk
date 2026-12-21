package dev.agentwechat.litetalk.composer

import kotlinx.coroutines.CancellationException

/**
 * 发送回执的分类，映射与 chat/MediaSendRequests.receiptPhase 完全一致：
 * accepted 才算确认；error 是本地已知的 invalid_handle / busy，属于 not_submitted；
 * 未知 kind、裸 null 也按 needs_review（可能已投递，绝不能引导用户重试）。
 */
internal enum class ComposerReceipt { Accepted, Rejected, NotSubmitted, NeedsReview }

internal fun composerReceipt(kind: String?): ComposerReceipt = when (kind) {
    "accepted" -> ComposerReceipt.Accepted
    "rejected" -> ComposerReceipt.Rejected
    "not_submitted", "error" -> ComposerReceipt.NotSubmitted
    else -> ComposerReceipt.NeedsReview
}

/** 批量送代停止的原因；null（[ComposerBatchResult.stop]）表示全部步骤都 accepted。 */
internal enum class ComposerBatchStop { Interrupted, NotSubmitted, Rejected, NeedsReview }

/**
 * 一次逐项发送的结果。已 accepted 的附件 id 由 [applyComposerBatchResult] 从草稿移除；
 * textAccepted 供接线方清空文字 / 引用。停止后没有尝试的步骤回执 = 未知，不要自动重试。
 */
internal data class ComposerBatchResult(
    val total: Int,
    val confirmed: Int,
    val stop: ComposerBatchStop? = null,
    val textAccepted: Boolean = false,
    val acceptedAttachmentIds: List<String> = emptyList(),
) {
    /** 全部步骤都被确认。 */
    val complete: Boolean get() = stop == null

    /** 尚未确认（未尝试或结果未定）的步骤数。 */
    val remaining: Int get() = (total - confirmed).coerceAtLeast(0)
}

/**
 * 按 [ComposerSendPlan] 的顺序逐项派发（文字先发，其后按草稿顺序是附件）。
 *
 * - 每一项只在上一项 accepted 后才继续（同一批内不会跳过失败项继续发）。
 * - [canContinue] 在每项之前检查（例如会话/账号已切换、离开页面），false → Interrupted。
 * - [dispatch] 返回回执 kind（accepted / rejected / not_submitted / needs_review / error，
 *   或 null 表示原生直接拒绝 / 调用失败）；也可以直接返回从回执 JSON 里取出的 kind。
 * - 取消异常原样抛出；其它异常一律 NeedsReview（可能已经发出，绝不当作可重试）。
 */
internal suspend fun runComposerBatch(
    plan: ComposerSendPlan,
    canContinue: () -> Boolean = { true },
    dispatch: suspend (ComposerSendStep) -> String?,
): ComposerBatchResult {
    val total = plan.steps.size
    var confirmed = 0
    var textAccepted = false
    val acceptedIds = ArrayList<String>()
    fun result(stop: ComposerBatchStop?): ComposerBatchResult = ComposerBatchResult(
        total = total,
        confirmed = confirmed,
        stop = stop,
        textAccepted = textAccepted,
        acceptedAttachmentIds = acceptedIds.toList(),
    )
    for (step in plan.steps) {
        if (!canContinue()) return result(ComposerBatchStop.Interrupted)
        val kind: String? = try {
            dispatch(step)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            null
        }
        when (composerReceipt(kind)) {
            ComposerReceipt.Accepted -> {
                confirmed += 1
                if (step.kind == ComposerStepKind.Text) {
                    textAccepted = true
                } else {
                    step.attachment?.let { acceptedIds += it.id }
                }
            }
            ComposerReceipt.Rejected -> return result(ComposerBatchStop.Rejected)
            ComposerReceipt.NotSubmitted -> return result(ComposerBatchStop.NotSubmitted)
            ComposerReceipt.NeedsReview -> return result(ComposerBatchStop.NeedsReview)
        }
    }
    return result(null)
}

/**
 * 发送结束后只移除已确认 accepted 的附件；文字/引用由接线方按 [ComposerBatchResult.textAccepted] 处理。
 * 还有未确认的步骤（NeedsReview / NotSubmitted / Interrupted 等）时，剩余附件留在草稿里。
 */
internal fun applyComposerBatchResult(draft: ComposerDraft, result: ComposerBatchResult): ComposerDraft {
    if (result.acceptedAttachmentIds.isEmpty()) return draft
    val accepted = result.acceptedAttachmentIds.toSet()
    val remaining = draft.items.filterNot { it.id in accepted }
    if (remaining.size == draft.items.size) return draft
    return draft.copy(items = remaining, revision = draft.revision + 1, undo = null)
}
