package dev.agentwechat.litetalk.privatechat

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale
import java.util.UUID
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * 私密会话的本机开关与销毁水位（SharedPreferences 的最小抽象，便于单测）。
 * 键名与 iOS 一致：`private-chat.mode.<token>` 与 `private-chat.destroying.<token>`。
 */
internal interface PrivatePrefs {
    fun read(key: String): String?
    fun write(key: String, value: String?)
}

/**
 * 本机配对状态。`pair` 只有在 `confirmed && remote != null` 时才成立；
 * `offered` 表示本机公钥名片已经展示或复制过一次（不可重复）。
 */
internal class PrivatePairState(
    val local: PrivateCard,
    val remote: PrivateCard?,
    val offered: Boolean = false,
    val confirmed: Boolean = false,
) {
    fun json(): String = "{" +
        PrivateMessageCodec.jsonMember("confirmed", confirmed.toString()) + "," +
        PrivateMessageCodec.jsonMember("local", local.json()) + "," +
        PrivateMessageCodec.jsonMember("offered", offered.toString()) + "," +
        PrivateMessageCodec.jsonMember("remote", remote?.json() ?: "null") +
        "}"

    companion object {
        fun parse(raw: String, account: String, peer: String): PrivatePairState {
            val fields = try {
                JSONObject(raw)
            } catch (failure: Exception) {
                throw PrivateCodecException(tr("配对文件无法解析。"))
            }
            PrivateMessageCodec.requireKeys(fields, setOf("local", "offered", "confirmed"))
            val local = card(fields.getJSONObject("local"))
            if (local.account != account || local.peer != peer) {
                throw PrivateCodecException(tr("本机配对不属于此会话。"))
            }
            val remoteRaw = fields.opt("remote")
            val remote = when {
                remoteRaw == null || remoteRaw == JSONObject.NULL -> null
                remoteRaw is JSONObject -> card(remoteRaw)
                else -> throw PrivateCodecException(tr("对方名片无效。"))
            }
            if (remote != null && (remote.account != peer || remote.peer != account)) {
                throw PrivateCodecException(tr("对方名片不属于此会话。"))
            }
            return PrivatePairState(
                local,
                remote,
                fields.optBoolean("offered", false),
                fields.optBoolean("confirmed", false),
            )
        }

        private fun card(fields: JSONObject): PrivateCard {
            PrivateMessageCodec.requireKeys(fields, setOf("account", "peer", "publicKey", "version"))
            if (PrivateMessageCodec.integral(fields, "version") != 1) {
                throw PrivateCodecException(tr("名片版本不受支持。"))
            }
            val key = PrivateMessageCodec.base64Decode(PrivateMessageCodec.textField(fields, "publicKey"))
            if (key.size != 33) throw PrivateCodecException(tr("名片公钥长度无效。"))
            PrivateMessageCodec.decompressPoint(key)
            return PrivateCard(
                PrivateMessageCodec.textField(fields, "account"),
                PrivateMessageCodec.textField(fields, "peer"),
                key,
                1,
            )
        }
    }
}

