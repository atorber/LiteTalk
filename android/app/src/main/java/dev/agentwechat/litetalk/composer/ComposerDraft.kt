package dev.agentwechat.litetalk.composer

import dev.agentwechat.litetalk.i18n.tr

internal const val MAX_DRAFT_ATTACHMENTS = 10

/** 上一次删除的附件，用于「撤销删除」；不随草稿持久化。 */
internal data class DraftUndo(val attachment: DraftAttachment, val index: Int)

/**
 * 不可变的多附件草稿状态（S19）。只保存附件列表与文字无关的元数据；
 * 文字草稿仍然由 ChatScreen 的现有草稿通道保存，通过 [canSend] 共同决定能否发送。
 *
 * 每次真正改变附件的操作都会让 [revision] 自增，供接线方判断发送后是否被用户改过。
 * [undo] 只保留最近一次删除。
 */
internal data class ComposerDraft(
    val items: List<DraftAttachment> = emptyList(),
    val revision: Long = 0L,
    val undo: DraftUndo? = null,
) {
    val count: Int get() = items.size
    val isEmpty: Boolean get() = items.isEmpty()
    val atLimit: Boolean get() = items.size >= MAX_DRAFT_ATTACHMENTS

    /** 文本可以空，但至少要有文字或一个附件。 */
    fun canSend(text: String): Boolean = text.isNotBlank() || items.isNotEmpty()

    fun attachment(id: String): DraftAttachment? = items.firstOrNull { it.id == id }

    fun indexOf(id: String): Int = items.indexOfFirst { it.id == id }

    fun add(attachment: DraftAttachment): DraftEdit = add(listOf(attachment))

    /** 追加到末尾并保持给定顺序；整批要么全部加入，要么一条都不加。 */
    fun add(incoming: List<DraftAttachment>): DraftEdit {
        if (incoming.isEmpty()) return DraftEdit(this, false)
        if (incoming.any { it.id.isBlank() || it.uri.isBlank() }) return DraftEdit(this, false, tr("附件无效。"))
        val incomingIds = incoming.map { it.id }
        if (incomingIds.toSet().size != incomingIds.size) return DraftEdit(this, false, tr("附件标识重复。"))
        val existing = items.map { it.id }.toSet()
        if (incomingIds.any { it in existing }) return DraftEdit(this, false, tr("附件标识重复。"))
        if (items.size + incoming.size > MAX_DRAFT_ATTACHMENTS) {
            return DraftEdit(this, false, tr("最多只能添加 {0} 个附件。", MAX_DRAFT_ATTACHMENTS))
        }
        return DraftEdit(copy(items = items + incoming, revision = revision + 1, undo = null), true)
    }

    fun remove(id: String): DraftEdit {
        val index = indexOf(id)
        if (index < 0) return DraftEdit(this, false)
        val removed = items[index]
        val next = items.toMutableList().apply { removeAt(index) }
        return DraftEdit(copy(items = next, revision = revision + 1, undo = DraftUndo(removed, index)), true)
    }

    /** 把最近一次删除的附件事放回原来的位置。 */
    fun undoRemove(): DraftEdit {
        val pending = undo ?: return DraftEdit(this, false)
        if (items.any { it.id == pending.attachment.id }) return DraftEdit(copy(undo = null), false)
        if (items.size >= MAX_DRAFT_ATTACHMENTS) {
            return DraftEdit(this, false, tr("最多只能添加 {0} 个附件。", MAX_DRAFT_ATTACHMENTS))
        }
        val target = pending.index.coerceIn(0, items.size)
        val next = items.toMutableList().apply { add(target, pending.attachment) }
        return DraftEdit(copy(items = next, revision = revision + 1, undo = null), true)
    }

    fun moveUp(id: String): DraftEdit = move(id, -1)

    fun moveDown(id: String): DraftEdit = move(id, 1)

    private fun move(id: String, delta: Int): DraftEdit {
        val index = indexOf(id)
        if (index < 0) return DraftEdit(this, false, tr("附件无效。"))
        val target = index + delta
        if (target !in items.indices) return DraftEdit(this, false)
        val next = items.toMutableList()
        val moved = next.removeAt(index)
        next.add(target, moved)
        return DraftEdit(copy(items = next, revision = revision + 1, undo = null), true)
    }

    /** 完整的新顺序必须是当前附件的排列；[ids] 为空时等同于清空。 */
    fun reorder(ids: List<String>): DraftEdit {
        if (ids.isEmpty() && items.isNotEmpty()) return DraftEdit(this, false, tr("附件顺序无效。"))
        if (ids.size != items.size) return DraftEdit(this, false, tr("附件顺序无效。"))
        val currentIds = items.map { it.id }
        if (ids.toSet() != currentIds.toSet()) return DraftEdit(this, false, tr("附件顺序无效。"))
        val byId = items.associateBy { it.id }
        val next = ids.mapNotNull { byId[it] }
        if (next == items) return DraftEdit(this, false)
        return DraftEdit(copy(items = next, revision = revision + 1, undo = null), true)
    }

    fun clear(): DraftEdit {
        if (items.isEmpty() && undo == null) return DraftEdit(this, false)
        return DraftEdit(ComposerDraft(revision = revision + 1), true)
    }
}

/** 一次草稿操作的结果：新状态、是否真的改了、以及给用户看的错误提示（如有）。 */
internal data class DraftEdit(
    val draft: ComposerDraft,
    val changed: Boolean,
    val message: String? = null,
)