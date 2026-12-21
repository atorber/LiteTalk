package dev.agentwechat.litetalk.composer

import dev.agentwechat.litetalk.chat.MediaSendRequests
import dev.agentwechat.litetalk.i18n.tr
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 把「文字 + 多附件草稿」翻译成 Rust 契约请求的纯构造测试。 */
class ComposerSendPlanTest {
    private fun image(id: String, name: String = "$id.jpg") =
        DraftAttachment(id, AttachmentKind.Image, "file:///tmp/$id", name, 1024L, "image/jpeg")

    private fun file(id: String, name: String = "$id.pdf") =
        DraftAttachment(id, AttachmentKind.File, "file:///tmp/$id", name, 2048L, "application/pdf")

    private fun video(id: String, seconds: Int? = 8) =
        DraftAttachment(id, AttachmentKind.Video, "file:///tmp/$id", "$id.mp4", 4096L, "video/mp4", seconds)

    private class Seq {
        var op = 0
        var client = 10L
        var time = 1_700_000_000L
        fun nextOp(): String = "op-${++op}"
        fun nextClient(): Long = ++client
        fun now(): Long = ++time
    }

    private fun ready(
        result: ComposerPlanResult,
        ifInvalid: (String) -> Unit = { fail("expected Ready but got Invalid: $it") },
    ): ComposerSendPlan = when (result) {
        is ComposerPlanResult.Ready -> result.plan
        is ComposerPlanResult.Invalid -> {
            ifInvalid(result.reason)
            error("unreachable")
        }
    }

    private fun invalid(result: ComposerPlanResult): String = when (result) {
        is ComposerPlanResult.Invalid -> result.reason
        is ComposerPlanResult.Ready -> {
            fail("expected Invalid but got a plan with ${result.plan.steps.size} steps")
            error("unreachable")
        }
    }

    private fun build(
        text: String = "",
        items: List<DraftAttachment> = emptyList(),
        account: String = "acct",
        recipient: String = "peer",
        clientIdFor: (String) -> Long = { 42L },
        newOperationId: () -> String = { "op-default" },
        newGroupId: () -> String = { "group-default" },
        clock: () -> Long = { 1_700_000_000L },
        textQuote: JSONObject? = null,
        mediaQuote: ComposerMediaQuote? = null,
    ): ComposerPlanResult = ComposerSendPlanner.build(
        account = account,
        recipient = recipient,
        text = text,
        draft = ComposerDraft(items = items),
        clientIdFor = clientIdFor,
        newOperationId = newOperationId,
        newGroupId = newGroupId,
        clock = clock,
        textQuote = textQuote,
        mediaQuote = mediaQuote,
    )

    @Test
    fun emptyTextAndEmptyDraftIsInvalid() {
        assertEquals(tr("请输入消息或添加附件。"), invalid(build()))
        assertEquals(tr("请输入消息或添加附件。"), invalid(build(text = "   ")))
    }

    @Test
    fun blankConversationIdentifiersAreInvalid() {
        assertEquals(tr("缺少会话参数。"), invalid(build(text = "hi", account = " ")))
        assertEquals(tr("缺少会话参数。"), invalid(build(text = "hi", recipient = "")))
        assertEquals(tr("缺少会话参数。"), invalid(build(items = listOf(image("a")), recipient = " ")))
    }

    @Test
    fun textOnlyPlanIsASendTextCommandWithNoGenerationOrAccountExtras() {
        val plan = ready(build(text = "hello", clientIdFor = { 77L }, newOperationId = { "op-1" }, clock = { 1234L }))
        assertEquals(1, plan.total)
        assertEquals("hello", plan.text)
        assertNull(plan.imageGroupId)
        assertNull(plan.imageGroupCount)
        assertEquals(plan.textStep, plan.steps[0])
        assertTrue(plan.attachmentSteps.isEmpty())

        val step = plan.textStep!!
        assertEquals(0, step.index)
        assertEquals(ComposerStepKind.Text, step.kind)
        assertEquals(ComposerTransport.Call, step.transport)
        assertEquals("op-1", step.operationId)
        assertEquals(77L, step.clientId)
        assertEquals(1234L, step.createdAt)
        assertEquals("hello", step.body)
        assertNull(step.attachment)
        assertEquals(-1, step.attachmentIndex)
        assertNull(step.imageGroupId)

        val request = step.request
        assertEquals("send_text", request.getString("action"))
        assertEquals("op-1", request.getString("operation"))
        assertEquals("acct", request.getString("account"))
        assertEquals("peer", request.getString("recipient"))
        assertEquals("peer", request.getString("confirmed_recipient"))
        assertEquals("hello", request.getString("body"))
        assertEquals(77L, request.getLong("client_id"))
        assertEquals(1234L, request.getLong("created_at"))
        assertEquals(0, request.getJSONArray("mentions").length())
        assertFalse(request.getBoolean("mention_everyone"))
        assertFalse(request.has("generation"))
        assertFalse(request.has("quote"))
        assertFalse(request.has("image_group_id"))

        val payload = step.outboxPayload()
        assertEquals("send_text", payload.getString("action"))
        assertEquals("hello", payload.getString("body"))
    }

