package dev.agentwechat.litetalk.favorites.local

import dev.agentwechat.litetalk.favorites.FavoriteNoteRequests
import dev.agentwechat.litetalk.favorites.FavoriteNoteRules
import dev.agentwechat.litetalk.favorites.FavoriteWriteReceipt
import dev.agentwechat.litetalk.favorites.FavoriteWrites
import dev.agentwechat.litetalk.favorites.newFavoriteOperation
import dev.agentwechat.litetalk.favorites.validFavoriteOperation
import dev.agentwechat.litetalk.favorites.validFavoriteText
import dev.agentwechat.litetalk.i18n.tr
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Cloud-writable local item kinds. A chat record has no cloud write and is never offered here. */
internal enum class LocalPublishKind(val wire: String) {
    TEXT("text"),
    LINK("link"),
    NOTE("note"),
}

internal data class LocalPublishCheck(
    val key: String,
    val label: String,
    val ok: Boolean,
    val detail: String,
)

/**
 * Everything the confirmation sheet shows before anything is sent. [checks] is the preflight:
 * every check must pass before the Publish button is enabled.
 */
internal data class LocalPublishPreview(
    val account: String,
    val kind: LocalPublishKind,
    val sourceId: String,
    val sourceRevision: String,
    val title: String,
    val text: String,
    val address: String?,
    val checks: List<LocalPublishCheck>,
) {
    val ready: Boolean get() = checks.all { it.ok }
    val firstProblem: String? get() = checks.firstOrNull { !it.ok }?.detail

    /** Identifies exactly what was previewed; the UI must rebuild the preview if this changes. */
    val fingerprint: String
        get() = kind.wire + "|" + sourceRevision + "|" + title + "|" + text + "|" + (address ?: "")
}

internal data class LocalPublishResult(
    val outcome: String,
    val id: Long? = null,
    val message: String,
) {
    val accepted: Boolean get() = outcome == ACCEPTED

    companion object {
        const val ACCEPTED = "accepted"
        const val REJECTED = "rejected"
        const val NOT_SUBMITTED = "not_submitted"
        const val NEEDS_REVIEW = "needs_review"
        const val BLOCKED = "blocked"
    }
}

/**
 * Pure preflight + request builders. It never performs I/O; [LocalFavoritesPublisher] does.
 * Chat records intentionally have no preview: they are local-only and must never be uploaded.
 */
internal object LocalFavoritesPublish {
    fun previewFavorite(
        account: String,
        favorite: LocalFavorite,
        online: Boolean,
        sessionReady: Boolean,
    ): LocalPublishPreview? = when (favorite.kind) {
        LocalFavoriteKind.TEXT -> LocalPublishPreview(
            account = account,
            kind = LocalPublishKind.TEXT,
            sourceId = favorite.id,
            sourceRevision = favorite.revision,
            title = favorite.title,
            text = favorite.text,
            address = null,
            checks = baseChecks(account, online, sessionReady) + contentCheck(textCheck(favorite.text)),
        )

        LocalFavoriteKind.LINK -> LocalPublishPreview(
            account = account,
            kind = LocalPublishKind.LINK,
            sourceId = favorite.id,
            sourceRevision = favorite.revision,
            title = favorite.title,
            text = "",
            address = favorite.address,
            checks = baseChecks(account, online, sessionReady) + contentCheck(linkCheck(favorite.title, favorite.address)),
        )

        LocalFavoriteKind.CHAT_RECORD -> null
    }

    fun previewNote(
        account: String,
        draft: LocalNoteDraft,
        online: Boolean,
        sessionReady: Boolean,
        uploadAvailable: Boolean,
    ): LocalPublishPreview = LocalPublishPreview(
        account = account,
        kind = LocalPublishKind.NOTE,
        sourceId = draft.id,
        sourceRevision = draft.revision,
        title = tr("笔记草稿"),
        text = draft.text,
        address = null,
        checks = baseChecks(account, online, sessionReady) + contentCheck(noteCheck(draft.text)) + LocalPublishCheck(
            key = "upload",
            label = tr("笔记上传"),
            ok = uploadAvailable,
            detail = if (uploadAvailable) tr("笔记上传通道可用") else tr("笔记上传通道不可用"),
        ),
    )

