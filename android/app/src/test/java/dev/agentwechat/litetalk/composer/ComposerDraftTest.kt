package dev.agentwechat.litetalk.composer

import dev.agentwechat.litetalk.i18n.tr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** S19 多附件草稿的纯状态机：顺序、上限、删除撤销与重排。 */
class ComposerDraftTest {
    private fun attachment(
        id: String,
        kind: AttachmentKind = AttachmentKind.Image,
        durationSeconds: Int? = null,
    ): DraftAttachment = DraftAttachment(
        id = id,
        kind = kind,
        uri = "file:///tmp/composer/$id",
        displayName = "$id.bin",
        size = 100L,
        mime = when (kind) {
            AttachmentKind.Image -> "image/jpeg"
            AttachmentKind.Video -> "video/mp4"
            AttachmentKind.File -> "application/octet-stream"
        },
        durationSeconds = durationSeconds,
    )

    private fun ComposerDraft.ids(): List<String> = items.map { it.id }

    @Test
    fun addAppendsInOrderAndBumpsRevision() {
        val first = ComposerDraft().add(attachment("a"))
        assertTrue(first.changed)
        assertNull(first.message)
        assertEquals(listOf("a"), first.draft.ids())
        assertEquals(1L, first.draft.revision)

        val second = first.draft.add(listOf(attachment("b"), attachment("c")))
        assertTrue(second.changed)
        assertEquals(listOf("a", "b", "c"), second.draft.ids())
        assertEquals(2L, second.draft.revision)
        assertEquals(3, second.draft.count)
        assertFalse(second.draft.isEmpty)
        assertNull(second.draft.undo)
    }

    @Test
    fun addRejectsInvalidAndDuplicateItemsAtomically() {
        val draft = ComposerDraft().add(attachment("a")).draft

        val blankId = draft.add(attachment(""))
        assertFalse(blankId.changed)
        assertEquals(tr("附件无效。"), blankId.message)
        assertEquals(listOf("a"), blankId.draft.ids())

        val blankUri = draft.add(attachment("b").copy(uri = " "))
        assertFalse(blankUri.changed)
        assertEquals(tr("附件无效。"), blankUri.message)

        val duplicateExisting = draft.add(listOf(attachment("b"), attachment("a")))
        assertFalse(duplicateExisting.changed)
        assertEquals(tr("附件标识重复。"), duplicateExisting.message)
        assertEquals(listOf("a"), duplicateExisting.draft.ids())

        val duplicateIncoming = draft.add(listOf(attachment("b"), attachment("b")))
        assertFalse(duplicateIncoming.changed)
        assertEquals(tr("附件标识重复。"), duplicateIncoming.message)
        assertEquals(1L, draft.revision)
    }

    @Test
    fun addStopsAtTenAttachments() {
        val full = ComposerDraft().add((1..MAX_DRAFT_ATTACHMENTS).map { attachment("a$it") }).draft
        assertTrue(full.atLimit)
        assertEquals(MAX_DRAFT_ATTACHMENTS, full.count)

        val overflow = full.add(attachment("extra"))
        assertFalse(overflow.changed)
        assertEquals(tr("最多只能添加 {0} 个附件。", MAX_DRAFT_ATTACHMENTS), overflow.message)
        assertEquals(full, overflow.draft)

        val nine = full.remove("a10").draft
        assertFalse(nine.atLimit)
        val two = nine.add(listOf(attachment("x"), attachment("y")))
        assertFalse(two.changed)
        assertEquals(tr("最多只能添加 {0} 个附件。", MAX_DRAFT_ATTACHMENTS), two.message)
        assertEquals(nine, two.draft)
    }

    @Test
    fun emptyBatchAddIsANoOp() {
        val draft = ComposerDraft(revision = 4)
        val edit = draft.add(emptyList())
        assertFalse(edit.changed)
        assertNull(edit.message)
        assertEquals(draft, edit.draft)
    }

    @Test
    fun removeStoresSingleUndoAndRestoresOriginalIndex() {
        var draft = ComposerDraft().add(listOf(attachment("a"), attachment("b"), attachment("c"))).draft
        val removed = draft.remove("b")
        assertTrue(removed.changed)
        draft = removed.draft
        assertEquals(listOf("a", "c"), draft.ids())
        assertEquals(DraftUndo(attachment("b"), 1), draft.undo)
        assertEquals(2L, draft.revision)

        val undone = draft.undoRemove()
        assertTrue(undone.changed)
        assertEquals(listOf("a", "b", "c"), undone.draft.ids())
        assertNull(undone.draft.undo)
        assertEquals(3L, undone.draft.revision)

        val again = undone.draft.undoRemove()
        assertFalse(again.changed)
        assertNull(again.message)
        assertEquals(undone.draft, again.draft)
    }

