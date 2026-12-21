package dev.agentwechat.litetalk.composer

import dev.agentwechat.litetalk.chat.MediaSendControl
import dev.agentwechat.litetalk.chat.MediaSendRequests
import dev.agentwechat.litetalk.i18n.tr
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal enum class ComposerStepKind { Text, Picture, File, Video }

/** 现有 RustSession 的四种派发入口：文本走 call，媒体走 sendPicture/sendFile/sendVideo。 */
internal enum class ComposerTransport { Call, SendPicture, SendFile, SendVideo }

/** 媒体消息的引用（quote_server_id + quote_created_at），仅在没有文字步时附加到第一个非文件附件。 */
internal data class ComposerMediaQuote(val serverId: String, val createdAt: Long)

/**
 * 发送计划里的一步。
 * - [request]：Text → 完整 send_text 命令（带 action/account/…，可直接喂给宿主 call）；
 *   Picture/File/Video → MediaSendRequests 构造好的 control JSON（不含 action，原样转成 UTF-8 bytes 给 RustSession.send*）。
 * - [body]：出站队列的本地气泡元数据（[图片] / [视频] / [文件] name）。
 * - [attachment] / [attachmentIndex]：来源草稿附件与在草稿中的下标（文本步为 null / -1）。
 */
internal data class ComposerSendStep(
    val index: Int,
    val kind: ComposerStepKind,
    val transport: ComposerTransport,
    val operationId: String,
    val clientId: Long,
    val createdAt: Long,
    val body: String,
    val request: JSONObject,
    val attachment: DraftAttachment? = null,
    val attachmentIndex: Int = -1,
    val imageGroupId: String? = null,
    val imageGroupCount: Int? = null,
) {
    /** outbox 里媒体条目的载荷 = control JSON + body；文本步就是 send_text 命令本身。 */
    fun outboxPayload(): JSONObject = JSONObject(request.toString()).also {
        if (kind != ComposerStepKind.Text) it.put("body", body)
    }
}

internal data class ComposerSendPlan(
    val account: String,
    val recipient: String,
    val text: String?,
    val steps: List<ComposerSendStep>,
    val imageGroupId: String? = null,
    val imageGroupCount: Int? = null,
) {
    val total: Int get() = steps.size
    val textStep: ComposerSendStep? get() = steps.firstOrNull { it.kind == ComposerStepKind.Text }
    val attachmentSteps: List<ComposerSendStep> get() = steps.filter { it.kind != ComposerStepKind.Text }
    val attachments: List<DraftAttachment> get() = attachmentSteps.mapNotNull { it.attachment }
}

internal sealed interface ComposerPlanResult {
    data class Ready(val plan: ComposerSendPlan) : ComposerPlanResult
    data class Invalid(val reason: String) : ComposerPlanResult
}

/**
 * 把「文字 + 多附件草稿」排成一条发送序列：先文字（若有），再按草稿顺序逐个附件。
 * 纯构造、不发送；第 1 步失败后停止的规则在 ComposerBatch 里。
 *
 * - 文字：与 InboxController.submitText 同形（action=send_text，含 account / operation / client_id / created_at …）。
 * - 图片/文件/视频：完全复用 MediaSendRequests 的 control 校验与字段；视频秒数来自暂存时探测的 durationSeconds。
 * - 图片 + 视频（非文件）总数 ≥2 时，共享一个 image_group_id 与 image_group_count；文件不参与分组。
 * - [textQuote] 只给文字步（原样拷贝，可为 null）；[mediaQuote] 只在没有文字时给第一个非文件附件。
 */
internal object ComposerSendPlanner {
    private const val MAX_TEXT_BYTES = 4096