    fun isCloudPublishable(kind: LocalFavoriteKind): Boolean = kind != LocalFavoriteKind.CHAT_RECORD

    /** Builds the exact request the UI will hand to call/uploadNote. Null when the preview is invalid. */
    fun buildRequest(preview: LocalPublishPreview, operation: String): JSONObject? {
        if (!preview.ready || !validFavoriteOperation(operation)) return null
        return when (preview.kind) {
            LocalPublishKind.TEXT -> JSONObject()
                .put("action", "cloud_favorite_write")
                .put("account", preview.account)
                .put(
                    "command",
                    JSONObject()
                        .put("kind", "save_text")
                        .put("operation", operation)
                        .put("text", preview.text),
                )

            LocalPublishKind.LINK -> FavoriteWrites.newLink(
                preview.account,
                operation,
                preview.title,
                preview.address.orEmpty(),
            )

            LocalPublishKind.NOTE -> FavoriteNoteRequests.create(
                preview.account,
                operation,
                FavoriteNoteRules.blocks(preview.text, emptyList()),
            )
        }
    }

    private fun baseChecks(account: String, online: Boolean, sessionReady: Boolean): List<LocalPublishCheck> = listOf(
        LocalPublishCheck(
            key = "account",
            label = tr("账号"),
            ok = account.isNotBlank(),
            detail = if (account.isNotBlank()) tr("账号已就绪") else tr("账号不可用"),
        ),
        LocalPublishCheck(
            key = "online",
            label = tr("网络"),
            ok = online,
            detail = if (online) tr("网络可用") else tr("当前离线，联网后才能发布"),
        ),
        LocalPublishCheck(
            key = "session",
            label = tr("云端会话"),
            ok = sessionReady,
            detail = if (sessionReady) tr("云端收藏已读取") else tr("尚未成功读取云端收藏，不能发布"),
        ),
    )

    private fun contentCheck(problem: String?): LocalPublishCheck = LocalPublishCheck(
        key = "content",
        label = tr("内容"),
        ok = problem == null,
        detail = problem ?: tr("内容通过校验"),
    )

    private fun textCheck(text: String): String? =
        if (validFavoriteText(text)) null else tr("文字内容超出云端上限或含不允许的字符")

    private fun linkCheck(title: String, address: String): String? = FavoriteWrites.linkProblem(title, address)

    private fun noteCheck(text: String): String? {
        if (text.isBlank()) return tr("笔记内容不能为空")
        return FavoriteNoteRules.blocksProblem(FavoriteNoteRules.blocks(text, emptyList()))
    }
}

/**
 * Confirmed cloud publication for one account. The caller MUST have shown [LocalPublishPreview]
 * and obtained the user's explicit confirmation; [publish] refuses when [confirmed] is false.
 *
 * A durable journal is written before the request leaves the device. Any unknown receipt
 * (null reply, malformed reply, exception, process death) locks future publishes until the user
 * verifies the cloud state and calls [clearReviewLock]. There is never an automatic retry.
 */
