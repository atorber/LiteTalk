package dev.agentwechat.litetalk.workspace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import dev.agentwechat.litetalk.pyui.PyAvatarLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

private const val AVATAR_MAX_BYTES = 131_072
private const val AVATAR_REFRESH_INTERVAL_MS = 3_600_000L // 1 小时
private const val AVATAR_MAX_AGE_MS = 7L * 24L * 3_600_000L // 7 天
private const val AVATAR_UNAVAILABLE_COOLDOWN_MS = 15L * 60_000L // 15 分钟
private const val AVATAR_TRANSIENT_COOLDOWN_MS = 15_000L // 15 秒
private const val AVATAR_MEMORY_BUDGET_BYTES = 16 * 1024 * 1024 // 16 MiB

private fun sha256Hex(value: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private fun hasForbiddenAvatarChar(id: String): Boolean =
    id.any { it.isWhitespace() || it.isISOControl() || it == ':' || it == '/' || it == '\\' || it == '?' || it == '#' }

private fun isValidChatroomId(id: String): Boolean {
    if (id.isEmpty() || id.toByteArray(Charsets.UTF_8).size > 128) return false
    if (hasForbiddenAvatarChar(id)) return false
    if (!id.endsWith("@chatroom")) return false
    val prefix = id.removeSuffix("@chatroom")
    return prefix.isNotEmpty() && !prefix.contains('@')
}

/**
 * 逐条镜像 Rust `avatars::valid_target`（rust/crates/protocol-bridge/src/avatars.rs）。
 */
internal fun isAvatarTargetValid(peer: String, room: String?, ownAccount: String): Boolean {
    if (peer.isEmpty() || peer.toByteArray(Charsets.UTF_8).size > 128) return false
    if (peer.equals(ownAccount, ignoreCase = true)) return false
    if (hasForbiddenAvatarChar(peer)) return false
    val family = conversationPeerFamily(peer)
    return when (family) {
        0, 1, 5 -> false
        2 -> room == null && isValidChatroomId(peer)
        3 -> room == null
        4 -> {
            val validPeer = if (peer.endsWith("@openim")) {
                val prefix = peer.removeSuffix("@openim")
                prefix.isNotEmpty() && !prefix.contains('@')
            } else {
                !peer.contains('@')
            }
            validPeer && (room == null || (isValidChatroomId(room) && room != peer))
        }
        else -> false
    }
}

/**
 * 账号隔离的头像磁盘缓存（仅持久化 `room == null` 的联系人/群头像；群成员临时作用域绝不落盘）。
 */
internal class AvatarDiskCache(
    cacheRoot: File,
    account: String,
    private val maxEntries: Int = 256,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    internal data class Entry(val bytes: ByteArray, val needsRefresh: Boolean)

    val directory: File = File(cacheRoot, "avatar-v1/${sha256Hex("avatar-v1\u0000$account")}")

    private fun fileFor(peer: String, room: String?): File? {
        if (room != null) return null
        return File(directory, "${sha256Hex("contact\u0000$peer")}.jpg")
    }

    @Synchronized
    fun read(peer: String, room: String? = null): Entry? {
        val file = fileFor(peer, room) ?: return null
        if (!file.isFile) return null
        val len = file.length()
        if (len !in 1..AVATAR_MAX_BYTES.toLong()) return null
        val age = clock() - file.lastModified()
        if (age < -60_000L || age >= AVATAR_MAX_AGE_MS) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.size !in 1..AVATAR_MAX_BYTES) return null
        return Entry(bytes = bytes, needsRefresh = age >= AVATAR_REFRESH_INTERVAL_MS)
    }

    @Synchronized
    fun write(peer: String, bytes: ByteArray, room: String? = null) {
        val target = fileFor(peer, room) ?: return
        if (bytes.size !in 1..AVATAR_MAX_BYTES) return
        if (!directory.exists() && !directory.mkdirs()) return
        val temp = File(directory, "${target.name}.tmp")
        try {
            temp.writeBytes(bytes)
            temp.setLastModified(clock())
            if (!temp.renameTo(target)) {
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) {
                    target.writeBytes(bytes)
                    target.setLastModified(clock())
                    temp.delete()
                }
            }
        } catch (_: Exception) {
            temp.delete()
            return
        }
        prune()
    }

    private fun prune() {
        val now = clock()
        val files = directory.listFiles { file -> file.isFile && file.name.endsWith(".jpg") } ?: return
        val valid = mutableListOf<File>()
        for (file in files) {
            val age = now - file.lastModified()
            if (age >= AVATAR_MAX_AGE_MS || file.length() !in 1..AVATAR_MAX_BYTES.toLong()) {
                file.delete()
            } else {
                valid += file
            }
        }
        if (valid.size > maxEntries) {
            valid.sortBy { it.lastModified() }
            val removeCount = valid.size - maxEntries
            for (i in 0 until removeCount) {
                valid[i].delete()
            }
        }
    }
}