/** 一条本机私密记录：信封 id、时间、方向、密文摘要与字节数。 */
internal class PrivateRecord(
    val id: UUID,
    val date: Long,
    val outgoing: Boolean,
    val digest: String,
    val bytes: Long?,
    val pairDigest: String?,
) {
    val storageID: String get() = storageID(id, outgoing, digest)

    fun json(): String = "{" +
        PrivateMessageCodec.jsonMember("bytes", bytes?.toString() ?: "null") + "," +
        PrivateMessageCodec.jsonMember("date", date.toString()) + "," +
        PrivateMessageCodec.jsonMember("digest", PrivateMessageCodec.jsonQuote(digest)) + "," +
        PrivateMessageCodec.jsonMember(
            "id",
            PrivateMessageCodec.jsonQuote(id.toString().lowercase(Locale.ROOT)),
        ) + "," +
        PrivateMessageCodec.jsonMember("outgoing", outgoing.toString()) + "," +
        PrivateMessageCodec.jsonMember(
            "pairDigest",
            pairDigest?.let { PrivateMessageCodec.jsonQuote(it) } ?: "null",
        ) +
        "}"

    companion object {
        private val DIGEST = Regex("[0-9a-f]{64}")

        fun storageID(id: UUID, outgoing: Boolean, digest: String): String =
            id.toString().lowercase(Locale.ROOT) + "-" + (if (outgoing) "out" else "in") + "-" + digest

        fun parse(raw: String): PrivateRecord {
            val fields = try {
                JSONObject(raw)
            } catch (failure: Exception) {
                throw PrivateCodecException(tr("记录无法解析。"))
            }
            PrivateMessageCodec.requireKeys(fields, setOf("id", "date", "outgoing", "digest"))
            val id = try {
                UUID.fromString(PrivateMessageCodec.textField(fields, "id"))
            } catch (failure: Exception) {
                throw PrivateCodecException(tr("记录标识无效。"))
            }
            val digest = PrivateMessageCodec.textField(fields, "digest")
            if (!DIGEST.matches(digest)) throw PrivateCodecException(tr("记录摘要无效。"))
            val date = (fields.opt("date") as? Number)?.toLong()
                ?: throw PrivateCodecException(tr("记录时间无效。"))
            val outgoing = fields.opt("outgoing") as? Boolean
                ?: throw PrivateCodecException(tr("记录方向无效。"))
            val bytes = (fields.opt("bytes") as? Number)?.toLong()
            val pairDigest = when (val raw = fields.opt("pairDigest")) {
                null, JSONObject.NULL -> null
                is String -> raw
                else -> throw PrivateCodecException(tr("记录配对摘要无效。"))
            }
            return PrivateRecord(id, date, outgoing, digest, bytes, pairDigest)
        }
    }
}

/** SharedPreferences 实现：独立文件 `private-chat`，同步提交，避免开关在崩溃后回退。 */
internal class PreferencesPrivatePrefs(context: Context) : PrivatePrefs {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    override fun read(key: String): String? = prefs.getString(key, null)

    override fun write(key: String, value: String?) {
        check(prefs.edit().putString(key, value).commit()) { "Private chat preference write failed" }
    }

    companion object {
        const val NAME = "private-chat"
    }
}

/**
 * 私密会话的本机保险库：配对状态、被生物识别包裹的私钥、密文记录与销毁水位。
 *
 * 布局（与 iOS `PrivateMessageVault` 对齐）：
 * `<root>/<token>/pair.json`、`key.bin`、`messages/<storageID>/{body,entry}`、
 * `opened-<uuid>`、`deleted-<uuid>`；临时播放目录 `<playbackRoot>/<token>`。
 * `token = SHA256(规范 JSON 数组 [account, peer])` 的十六进制。
 *
 * 销毁是 fail-closed 的：一旦写入 `destroying` 水位，读写全部被拒，
 * 只有 `finishDestruction()` 清理完两个目录与两个键之后才恢复普通模式。
 */