    @Test
    fun textComesFirstThenAttachmentsInDraftOrder() {
        val items = listOf(image("img1"), file("doc1"), image("img2"), video("vid1"))
        val seq = Seq()
        val plan = ready(
            build(
                text = "hello",
                items = items,
                clientIdFor = { seq.nextClient() },
                newOperationId = { seq.nextOp() },
                newGroupId = { "grp-1" },
                clock = { seq.now() },
            ),
        )

        assertEquals(5, plan.total)
        assertEquals(
            listOf(ComposerStepKind.Text, ComposerStepKind.Picture, ComposerStepKind.File, ComposerStepKind.Picture, ComposerStepKind.Video),
            plan.steps.map { it.kind },
        )
        assertEquals(
            listOf(ComposerTransport.Call, ComposerTransport.SendPicture, ComposerTransport.SendFile, ComposerTransport.SendPicture, ComposerTransport.SendVideo),
            plan.steps.map { it.transport },
        )
        assertEquals(listOf(0, 1, 2, 3, 4), plan.steps.map { it.index })
        assertEquals(listOf(-1, 0, 1, 2, 3), plan.steps.map { it.attachmentIndex })
        assertEquals(listOf("img1", "doc1", "img2", "vid1"), plan.attachments.map { it.id })
        assertEquals(plan.steps.drop(1), plan.attachmentSteps)
        assertEquals(5, plan.steps.map { it.operationId }.distinct().size)
        assertEquals(5, plan.steps.map { it.clientId }.distinct().size)
        assertEquals(listOf("op-1", "op-2", "op-3", "op-4", "op-5"), plan.steps.map { it.operationId })
        assertEquals(listOf(11L, 12L, 13L, 14L, 15L), plan.steps.map { it.clientId })
        assertEquals(listOf(1_700_000_001L, 1_700_000_002L, 1_700_000_003L, 1_700_000_004L, 1_700_000_005L), plan.steps.map { it.createdAt })
        assertEquals("hello", plan.text)
        assertEquals("hello", plan.steps[0].body)
        assertEquals("grp-1", plan.imageGroupId)
        assertEquals(3, plan.imageGroupCount)

        // Picture step: control JSON has no "action", no "body".
        val picture = plan.steps[1]
        assertEquals(ComposerStepKind.Picture, picture.kind)
        assertEquals(image("img1"), picture.attachment)
        assertEquals("img1", picture.attachment!!.id)
        assertFalse(picture.request.has("action"))
        assertEquals("op-2", picture.request.getString("operation"))
        assertEquals("acct", picture.request.getString("account"))
        assertEquals("peer", picture.request.getString("recipient"))
        assertEquals("peer", picture.request.getString("confirmed_recipient"))
        assertEquals(12L, picture.request.getLong("client_id"))
        assertEquals(1_700_000_002L, picture.request.getLong("created_at"))
        assertEquals("grp-1", picture.request.getString("image_group_id"))
        assertEquals(3, picture.request.getInt("image_group_count"))
        assertEquals("grp-1", picture.imageGroupId)
        assertEquals(3, picture.imageGroupCount)
        assertFalse(picture.request.has("seconds"))
        assertFalse(picture.request.has("name"))
        assertFalse(picture.request.has("body"))
        assertEquals(tr("[图片]"), picture.body)
        assertEquals(tr("[图片]"), picture.outboxPayload().getString("body"))
        assertFalse(picture.request.has("body"))

        // File step: name + no grouping at all.
        val doc = plan.steps[2]
        assertEquals(ComposerStepKind.File, doc.kind)
        assertEquals(ComposerTransport.SendFile, doc.transport)
        assertEquals("doc1.pdf", doc.request.getString("name"))
        assertFalse(doc.request.has("image_group_id"))
        assertFalse(doc.request.has("image_group_count"))
        assertNull(doc.imageGroupId)
        assertNull(doc.imageGroupCount)
        assertEquals(tr("[文件] ") + "doc1.pdf", doc.body)
        assertEquals(tr("[文件] ") + "doc1.pdf", doc.outboxPayload().getString("body"))

        // Video step: seconds + same group.
        val clip = plan.steps[4]
        assertEquals(ComposerStepKind.Video, clip.kind)
        assertEquals(8, clip.request.getInt("seconds"))
        assertEquals("grp-1", clip.request.getString("image_group_id"))
        assertEquals(3, clip.request.getInt("image_group_count"))
        assertEquals(tr("[视频]"), clip.outboxPayload().getString("body"))
    }