/** 校验像素边界（1..256）并解码为可用于绘制的 Bitmap。 */
internal fun decodeVerifiedAvatar(bytes: ByteArray): Bitmap? {
    if (bytes.size !in 1..AVATAR_MAX_BYTES) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth !in 1..256 || bounds.outHeight !in 1..256) return null
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { it.prepareToDraw() }
}

/**
 * 账号级双层头像缓存（内存 LruCache + 磁盘缓存）与负缓存冷却调度器。
 */
internal class AccountAvatarLoader(
    cacheRoot: File,
    private val account: String,
    private val fetcher: suspend (peer: String, room: String?) -> AvatarWireOutcome,
    private val clock: () -> Long = System::currentTimeMillis,
    private val debounceMillis: Long = 120L,
    maxDiskEntries: Int = 256,
) : PyAvatarLoader {
    constructor(
        context: Context,
        account: String,
        fetcher: suspend (peer: String, room: String?) -> AvatarWireOutcome,
    ) : this(context.applicationContext.cacheDir, account, fetcher)

    internal val diskCache = AvatarDiskCache(cacheRoot, account, maxEntries = maxDiskEntries, clock = clock)

    private val memory = object : LruCache<String, Bitmap>(AVATAR_MEMORY_BUDGET_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }
    private val cooldowns = ConcurrentHashMap<String, Long>()
    private val revisionLock = Any()

    override var revision by mutableIntStateOf(0)
        private set

    override var epoch by mutableLongStateOf(0L)

    private fun cacheKey(peer: String, room: String?): String =
        if (room == null) "c\u0000$peer" else "r\u0000$room\u0000$peer"

    private fun bumpRevision() {
        synchronized(revisionLock) {
            revision++
        }
    }

    override fun peek(peer: String, room: String?): Bitmap? {
        if (!isAvatarTargetValid(peer, room, account)) return null
        memory.get(cacheKey(peer, room))?.let { return it }
        if (room != null) {
            return memory.get(cacheKey(peer, null))
        }
        return null
    }

    override suspend fun load(peer: String, room: String?, forceRefresh: Boolean): Bitmap? {
        if (!isAvatarTargetValid(peer, room, account)) return null
        val key = cacheKey(peer, room)
        if (!forceRefresh) {
            peek(peer, room)?.let { return it }
        }

        // 先查磁盘（room != null 时也可复用同名联系人已缓存的 room == null 头像）。
        var diskBitmap: Bitmap? = null
        var diskNeedsRefresh = true
        val diskEntry = withContext(Dispatchers.IO) {
            diskCache.read(peer, room)?.let { it to false }
                ?: if (room != null) diskCache.read(peer, null)?.let { it to true } else null
        }
        if (diskEntry != null) {
            val (entry, fromContact) = diskEntry
            val decoded = withContext(Dispatchers.Default) { decodeVerifiedAvatar(entry.bytes) }
            if (decoded != null) {
                diskBitmap = decoded
                diskNeedsRefresh = entry.needsRefresh
                memory.put(if (fromContact) cacheKey(peer, null) else key, decoded)
                bumpRevision()
                if (!diskNeedsRefresh && !forceRefresh) return decoded
            }
        }

        if (!forceRefresh) {
            val until = cooldowns[key]
            if (until != null && until > clock()) return diskBitmap
        }

        if (debounceMillis > 0L && !forceRefresh) {
            delay(debounceMillis)
        }

        if (!forceRefresh) {
            peek(peer, room)?.let { if (it !== diskBitmap || !diskNeedsRefresh) return it }
            val until = cooldowns[key]
            if (until != null && until > clock()) return diskBitmap
        }

        return try {
            when (val outcome = fetcher(peer, room)) {
                is AvatarWireOutcome.Pixels -> {
                    val decoded = withContext(Dispatchers.Default) { decodeVerifiedAvatar(outcome.bytes) }
                    if (decoded != null) {
                        if (room == null) {
                            withContext(Dispatchers.IO) { diskCache.write(peer, outcome.bytes, room = null) }
                        }
                        memory.put(key, decoded)
                        cooldowns.remove(key)
                        bumpRevision()
                        decoded
                    } else {
                        cooldowns[key] = clock() + AVATAR_UNAVAILABLE_COOLDOWN_MS
                        diskBitmap
                    }
                }
                AvatarWireOutcome.Unavailable -> {
                    cooldowns[key] = clock() + AVATAR_UNAVAILABLE_COOLDOWN_MS
                    diskBitmap
                }
                AvatarWireOutcome.Transient -> {
                    cooldowns[key] = clock() + AVATAR_TRANSIENT_COOLDOWN_MS
                    diskBitmap
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            cooldowns[key] = clock() + AVATAR_TRANSIENT_COOLDOWN_MS
            diskBitmap
        }
    }
}