internal class LocalFavoritesPublisher(
    private val account: String,
    private val journal: LocalPublishJournal,
    private val newOperation: () -> String = ::newFavoriteOperation,
) {
    private var lockRecord: JSONObject? = null
    private var inFlight: Boolean = false

    init {
        require(account.isNotBlank()) { tr("账号不可用") }
        val raw = journal.read(account)
        if (!raw.isNullOrBlank()) {
            lockRecord = runCatching { JSONObject(raw) }.getOrNull()
                ?: JSONObject().put("phase", "needs_review")
        }
    }

    /** True while an unpublished-result lock blocks every new attempt for this account. */
    val reviewLocked: Boolean get() = lockRecord != null

    fun lockedMessage(): String? =
        if (reviewLocked) tr("上次发布结果待核对：请先到云端收藏确认，再清除锁定") else null

    /** Only call after checking the cloud list: clears the uncertainty lock for this account. */
    fun clearReviewLock() {
        journal.write(account, null)
        lockRecord = null
    }

    suspend fun publish(
        preview: LocalPublishPreview,
        confirmed: Boolean,
        send: suspend (JSONObject) -> JSONObject?,
    ): LocalPublishResult {
        if (!confirmed) return blocked(tr("尚未确认发布"))
        if (inFlight) return blocked(tr("正在发布，请稍候"))
        if (preview.account != account) return blocked(tr("账号不一致，已拒绝发布"))
        if (!preview.ready) return blocked(preview.firstProblem ?: tr("发布前检查未通过"))
        if (reviewLocked) return blocked(lockedMessage() ?: tr("上次发布结果待核对"))
        val operation = newOperation()
        if (!validFavoriteOperation(operation)) return blocked(tr("发布编号无效"))
        val request = runCatching { LocalFavoritesPublish.buildRequest(preview, operation) }.getOrNull()
            ?: return blocked(tr("发布前检查未通过"))
        val record = JSONObject()
            .put("account", account)
            .put("operation", operation)
            .put("phase", "submitting")
            .put("kind", preview.kind.wire)
            .put("sourceId", preview.sourceId)
            .put("sourceRevision", preview.sourceRevision)
        try {
            journal.write(account, record.toString())
            lockRecord = record
        } catch (_: Exception) {
            return blocked(tr("无法保存发布状态，未调用云端"))
        }
        inFlight = true
        try {
            val reply = try {
                send(request)
            } catch (cancelled: CancellationException) {
                markNeedsReview()
                throw cancelled
            } catch (_: Exception) {
                return needsReview(tr("发布结果未知，请到云端收藏核对后再继续"))
            }
            if (reply == null) return needsReview(tr("发布结果未知，请到云端收藏核对后再继续"))
            val receipt = try {
                FavoriteWriteReceipt.parse(reply, account)
            } catch (_: Exception) {
                return needsReview(tr("发布回执无法确认，请到云端收藏核对后再继续"))
            }
            if (preview.kind != LocalPublishKind.NOTE) {
                val valid = receipt.deleteResults.isEmpty() && receipt.tagResults.isEmpty() &&
                    (receipt.outcome != "accepted" && receipt.outcome != "not_submitted" ||
                        receipt.inlineSaveIssue == null && receipt.saveRejectionCode == null) &&
                    (receipt.outcome != "accepted" || receipt.id != null) &&
                    (receipt.outcome != "rejected" && receipt.outcome != "not_submitted" || receipt.id == null)
                if (!valid) return needsReview(tr("发布回执无法确认，请到云端收藏核对后再继续"))
            }
            if (receipt.outcome == "needs_review") {
                return needsReview(tr("发布结果待核对，请到云端收藏确认"))
            }
            clearSettled()
            return when (receipt.outcome) {
                "accepted" -> LocalPublishResult(
                    outcome = LocalPublishResult.ACCEPTED,
                    id = receipt.id,
                    message = receipt.noteSaveIssue ?: tr("已发布"),
                )

                "not_submitted" -> LocalPublishResult(
                    outcome = LocalPublishResult.NOT_SUBMITTED,
                    message = receipt.saveRejectionCode ?: receipt.noteSaveIssue ?: tr("未提交，可稍后重试"),
                )

                else -> LocalPublishResult(
                    outcome = LocalPublishResult.REJECTED,
                    message = receipt.inlineSaveIssue ?: receipt.noteSaveIssue
                        ?: receipt.saveRejectionCode ?: tr("云端拒绝了此次发布"),
                )
            }
        } finally {
            inFlight = false
        }
    }

    private fun blocked(message: String) = LocalPublishResult(LocalPublishResult.BLOCKED, null, message)

    private fun needsReview(message: String): LocalPublishResult {
        markNeedsReview()
        return LocalPublishResult(LocalPublishResult.NEEDS_REVIEW, null, message)
    }

    private fun markNeedsReview() {
        val base = lockRecord ?: return
        val next = JSONObject(base.toString()).put("phase", "needs_review")
        try {
            journal.write(account, next.toString())
            lockRecord = next
        } catch (_: Exception) {
            lockRecord = base
        }
    }

    private fun clearSettled() {
        try {
            journal.write(account, null)
        } catch (_: Exception) {
            // The receipt is still shown as accepted/rejected. A stale journal only re-locks on restart.
            return
        }
        lockRecord = null
    }
}