    @Test
    fun attachmentsOnlyNeedsNoTextStep() {
        val plan = ready(build(text = "   ", items = listOf(image("only")), newGroupId = { fail("single item must not request a group"); "unused" }))
        assertNull(plan.text)
        assertEquals(1, plan.total)
        assertNull(plan.textStep)
        assertEquals(ComposerStepKind.Picture, plan.steps[0].kind)
        assertEquals(0, plan.steps[0].attachmentIndex)
        assertNull(plan.imageGroupId)
        assertNull(plan.steps[0].request.optString("image_group_id").takeIf { it.isNotEmpty() })
        assertFalse(plan.steps[0].request.has("image_group_id"))
    }

    @Test
    fun twoOrMoreNonFileAttachmentsShareOneGroupIncludingMixedImageAndVideo() {
        val plan = ready(build(items = listOf(image("i1"), video("v1")), newGroupId = { "grp-mixed" }))
        assertEquals(2, plan.total)
        assertEquals("grp-mixed", plan.imageGroupId)
        assertEquals(2, plan.imageGroupCount)
        for (step in plan.steps) {
            assertEquals("grp-mixed", step.request.getString("image_group_id"))
            assertEquals(2, step.request.getInt("image_group_count"))
            assertEquals("grp-mixed", step.imageGroupId)
            assertEquals(2, step.imageGroupCount)
        }
        assertEquals(listOf("i1", "v1"), plan.attachments.map { it.id })
    }

    @Test
    fun filesAreExcludedFromGroupingCount() {
        val plan = ready(build(items = listOf(file("f1"), file("f2")), newGroupId = { fail("files must not request a group"); "unused" }))
        assertEquals(2, plan.total)
        assertNull(plan.imageGroupId)
        assertNull(plan.imageGroupCount)
        for (step in plan.steps) {
            assertNull(step.imageGroupId)
            assertNull(step.imageGroupCount)
            assertFalse(step.request.has("image_group_id"))
            assertFalse(step.request.has("image_group_count"))
        }
    }

    @Test
    fun videoWithoutDurationIsInvalid() {
        assertEquals(tr("无法读取视频时长。"), invalid(build(items = listOf(video("v1", seconds = null)))))
    }

    @Test
    fun videoSecondsAreValidatedThroughMediaSendRequests() {
        assertTrue(build(items = listOf(video("v1", seconds = 120))) is ComposerPlanResult.Ready)
        assertEquals(tr("视频时长需在 1..120 秒。"), invalid(build(items = listOf(video("v1", seconds = 0)))))
        assertTrue(invalid(build(items = listOf(video("v1", seconds = 121)))).isNotBlank())
    }

    @Test
    fun invalidFileNamesAreRejected() {
        assertFalse(MediaSendRequests.validName("a/b.txt"))
        assertEquals(tr("文件名不受支持。"), invalid(build(items = listOf(file("f1", name = "a/b.txt")))))
        assertEquals(tr("文件名不受支持。"), invalid(build(items = listOf(file("f1", name = "bad.txt\n")))))
        // A bad file stops the whole plan: no partial plan leaks out.
        assertTrue(build(items = listOf(file("ok"), file("bad", name = ".."))) is ComposerPlanResult.Invalid)
    }

    @Test
    fun textIsLimitedTo4096Utf8BytesAndNoNul() {
        assertTrue(build(text = "a".repeat(4096)) is ComposerPlanResult.Ready)
        assertEquals(
            tr("文字不能为空，且 UTF-8 长度不能超过 4096 字节。"),
            invalid(build(text = "a".repeat(4097))),
        )
        // 1366 CJK characters = 4098 bytes.
        assertEquals(
            tr("文字不能为空，且 UTF-8 长度不能超过 4096 字节。"),
            invalid(build(text = "中".repeat(1366))),
        )
        assertEquals(
            tr("文字不能为空，且 UTF-8 长度不能超过 4096 字节。"),
            invalid(build(text = "a\u0000b")),
        )
    }