    fun build(
        account: String,
        recipient: String,
        text: String,
        draft: ComposerDraft,
        clientIdFor: (String) -> Long,
        newOperationId: () -> String = { UUID.randomUUID().toString() },
        newGroupId: () -> String = { UUID.randomUUID().toString() },
        clock: () -> Long = { System.currentTimeMillis() / 1000L },
        textQuote: JSONObject? = null,
        mediaQuote: ComposerMediaQuote? = null,
    ): ComposerPlanResult {
        val hasText = text.isNotBlank()
        if (!hasText && draft.items.isEmpty()) return ComposerPlanResult.Invalid(tr("请输入消息或添加附件。"))
        if (account.isBlank() || recipient.isBlank()) return ComposerPlanResult.Invalid(tr("缺少会话参数。"))
        if (hasText) {
            if (text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES || '\u0000' in text) {
                return ComposerPlanResult.Invalid(tr("文字不能为空，且 UTF-8 长度不能超过 4096 字节。"))
            }
        }

        val mediaCount = draft.items.count { it.kind != AttachmentKind.File }
        val groupId = if (mediaCount >= 2) newGroupId() else null
        val groupCount = if (groupId != null) mediaCount else null
        val steps = ArrayList<ComposerSendStep>(draft.items.size + 1)

        if (hasText) {
            val operationId = newOperationId()
            if (operationId.isBlank()) return ComposerPlanResult.Invalid(tr("缺少操作标识。"))
            val clientId = clientIdFor(operationId)
            if (clientId !in 1..0xFFFF_FFFFL) return ComposerPlanResult.Invalid(tr("无法生成消息标识。"))
            val createdAt = clock()
            val request = JSONObject()
                .put("action", "send_text")
                .put("operation", operationId)
                .put("account", account)
                .put("recipient", recipient)
                .put("confirmed_recipient", recipient)
                .put("body", text)
                .put("client_id", clientId)
                .put("created_at", createdAt)
                .put("mentions", JSONArray())
                .put("mention_everyone", false)
            if (textQuote != null) request.put("quote", JSONObject(textQuote.toString()))
            steps += ComposerSendStep(
                index = steps.size,
                kind = ComposerStepKind.Text,
                transport = ComposerTransport.Call,
                operationId = operationId,
                clientId = clientId,
                createdAt = createdAt,
                body = text,
                request = request,
            )
        }

        var pendingQuote: ComposerMediaQuote? = if (hasText) null else mediaQuote
        for ((attachmentIndex, item) in draft.items.withIndex()) {
            val operationId = newOperationId()
            if (operationId.isBlank()) return ComposerPlanResult.Invalid(tr("缺少操作标识。"))
            val clientId = clientIdFor(operationId)
            if (clientId !in 1..0xFFFF_FFFFL) return ComposerPlanResult.Invalid(tr("无法生成消息标识。"))
            val createdAt = clock()
            val quoted = if (item.kind != AttachmentKind.File) pendingQuote else null
            val quoteServerId = quoted?.serverId
            val quoteCreatedAt = quoted?.createdAt
            val control = when (item.kind) {
                AttachmentKind.Image -> MediaSendRequests.pictureControl(
                    operationId, account, recipient, clientId, createdAt,
                    groupId, groupCount, quoteServerId, quoteCreatedAt,
                )
                AttachmentKind.Video -> {
                    val seconds = item.durationSeconds
                        ?: return ComposerPlanResult.Invalid(tr("无法读取视频时长。"))
                    MediaSendRequests.videoControl(
                        operationId, account, recipient, clientId, createdAt, seconds,
                        groupId, groupCount, quoteServerId, quoteCreatedAt,
                    )
                }
                AttachmentKind.File -> MediaSendRequests.fileControl(
                    operationId, account, recipient, clientId, createdAt, item.displayName,
                )
            }
            val json = when (control) {
                is MediaSendControl.Invalid -> return ComposerPlanResult.Invalid(control.reason)
                is MediaSendControl.Ok -> control.json
            }
            if (json.toString().toByteArray(Charsets.UTF_8).size > MediaSendRequests.MAX_CONTROL_BYTES) {
                return ComposerPlanResult.Invalid(tr("消息头过长，无法发送。"))
            }
            if (quoted != null) pendingQuote = null
            val stepKind = when (item.kind) {
                AttachmentKind.Image -> ComposerStepKind.Picture
                AttachmentKind.Video -> ComposerStepKind.Video
                AttachmentKind.File -> ComposerStepKind.File
            }
            val transport = when (item.kind) {
                AttachmentKind.Image -> ComposerTransport.SendPicture
                AttachmentKind.Video -> ComposerTransport.SendVideo
                AttachmentKind.File -> ComposerTransport.SendFile
            }
            val body = when (item.kind) {
                AttachmentKind.Image -> tr("[图片]")
                AttachmentKind.Video -> tr("[视频]")
                AttachmentKind.File -> tr("[文件] ") + item.displayName
            }
            steps += ComposerSendStep(
                index = steps.size,
                kind = stepKind,
                transport = transport,
                operationId = operationId,
                clientId = clientId,
                createdAt = createdAt,
                body = body,
                request = json,
                attachment = item,
                attachmentIndex = attachmentIndex,
                imageGroupId = if (item.kind != AttachmentKind.File) groupId else null,
                imageGroupCount = if (item.kind != AttachmentKind.File) groupCount else null,
            )
        }

        return ComposerPlanResult.Ready(
            ComposerSendPlan(
                account = account,
                recipient = recipient,
                text = if (hasText) text else null,
                steps = steps,
                imageGroupId = groupId,
                imageGroupCount = groupCount,
            ),
        )
    }
}