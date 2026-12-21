package dev.agentwechat.litetalk.composer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 逐项发送编排：回执分类、首个失败即停、确认后的草稿回收。 */
class ComposerBatchTest {
    private fun image(id: String) =
        DraftAttachment(id, AttachmentKind.Image, "file:///tmp/$id", "$id.jpg", 100L, "image/jpeg")

    private fun buildPlan(text: String = "hello", items: List<DraftAttachment> = listOf(image("a"), image("b"))): ComposerSendPlan {
        var op = 0
        var client = 0L
        val result = ComposerSendPlanner.build(
            account = "acct",
            recipient = "peer",
            text = text,
            draft = ComposerDraft(items = items),
            clientIdFor = { ++client },
            newOperationId = { "op-${++op}" },
            newGroupId = { "grp" },
            clock = { 1_700_000_000L },
        )
        return (result as ComposerPlanResult.Ready).plan
    }

    @Test
    fun receiptKindsMirrorMediaSendRequests() {
        assertEquals(ComposerReceipt.Accepted, composerReceipt("accepted"))
        assertEquals(ComposerReceipt.Rejected, composerReceipt("rejected"))
        assertEquals(ComposerReceipt.NotSubmitted, composerReceipt("not_submitted"))
        assertEquals(ComposerReceipt.NotSubmitted, composerReceipt("error"))
        assertEquals(ComposerReceipt.NeedsReview, composerReceipt("needs_review"))
        assertEquals(ComposerReceipt.NeedsReview, composerReceipt(null))
        assertEquals(ComposerReceipt.NeedsReview, composerReceipt("something_new"))
        assertEquals(ComposerReceipt.NeedsReview, composerReceipt(""))
        assertEquals(ComposerReceipt.NeedsReview, composerReceipt("ACCEPTED"))
    }

    @Test
    fun everyAcceptedStepCompletesTheBatch() = runBlocking {
        val plan = buildPlan()
        assertEquals(3, plan.total)
        val seen = ArrayList<ComposerSendStep>()
        val result = runComposerBatch(plan) { step ->
            seen += step
            "accepted"
        }
        assertEquals(plan.steps, seen)
        assertEquals(3, result.total)
        assertEquals(3, result.confirmed)
        assertNull(result.stop)
        assertTrue(result.complete)
        assertEquals(0, result.remaining)
        assertTrue(result.textAccepted)
        assertEquals(listOf("a", "b"), result.acceptedAttachmentIds)
    }

    @Test
    fun attachmentsOnlyBatchAcceptsWithoutTextAccepted() = runBlocking {
        val plan = buildPlan(text = "", items = listOf(image("a")))
        val result = runComposerBatch(plan) { "accepted" }
        assertEquals(1, result.confirmed)
        assertTrue(result.complete)
        assertFalse(result.textAccepted)
        assertEquals(listOf("a"), result.acceptedAttachmentIds)
    }

    @Test
    fun rejectedFirstStepStopsWithoutTryingFurtherSteps() = runBlocking {
        val plan = buildPlan()
        val seen = ArrayList<ComposerStepKind>()
        val result = runComposerBatch(plan) { step ->
            seen += step.kind
            "rejected"
        }
        assertEquals(listOf(ComposerStepKind.Text), seen)
        assertEquals(0, result.confirmed)
        assertEquals(ComposerBatchStop.Rejected, result.stop)
        assertFalse(result.complete)
        assertEquals(3, result.remaining)
        assertFalse(result.textAccepted)
        assertTrue(result.acceptedAttachmentIds.isEmpty())
    }

    @Test
    fun failureAfterTheTextStepStopsAndKeepsUnacceptedAttachments() = runBlocking {
        val plan = buildPlan()
        val seen = ArrayList<ComposerStepKind>()
        val result = runComposerBatch(plan) { step ->
            seen += step.kind
            if (step.index == 1) "rejected" else "accepted"
        }
        assertEquals(listOf(ComposerStepKind.Text, ComposerStepKind.Picture), seen)
        assertEquals(1, result.confirmed)
        assertEquals(ComposerBatchStop.Rejected, result.stop)
        assertTrue(result.textAccepted)
        assertTrue(result.acceptedAttachmentIds.isEmpty())
        assertEquals(2, result.remaining)

        val draft = ComposerDraft(items = plan.attachments, revision = 4)
        val remaining = applyComposerBatchResult(draft, result)
        assertEquals(draft, remaining)
        assertEquals(listOf("a", "b"), remaining.items.map { it.id })
    }

    @Test
    fun notSubmittedNeedsReviewAndErrorAllStopTheBatch() = runBlocking {
        val plan = buildPlan(items = listOf(image("a")))
        for ((kind, expected) in listOf(
            "not_submitted" to ComposerBatchStop.NotSubmitted,
            "error" to ComposerBatchStop.NotSubmitted,
            "needs_review" to ComposerBatchStop.NeedsReview,
            null to ComposerBatchStop.NeedsReview,
            "wat" to ComposerBatchStop.NeedsReview,
        )) {
            var calls = 0
            val result = runComposerBatch(plan) {
                calls += 1
                kind
            }
            assertEquals("calls for $kind", 1, calls)
            assertEquals("stop for $kind", expected, result.stop)
            assertEquals(0, result.confirmed)
            assertFalse(result.complete)
            assertFalse(result.textAccepted)
        }
    }