    @Test
    fun clientIdOutOfRangeIsInvalid() {
        assertEquals(tr("无法生成消息标识。"), invalid(build(text = "hi", clientIdFor = { 0L })))
        assertEquals(tr("无法生成消息标识。"), invalid(build(text = "hi", clientIdFor = { 0x1_0000_0000L })))
        assertTrue(build(text = "hi", clientIdFor = { 0xFFFF_FFFFL }) is ComposerPlanResult.Ready)
        assertEquals(tr("无法生成消息标识。"), invalid(build(items = listOf(image("a")), clientIdFor = { -1L })))
    }

    @Test
    fun blankOperationIdIsInvalid() {
        assertEquals(tr("缺少操作标识。"), invalid(build(text = "hi", newOperationId = { " " })))
        assertEquals(tr("缺少操作标识。"), invalid(build(items = listOf(image("a")), newOperationId = { "" })))
    }

    @Test
    fun textQuoteIsCopiedToTheTextStepAndBlocksMediaQuote() {
        val quote = JSONObject().put("server_id", 11L).put("created_at", 1700000000L).put("body", "quoted")
        val plan = ready(
            build(
                text = "reply",
                items = listOf(image("i1")),
                textQuote = quote,
                mediaQuote = ComposerMediaQuote("12345", 1700000000L),
            ),
        )
        val textRequest = plan.textStep!!.request
        assertEquals(11L, textRequest.getJSONObject("quote").getLong("server_id"))
        assertEquals("quoted", textRequest.getJSONObject("quote").getString("body"))
        assertFalse(plan.steps[1].request.has("quote_server_id"))
        assertFalse(plan.steps[1].request.has("quote_created_at"))
    }

    @Test
    fun mediaQuoteOnlyGoesToTheFirstNonFileAttachmentWhenThereIsNoText() {
        val plan = ready(
            build(
                text = "  ",
                items = listOf(file("f1"), image("i1"), video("v1"), image("i2")),
                mediaQuote = ComposerMediaQuote("12345", 1700000000L),
            ),
        )
        val fileStep = plan.steps[0]
        val firstImage = plan.steps[1]
        val videoStep = plan.steps[2]
        val secondImage = plan.steps[3]
        assertFalse(fileStep.request.has("quote_server_id"))
        assertEquals("12345", firstImage.request.getString("quote_server_id"))
        assertEquals(1700000000L, firstImage.request.getLong("quote_created_at"))
        assertFalse(videoStep.request.has("quote_server_id"))
        assertFalse(secondImage.request.has("quote_server_id"))
    }

    @Test
    fun mediaQuoteWithTextPresentIsIgnoredBecauseTheTextStepCarriesTheQuote() {
        val plan = ready(
            build(
                text = "hi",
                items = listOf(image("i1")),
                mediaQuote = ComposerMediaQuote("12345", 1700000000L),
            ),
        )
        assertFalse(plan.steps[1].request.has("quote_server_id"))
    }

    @Test
    fun outboxPayloadIsADefensiveCopyWithBodyForMedia() {
        val plan = ready(build(text = "hi", items = listOf(image("i1"))))
        val picture = plan.steps[1]
        val payload = picture.outboxPayload()
        assertEquals(tr("[图片]"), payload.getString("body"))
        assertEquals(picture.request.getString("operation"), payload.getString("operation"))
        payload.put("body", "mutated")
        assertEquals(tr("[图片]"), picture.outboxPayload().getString("body"))
        assertFalse(picture.request.has("body"))
    }

    @Test
    fun oversizedControlJsonIsRejectedBeforeAnyRequestIsReturned() {
        val hugeAccount = "a".repeat(2000)
        val hugeRecipient = "b".repeat(2100)
        assertEquals(
            tr("消息头过长，无法发送。"),
            invalid(build(items = listOf(file("f1")), account = hugeAccount, recipient = hugeRecipient)),
        )
    }

    @Test
    fun defaultOperationAndGroupIdsAreNonBlankAndDistinct() {
        fun buildWithDefaults() = ready(
            ComposerSendPlanner.build(
                account = "acct",
                recipient = "peer",
                text = "hi",
                draft = ComposerDraft(items = listOf(image("i1"), image("i2"))),
                clientIdFor = { 42L },
            ),
        )
        val first = buildWithDefaults()
        val second = buildWithDefaults()
        assertEquals(3, first.total)
        assertTrue(first.steps.all { it.operationId.isNotBlank() })
        assertEquals(3, first.steps.map { it.operationId }.distinct().size)
        assertTrue(first.imageGroupId!!.isNotBlank())
        assertTrue(first.imageGroupId != second.imageGroupId)
        assertTrue(first.steps.map { it.operationId }.intersect(second.steps.map { it.operationId }.toSet()).isEmpty())
    }
}