internal class PrivateVault(
    private val root: File,
    private val playbackRoot: File,
    private val prefs: PrivatePrefs,
    private val account: String,
    private val peer: String,
) {
    val token: String = tokenFor(account, peer)
    private val modeKey = "private-chat.mode." + token
    private val destroyKey = "private-chat.destroying." + token
    private val dir = File(root, token)
    private val messagesDir = File(dir, "messages")
    private val playbackDir = File(playbackRoot, token)
    private val pairFile = File(dir, "pair.json")
    private val keyFile = File(dir, "key.bin")

    /** 销毁水位（秒）；存在即表示本机内容已锁定，等待清理完成。 */
    val destroyCutoff: Long? get() = prefs.read(destroyKey)?.toLongOrNull()

    val modeEnabled: Boolean get() = prefs.read(modeKey) == "1"

    /** 私密模式是否生效（销毁水位存在时强制为真，且不能关闭）。 */
    val enabled: Boolean get() = destroyCutoff != null || modeEnabled

    fun setEnabled(value: Boolean): Boolean {
        if (destroyCutoff != null) return false
        prefs.write(modeKey, if (value) "1" else "0")
        return true
    }

    // ------------------------------------------------------------ 配对状态

    /** 配对文件缺失时返回 null；存在但无法解析时抛 [PrivateCodecException]。 */
    fun loadState(): PrivatePairState? {
        if (destroyCutoff != null) return null
        if (!pairFile.isFile) return null
        val raw = pairFile.readBytes()
        if (raw.isEmpty() || raw.size > MAX_PAIR_BYTES) {
            throw PrivateCodecException(tr("配对文件长度无效。"))
        }
        return PrivatePairState.parse(String(raw, UTF_8), account, peer)
    }

    /** 与 [loadState] 相同，但任何问题都折叠成 null（调用方按未配对处理）。 */
    fun state(): PrivatePairState? = try {
        loadState()
    } catch (failure: Exception) {
        null
    }

    fun save(state: PrivatePairState): Boolean {
        if (destroyCutoff != null) return false
        if (state.local.account != account || state.local.peer != peer) return false
        val raw = state.json().toByteArray(UTF_8)
        if (raw.isEmpty() || raw.size > MAX_PAIR_BYTES) return false
        if (!ensureDir(dir)) return false
        return writeAtomically(pairFile, raw)
    }

    /** 只有双方名片齐备且已确认指纹时才成立。 */
    fun pair(): PrivatePair? {
        val state = state() ?: return null
        val remote = state.remote ?: return null
        if (!state.confirmed) return null
        return try {
            PrivatePair(state.local, remote)
        } catch (failure: Exception) {
            null
        }
    }

    // ------------------------------------------------------------ 私钥包裹

    fun wrappedKey(): ByteArray? = try {
        if (destroyCutoff != null || !keyFile.isFile) null else keyFile.readBytes()
    } catch (failure: Exception) {
        null
    }

    fun storeWrappedKey(blob: ByteArray): Boolean {
        if (destroyCutoff != null) return false
        if (blob.isEmpty() || blob.size > MAX_KEY_BLOB_BYTES) return false
        if (!ensureDir(dir)) return false
        return writeAtomically(keyFile, blob)
    }

    /** 重置本机配对：删除被包裹的私钥与配对文件（密文记录保留，需用户另行清理）。 */
    fun reset(): Boolean {
        if (destroyCutoff != null) return false
        keyFile.delete()
        pairFile.delete()
        return !keyFile.exists() && !pairFile.exists()
    }

    // ------------------------------------------------------------ 密文记录

    /**
     * 入库一封密文。要求未销毁、未被删除、已配对，且信封头里的配对摘要等于当前配对；
     * 先写临时目录再复验后改名，已存在同名目录时直接视为成功。
     */
    fun retain(ciphertext: ByteArray, id: UUID, outgoing: Boolean, date: Long): Boolean {
        if (destroyCutoff != null) return false
        if (deleted(id)) return false
        val pair = pair() ?: return false
        if (ciphertext.isEmpty() || ciphertext.size > PrivateMessageCodec.MAX_ENVELOPE) return false
        val inspected = try {
            PrivateMessageCodec.inspect(ciphertext, id) ?: return false
        } catch (failure: Exception) {
            return false
        }
        if (!inspected.contentEquals(pair.digest)) return false
        val digest = hex(PrivateMessageCodec.sha256(ciphertext))
        val storageID = PrivateRecord.storageID(id, outgoing, digest)
        val target = File(messagesDir, storageID)
        if (target.isDirectory) return true
        val entry = PrivateRecord(
            id,
            date,
            outgoing,
            digest,
            ciphertext.size.toLong(),
            hex(pair.digest),
        ).json().toByteArray(UTF_8)
        if (entry.isEmpty() || entry.size > MAX_ENTRY_BYTES) return false
        if (!ensureDir(messagesDir)) return false
        val pending = File(messagesDir, ".pending-" + UUID.randomUUID())
        return try {
            if (!pending.mkdirs()) return false
            File(pending, "body").writeBytes(ciphertext)
            File(pending, "entry").writeBytes(entry)
            if (destroyCutoff != null || deleted(id) || pair() == null) {
                pending.deleteRecursively()
                return false
            }
            pending.renameTo(target)
        } catch (failure: Exception) {
            pending.deleteRecursively()
            false
        }
    }

    /** 记录列表：目录名必须等于 storageID，按时间降序。 */
    fun records(): List<PrivateRecord> {
        if (destroyCutoff != null) return emptyList()
        val children = messagesDir.listFiles() ?: return emptyList()
        val out = ArrayList<PrivateRecord>()
        for (child in children) {
            if (!child.isDirectory || child.name.startsWith(".")) continue
            val record = try {
                val entryFile = File(child, "entry")
                if (!entryFile.isFile) continue
                val raw = entryFile.readBytes()
                if (raw.isEmpty() || raw.size > MAX_ENTRY_BYTES) continue
                val parsed = PrivateRecord.parse(String(raw, UTF_8))
                if (parsed.storageID != child.name || deleted(parsed.id)) continue
                parsed
            } catch (failure: Exception) {
                null
            }
            if (record != null) out.add(record)
        }
        return out.sortedByDescending { it.date }
    }

    /** 取出密文；长度必须在 1..MAX_ENVELOPE，且摘要必须与记录一致。 */
    fun bytes(record: PrivateRecord): ByteArray? {
        if (destroyCutoff != null || deleted(record.id)) return null
        val body = File(File(messagesDir, record.storageID), "body")
        if (!body.isFile) return null
        return try {
            val raw = body.readBytes()
            if (raw.isEmpty() || raw.size > PrivateMessageCodec.MAX_ENVELOPE) {
                null
            } else if (hex(PrivateMessageCodec.sha256(raw)) != record.digest) {
                null
            } else {
                raw
            }
        } catch (failure: Exception) {
            null
        }
    }

    /** 标记「已成功打开」；标记已存在时内容必须等于摘要。 */
    fun acceptOpened(record: PrivateRecord): Boolean {
        if (destroyCutoff != null) return false
        val marker = File(dir, "opened-" + record.id.toString().lowercase(Locale.ROOT))
        return try {
            if (marker.isFile) {
                String(marker.readBytes(), UTF_8).trim() == record.digest
            } else {
                ensureDir(dir) && writeAtomically(marker, record.digest.toByteArray(UTF_8))
            }
        } catch (failure: Exception) {
            false
        }
    }

    fun opened(record: PrivateRecord): Boolean = try {
        val marker = File(dir, "opened-" + record.id.toString().lowercase(Locale.ROOT))
        marker.isFile && String(marker.readBytes(), UTF_8).trim() == record.digest
    } catch (failure: Exception) {
        false
    }

    /** 删除一条记录：先写空墓碑（fail-closed），再删除该 id 的所有目录。 */
    fun delete(record: PrivateRecord): Boolean {
        if (!ensureDir(dir)) return false
        val tombstone = File(dir, "deleted-" + record.id.toString().lowercase(Locale.ROOT))
        if (!writeAtomically(tombstone, ByteArray(0))) return false
        val prefix = record.id.toString().lowercase(Locale.ROOT) + "-"
        val children = messagesDir.listFiles() ?: return true
        var ok = true
        for (child in children) {
            if (child.isDirectory && child.name.startsWith(prefix) && !child.deleteRecursively()) {
                ok = false
            }
        }
        return ok
    }

    fun deleted(id: UUID): Boolean =
        File(dir, "deleted-" + id.toString().lowercase(Locale.ROOT)).isFile

    // ------------------------------------------------------------ 销毁

    /** 开始销毁：返回已存在的水位，或写入当前时间（秒）。 */
    fun beginDestruction(): Long {
        val existing = destroyCutoff
        if (existing != null) return existing
        val cutoff = System.currentTimeMillis() / 1000
        prefs.write(destroyKey, cutoff.toString())
        return cutoff
    }

    /** 完成销毁：要求水位已存在，删除两个目录并清掉两个键。 */
    fun finishDestruction(): Boolean {
        if (destroyCutoff == null) return false
        dir.deleteRecursively()
        playbackDir.deleteRecursively()
        prefs.write(modeKey, null)
        prefs.write(destroyKey, null)
        return !dir.exists() && !playbackDir.exists() && prefs.read(destroyKey) == null
    }

    // ------------------------------------------------------------ 临时目录

    fun clearTemporary() {
        playbackDir.deleteRecursively()
    }

    /** 播放临时目录（明文只在这里落盘，锁定或销毁时清空）。 */
    fun playbackDirectory(): File? =
        if (destroyCutoff != null || !ensureDir(playbackDir)) null else playbackDir

    // ------------------------------------------------------------ 内部

    private fun ensureDir(target: File): Boolean {
        if (target.isDirectory) return true
        if (!target.mkdirs() && !target.isDirectory) return false
        return try {
            Files.setPosixFilePermissions(target.toPath(), PosixFilePermissions.fromString("rwx------"))
            true
        } catch (failure: Exception) {
            // 权限收紧失败不阻断：应用沙箱本身已经隔离该目录。
            true
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray): Boolean {
        return try {
            val parent = target.parentFile ?: return false
            if (!ensureDir(parent)) return false
            val temp = File(parent, ".pending-" + UUID.randomUUID())
            temp.writeBytes(bytes)
            if (!temp.renameTo(target)) {
                if (!target.delete() || !temp.renameTo(target)) {
                    temp.delete()
                    return false
                }
            }
            true
        } catch (failure: Exception) {
            false
        }
    }

    companion object {
        const val MAX_PAIR_BYTES = 4096
        const val MAX_ENTRY_BYTES = 1024
        const val MAX_KEY_BLOB_BYTES = 4096

        fun tokenFor(account: String, peer: String): String {
            val canonical = "[" + PrivateMessageCodec.jsonQuote(account) + "," +
                PrivateMessageCodec.jsonQuote(peer) + "]"
            return hex(PrivateMessageCodec.sha256(canonical.toByteArray(UTF_8)))
        }

        internal fun hex(value: ByteArray): String =
            value.joinToString("") { String.format(Locale.ROOT, "%02x", it) }

        /** 应用沙箱内的根目录名与 iOS 一致；播放目录放在缓存里，系统缺空间时可被清理。 */
        const val ROOT_NAME = "XMEPrivate-v1"
        const val PLAYBACK_NAME = "XMEPrivatePlayback-v1"

        fun forThread(context: Context, account: String, peer: String): PrivateVault = PrivateVault(
            root = File(context.applicationContext.filesDir, ROOT_NAME),
            playbackRoot = File(context.applicationContext.cacheDir, PLAYBACK_NAME),
            prefs = PreferencesPrivatePrefs(context.applicationContext),
            account = account,
            peer = peer,
        )

        /** 轻量判定（只读两个键，不触碰目录）：普通聊天闸门与搜索过滤用它。 */
        fun isEnabled(context: Context, account: String, peer: String): Boolean =
            PrivateVault.isEnabled(PreferencesPrivatePrefs(context), account, peer)

        fun isEnabled(prefs: PrivatePrefs, account: String, peer: String): Boolean {
            val token = tokenFor(account, peer)
            return prefs.read("private-chat.destroying." + token) != null ||
                prefs.read("private-chat.mode." + token) == "1"
        }
    }
}
