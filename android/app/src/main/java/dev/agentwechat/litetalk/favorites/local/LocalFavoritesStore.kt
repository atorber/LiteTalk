package dev.agentwechat.litetalk.favorites.local

import android.content.Context
import dev.agentwechat.litetalk.favorites.FavoriteNoteRules
import dev.agentwechat.litetalk.favorites.FavoriteWrites
import dev.agentwechat.litetalk.i18n.tr
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

/** Storage seam for the on-device favorites library. Tests use an in-memory implementation. */
internal interface LocalFavoritesPersistence {
    fun read(account: String): String?
    fun write(account: String, value: String)
}

/** Durable journal for a publish that has left the device but whose receipt is unknown. */
internal interface LocalPublishJournal {
    fun read(account: String): String?
    fun write(account: String, value: String?)
}

internal fun localAccountDigest(account: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(account.toByteArray(StandardCharsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/** Account isolation is by SHA-256 of the account, never by a shared preference file. */
internal class SharedPreferencesLocalFavoritesPersistence(context: Context) : LocalFavoritesPersistence {
    private val appContext = context.applicationContext

    override fun read(account: String): String? = preference(account).getString(KEY, null)

    override fun write(account: String, value: String) {
        val committed = preference(account).edit().putString(KEY, value).commit()
        check(committed) { tr("无法保存本机收藏") }
    }

    private fun preference(account: String) = appContext.getSharedPreferences(
        PREFS_PREFIX + localAccountDigest(account),
        Context.MODE_PRIVATE,
    )

    companion object {
        const val PREFS_PREFIX = "local-favorites-"
        const val KEY = "snapshot"
    }
}

internal class SharedPreferencesLocalPublishJournal(context: Context) : LocalPublishJournal {
    private val appContext = context.applicationContext

    override fun read(account: String): String? = preference(account).getString(KEY, null)

    override fun write(account: String, value: String?) {
        val editor = preference(account).edit()
        if (value == null) editor.remove(KEY) else editor.putString(KEY, value)
        check(editor.commit()) { tr("无法保存发布状态") }
    }

    private fun preference(account: String) = appContext.getSharedPreferences(
        PREFS_PREFIX + localAccountDigest(account),
        Context.MODE_PRIVATE,
    )

    companion object {
        const val PREFS_PREFIX = "local-favorites-publish-"
        const val KEY = "pending"
    }
}

/**
 * Account-scoped local favorites + note drafts. Every mutation is written through
 * [LocalFavoritesPersistence] immediately, so constructing a new store on the same persistence
 * recovers the state after a restart. Nothing here talks to the network or the cloud.
 */
internal class LocalFavoritesStore(
    val account: String,
    private val persistence: LocalFavoritesPersistence,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    var favorites: List<LocalFavorite> = emptyList()
        private set
    var notes: List<LocalNoteDraft> = emptyList()
        private set

    /** Non-null when a stored snapshot could not be decoded; mutations are refused to protect it. */
    var loadProblem: String? = null
        private set

    init {
        require(account.isNotBlank()) { tr("账号不可用") }
        reload()
    }

    fun reload() {
        val raw = persistence.read(account)
        if (raw == null) {
            favorites = emptyList()
            notes = emptyList()
            loadProblem = null
            return
        }
        try {
            val snapshot = LocalFavoritesCodec.decode(account, raw)
            favorites = snapshot.favorites
            notes = snapshot.notes
            loadProblem = null
        } catch (error: IllegalArgumentException) {
            favorites = emptyList()
            notes = emptyList()
            loadProblem = error.message ?: tr("本机收藏数据无法读取")
        }
    }

    fun favorite(id: String): LocalFavorite? = favorites.firstOrNull { it.id == id }

    fun note(id: String): LocalNoteDraft? = notes.firstOrNull { it.id == id }

    fun addText(title: String, text: String): LocalFavorite {
        ensureWritable()
        val cleanTitle = cleanTitle(title)
        val cleanText = cleanText(text)
        require(cleanText.toByteArray(StandardCharsets.UTF_8).size <= MAX_LOCAL_TEXT_BYTES) { tr("文字最多 32 KiB") }
        val now = clock()
        val item = LocalFavorite(
            id = freshId(),
            kind = LocalFavoriteKind.TEXT,
            title = cleanTitle,
            text = cleanText,
            revision = freshId(),
            createdAt = now,
            updatedAt = now,
        )
        save(favorites + item, notes)
        return item
    }

    fun addLink(title: String, address: String): LocalFavorite {
        ensureWritable()
        val cleanTitle = cleanTitle(title)
        val cleanAddress = address.trim()
        val problem = FavoriteWrites.linkProblem(cleanTitle, cleanAddress)
        require(problem == null) { problem ?: tr("网址无效") }
        val now = clock()
        val item = LocalFavorite(
            id = freshId(),
            kind = LocalFavoriteKind.LINK,
            title = cleanTitle,
            address = cleanAddress,
            revision = freshId(),
            createdAt = now,
            updatedAt = now,
        )
        save(favorites + item, notes)
        return item
    }

    /**
     * Adds a local chat record. When any external link is present the caller must pass
     * [externalLinksConfirmed] = true after showing the confirmation; otherwise this throws.
     */
    fun addChatRecord(
        title: String,
        document: ChatRecordDocument,
        externalLinksConfirmed: Boolean = false,
    ): LocalFavorite {
        ensureWritable()
        val cleanTitle = cleanTitle(title)
        require(document.entries.isNotEmpty()) { tr("请选择要收藏的消息") }
        require(!ChatRecordFavorites.needsExternalLinkConfirmation(document) || externalLinksConfirmed) {
            ChatRecordFavorites.externalLinkPrompt(document) ?: tr("请确认记录中的外链")
        }
        val now = clock()
        val item = LocalFavorite(
            id = freshId(),
            kind = LocalFavoriteKind.CHAT_RECORD,
            title = cleanTitle,
            text = ChatRecordFavorites.previewText(document),
            record = document,
            revision = freshId(),
            createdAt = now,
            updatedAt = now,
        )
        save(favorites + item, notes)
        return item
    }

    fun updateText(id: String, title: String, text: String): LocalFavorite {
        ensureWritable()
        val index = indexOfFavorite(id)
        val previous = favorites[index]
        require(previous.kind == LocalFavoriteKind.TEXT) { tr("该收藏不是文字收藏") }
        val cleanTitle = cleanTitle(title)
        val cleanText = cleanText(text)
        require(cleanText.toByteArray(StandardCharsets.UTF_8).size <= MAX_LOCAL_TEXT_BYTES) { tr("文字最多 32 KiB") }
        val updated = previous.copy(
            title = cleanTitle,
            text = cleanText,
            revision = freshId(),
            updatedAt = clock(),
        )
        replaceFavorite(index, updated)
        return updated
    }

    fun updateLink(id: String, title: String, address: String): LocalFavorite {
        ensureWritable()
        val index = indexOfFavorite(id)
        val previous = favorites[index]
        require(previous.kind == LocalFavoriteKind.LINK) { tr("该收藏不是链接收藏") }
        val cleanTitle = cleanTitle(title)
        val cleanAddress = address.trim()
        val problem = FavoriteWrites.linkProblem(cleanTitle, cleanAddress)
        require(problem == null) { problem ?: tr("网址无效") }
        val updated = previous.copy(
            title = cleanTitle,
            address = cleanAddress,
            revision = freshId(),
            updatedAt = clock(),
        )
        replaceFavorite(index, updated)
        return updated
    }

    /** Renames any favorite without changing its content. */
    fun renameFavorite(id: String, title: String): LocalFavorite {
        ensureWritable()
        val index = indexOfFavorite(id)
        val previous = favorites[index]
        val updated = previous.copy(title = cleanTitle(title), revision = freshId(), updatedAt = clock())
        replaceFavorite(index, updated)
        return updated
    }

    fun deleteFavorite(id: String): Boolean {
        ensureWritable()
        if (favorites.none { it.id == id }) return false
        save(favorites.filterNot { it.id == id }, notes)
        return true
    }

    fun addNote(text: String): LocalNoteDraft {
        ensureWritable()
        val clean = cleanNote(text)
        require(notes.size < LocalFavoritesCodec.MAX_FAVORITES) { tr("笔记草稿最多保存 1000 条") }
        val now = clock()
        val draft = LocalNoteDraft(id = freshId(), text = clean, revision = freshId(), createdAt = now, updatedAt = now)
        save(favorites, notes + draft)
        return draft
    }

    fun updateNote(id: String, text: String): LocalNoteDraft {
        ensureWritable()
        val index = notes.indexOfFirst { it.id == id }
        require(index >= 0) { tr("找不到该笔记草稿") }
        val previous = notes[index]
        val updated = previous.copy(text = cleanNote(text), revision = freshId(), updatedAt = clock())
        save(favorites, notes.toMutableList().also { it[index] = updated })
        return updated
    }

    fun deleteNote(id: String): Boolean {
        ensureWritable()
        if (notes.none { it.id == id }) return false
        save(favorites, notes.filterNot { it.id == id })
        return true
    }

    private fun replaceFavorite(index: Int, item: LocalFavorite) {
        save(favorites.toMutableList().also { it[index] = item }, notes)
    }

    private fun indexOfFavorite(id: String): Int {
        val index = favorites.indexOfFirst { it.id == id }
        require(index >= 0) { tr("找不到该收藏") }
        return index
    }

    private fun freshId(): String {
        val value = newId()
        require(value.isNotBlank()) { tr("无法生成本机收藏编号") }
        return value
    }

    private fun ensureWritable() {
        check(loadProblem == null) { tr("本机收藏数据无法读取，已停止写入") }
    }

    private fun save(nextFavorites: List<LocalFavorite>, nextNotes: List<LocalNoteDraft>) {
        require(nextFavorites.size <= LocalFavoritesCodec.MAX_FAVORITES) { tr("本机收藏最多保存 1000 条") }
        val raw = LocalFavoritesCodec.encode(account, nextFavorites, nextNotes)
        persistence.write(account, raw)
        favorites = nextFavorites
        notes = nextNotes
    }

    private fun cleanTitle(title: String): String {
        val trimmed = title.trim()
        require(trimmed.isNotEmpty()) { tr("标题不能为空") }
        require(trimmed.toByteArray(StandardCharsets.UTF_8).size <= MAX_LOCAL_TITLE_BYTES) { tr("标题最多 1024 字节") }
        require(trimmed.none { it.isISOControl() && it != '\t' && it != '\n' }) { tr("标题不能含控制字符") }
        return trimmed
    }

    private fun cleanText(text: String): String {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { tr("文字内容不能为空") }
        require(trimmed.any { it.isISOControl() && it != '\n' && it != '\t' && it != '\r' }.not()) {
            tr("文字不能含控制字符")
        }
        return trimmed
    }

    private fun cleanNote(text: String): String {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        require(normalized.isNotBlank()) { tr("笔记内容不能为空") }
        val blocks = FavoriteNoteRules.blocks(normalized, emptyList())
        val problem = FavoriteNoteRules.blocksProblem(blocks)
        require(problem == null) { problem ?: tr("笔记内容无效") }
        return normalized
    }

    companion object {
        const val MAX_LOCAL_TITLE_BYTES = 1024
        const val MAX_LOCAL_TEXT_BYTES = 32 * 1024
    }
}