    @Test
    fun aThrownDispatchErrorIsNeedsReviewAndIsNeverRetried() = runBlocking {
        val plan = buildPlan()
        var calls = 0
        val result = runComposerBatch(plan) {
            calls += 1
            if (it.index == 0) "accepted" else error("transport exploded")
        }
        assertEquals(2, calls)
        assertEquals(1, result.confirmed)
        assertEquals(ComposerBatchStop.NeedsReview, result.stop)
        assertTrue(result.textAccepted)
        assertTrue(result.acceptedAttachmentIds.isEmpty())
        assertEquals(2, result.remaining)
    }

    @Test
    fun cancellationIsRethrownRatherThanTreatedAsNeedsReview() = runBlocking {
        val plan = buildPlan()
        var calls = 0
        try {
            runComposerBatch(plan) {
                calls += 1
                throw CancellationException("cancelled")
            }
            throw AssertionError("expected CancellationException")
        } catch (error: CancellationException) {
            assertEquals("cancelled", error.message)
        }
        assertEquals(1, calls)
    }

    @Test
    fun canContinueIsCheckedBeforeEveryStep() = runBlocking {
        val plan = buildPlan()
        var allow = true
        val seen = ArrayList<Int>()
        val result = runComposerBatch(plan, canContinue = { allow }) { step ->
            seen += step.index
            allow = false
            "accepted"
        }
        assertEquals(listOf(0), seen)
        assertEquals(1, result.confirmed)
        assertEquals(ComposerBatchStop.Interrupted, result.stop)
        assertTrue(result.textAccepted)
        assertTrue(result.acceptedAttachmentIds.isEmpty())
        assertEquals(2, result.remaining)
    }

    @Test
    fun canContinueFalseBeforeFirstStepStopsEverything() = runBlocking {
        val plan = buildPlan()
        var calls = 0
        val result = runComposerBatch(plan, canContinue = { false }) {
            calls += 1
            "accepted"
        }
        assertEquals(0, calls)
        assertEquals(0, result.confirmed)
        assertEquals(ComposerBatchStop.Interrupted, result.stop)
        assertFalse(result.complete)
    }

    @Test
    fun applyResultRemovesOnlyAcceptedAttachmentsAndClearsUndo() {
        val draft = ComposerDraft(
            items = listOf(image("a"), image("b"), image("c")),
            revision = 7,
            undo = DraftUndo(image("gone"), 0),
        )
        val result = ComposerBatchResult(
            total = 3,
            confirmed = 2,
            stop = ComposerBatchStop.NeedsReview,
            textAccepted = true,
            acceptedAttachmentIds = listOf("b", "missing"),
        )
        val next = applyComposerBatchResult(draft, result)
        assertEquals(listOf("a", "c"), next.items.map { it.id })
        assertEquals(8L, next.revision)
        assertNull(next.undo)

        // Re-applying the same result is a no-op.
        assertSame(next, applyComposerBatchResult(next, result))
    }

    @Test
    fun applyResultWithoutAcceptedAttachmentsReturnsTheSameDraft() {
        val draft = ComposerDraft(items = listOf(image("a")), revision = 3)
        val textOnly = ComposerBatchResult(total = 1, confirmed = 1, textAccepted = true)
        assertSame(draft, applyComposerBatchResult(draft, textOnly))
        val rejected = ComposerBatchResult(total = 1, confirmed = 0, stop = ComposerBatchStop.Rejected)
        assertSame(draft, applyComposerBatchResult(draft, rejected))
    }

    @Test
    fun fullSuccessClearsAllAttachmentsAfterTheTextWasAccepted() = runBlocking {
        val plan = buildPlan()
        val draft = ComposerDraft(items = plan.attachments, revision = 2, undo = DraftUndo(image("gone"), 0))
        val result = runComposerBatch(plan) { "accepted" }
        assertTrue(result.complete)
        val next = applyComposerBatchResult(draft, result)
        assertTrue(next.isEmpty)
        assertEquals(3L, next.revision)
        assertNull(next.undo)
        assertEquals("hello", plan.text)
        assertTrue(result.textAccepted)
    }

    @Test
    fun partialAcceptedAttachmentsAreRemovedInDraftOrder() = runBlocking {
        val plan = buildPlan(text = "", items = listOf(image("a"), image("b"), image("c")))
        val result = runComposerBatch(plan) { step ->
            if (step.index == 2) "rejected" else "accepted"
        }
        assertEquals(2, result.confirmed)
        assertEquals(listOf("a", "b"), result.acceptedAttachmentIds)
        assertEquals(ComposerBatchStop.Rejected, result.stop)
        val draft = ComposerDraft(items = plan.attachments, revision = 1)
        val next = applyComposerBatchResult(draft, result)
        assertEquals(listOf("c"), next.items.map { it.id })
        assertEquals(2L, next.revision)
    }
}