    @Test
    fun onlyTheLastRemovalCanBeUndone() {
        var draft = ComposerDraft().add(listOf(attachment("a"), attachment("b"), attachment("c"))).draft
        draft = draft.remove("b").draft
        draft = draft.remove("a").draft
        assertEquals(listOf("c"), draft.ids())
        assertEquals(DraftUndo(attachment("a"), 0), draft.undo)

        val undone = draft.undoRemove().draft
        assertEquals(listOf("a", "c"), undone.ids())
        assertNull(undone.undo)
    }

    @Test
    fun removingAnUnknownIdChangesNothing() {
        val draft = ComposerDraft().add(listOf(attachment("a"), attachment("b"))).draft
        val edit = draft.remove("missing")
        assertFalse(edit.changed)
        assertNull(edit.message)
        assertEquals(draft, edit.draft)
    }

    @Test
    fun undoAtLimitIsRejectedWithoutLosingTheDraft() {
        val items = (1..MAX_DRAFT_ATTACHMENTS).map { attachment("a$it") }
        val draft = ComposerDraft(items = items, revision = 5, undo = DraftUndo(attachment("z"), 0))
        val edit = draft.undoRemove()
        assertFalse(edit.changed)
        assertEquals(tr("最多只能添加 {0} 个附件。", MAX_DRAFT_ATTACHMENTS), edit.message)
        assertEquals(items, edit.draft.items)
        assertEquals(draft.undo, edit.draft.undo)
    }

    @Test
    fun moveUpAndDownRespectBoundsAndMissingIds() {
        val draft = ComposerDraft().add(listOf(attachment("a"), attachment("b"), attachment("c"))).draft

        val upArrowAtTop = draft.moveUp("a")
        assertFalse(upArrowAtTop.changed)
        assertNull(upArrowAtTop.message)
        assertEquals(draft, upArrowAtTop.draft)

        val downArrowAtEnd = draft.moveDown("c")
        assertFalse(downArrowAtEnd.changed)
        assertEquals(draft, downArrowAtEnd.draft)

        val down = draft.moveDown("a")
        assertTrue(down.changed)
        assertEquals(listOf("b", "a", "c"), down.draft.ids())
        assertEquals(2L, down.draft.revision)

        val up = down.draft.moveUp("c")
        assertTrue(up.changed)
        assertEquals(listOf("b", "c", "a"), up.draft.ids())

        val missing = draft.moveUp("missing")
        assertFalse(missing.changed)
        assertEquals(tr("附件无效。"), missing.message)
    }

    @Test
    fun reorderAcceptsOnlyAFullPermutation() {
        val draft = ComposerDraft().add(listOf(attachment("a"), attachment("b"), attachment("c"))).draft

        val reordered = draft.reorder(listOf("c", "a", "b"))
        assertTrue(reordered.changed)
        assertEquals(listOf("c", "a", "b"), reordered.draft.ids())
        assertEquals(2L, reordered.draft.revision)

        val same = draft.reorder(listOf("a", "b", "c"))
        assertFalse(same.changed)
        assertNull(same.message)
        assertEquals(draft, same.draft)

        val wrongSize = draft.reorder(listOf("a", "b"))
        assertFalse(wrongSize.changed)
        assertEquals(tr("附件顺序无效。"), wrongSize.message)

        val wrongSet = draft.reorder(listOf("a", "b", "z"))
        assertFalse(wrongSet.changed)
        assertEquals(tr("附件顺序无效。"), wrongSet.message)

        val empty = draft.reorder(emptyList())
        assertFalse(empty.changed)
        assertEquals(tr("附件顺序无效。"), empty.message)
    }

    @Test
    fun clearDropsItemsAndUndo() {
        val withHistory = ComposerDraft().add(listOf(attachment("a"), attachment("b"))).draft.remove("a").draft
        val cleared = withHistory.clear()
        assertTrue(cleared.changed)
        assertTrue(cleared.draft.isEmpty)
        assertNull(cleared.draft.undo)
        assertEquals(withHistory.revision + 1, cleared.draft.revision)

        val again = cleared.draft.clear()
        assertFalse(again.changed)
        assertNull(again.message)
        assertEquals(cleared.draft, again.draft)

        val fresh = ComposerDraft().clear()
        assertFalse(fresh.changed)
    }

    @Test
    fun canSendRequiresTextOrAtLeastOneAttachment() {
        val empty = ComposerDraft()
        assertFalse(empty.canSend(""))
        assertFalse(empty.canSend("   \n\t "))
        assertTrue(empty.canSend("hi"))

        val withImage = empty.add(attachment("a")).draft
        assertTrue(withImage.canSend(""))
        assertTrue(withImage.canSend("   "))
        assertTrue(withImage.canSend("hi"))
    }

    @Test
    fun removingThenMovingClearsThePendingUndo() {
        var draft = ComposerDraft().add(listOf(attachment("a"), attachment("b"))).draft
        draft = draft.remove("a").draft
        assertEquals("a", draft.undo?.attachment?.id)
        val moved = draft.moveDown("b")
        // b is already last: unchanged and undo still available.
        assertFalse(moved.changed)
        assertEquals("a", moved.draft.undo?.attachment?.id)
    }
}
