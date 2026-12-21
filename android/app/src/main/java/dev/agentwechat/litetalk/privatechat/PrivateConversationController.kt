package dev.agentwechat.litetalk.privatechat

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.agentwechat.litetalk.i18n.tr

/** 私密会话的宿主回调：发送加密文件、下载某条密文、以及销毁本机私密内容。 */
internal interface PrivateConversationHost {
    /** 以普通文件通道发送一封密文；true 表示已获服务端确认提交。 */
    suspend fun sendEncrypted(name: String, bytes: ByteArray): Boolean

    /** 下载指定消息的密文并校验长度与摘要；不可用时返回 null。 */
    suspend fun download(messageID: String): ByteArray?

    /** 删除微信端的私密文件与本机缓存（`through` 为销毁水位，秒）。 */
    suspend fun destroy(through: Long): Boolean
}

/** 页面阶段，顺序对齐 iOS `PrivateConversationUI` 的五个状态。 */
internal enum class PrivateStage {
    /** 未连接：私密页只显示锁定说明。 */
    DISCONNECTED,
    /** 销毁尚未完成：只能继续销毁。 */
    DESTROYING,
    /** 已连接但未解锁。 */
    LOCKED,
    /** 已解锁，等待双方名片与指纹核对。 */
    PAIRING,
    /** 已配对，可读可写。 */
    READY,
}

/** 解码后的本机预览：只有文字内联显示，其它类型只给名称与大小。 */
internal class PrivatePreview(
    val record: PrivateRecord,
    val name: String?,
    val kind: PrivateKind?,
    val text: String?,
    val size: Int,
    /** 解密后的明文；只在预览期间由页面持有，关闭预览即丢弃。 */
    val bytes: ByteArray,
)

/**
 * 私密会话控制器：配对、解锁、记录、发送与销毁。
 *
 * 所有私密判定都在本机完成（Rust 侧没有私密 action），传输复用普通文件通道。
 * 私钥由 [PrivateKeyStore] 用强生物识别包裹，解锁失败或页面退到后台立即丢弃明文身份。
 */
internal class PrivateConversationController(
    private val account: String,
    private val peer: String,
    private val vault: PrivateVault,
    private val keyStore: PrivateKeyStore,
    private val host: PrivateConversationHost,
    private val scope: CoroutineScope,
) {
    var disconnected by mutableStateOf(false)
    var identity: PrivateIdentity? by mutableStateOf(null)
        private set
    var state: PrivatePairState? by mutableStateOf(null)
        private set
    var records: List<PrivateRecord> by mutableStateOf(emptyList())
        private set
    var preview by mutableStateOf<PrivatePreview?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var error: String? by mutableStateOf(null)
        private set
    var notice: String? by mutableStateOf(null)
        private set
    var fingerprintChecked by mutableStateOf(false)
    var draft by mutableStateOf("")
    var importing by mutableStateOf("")

    private var job: Job? = null

    val cutoff: Long? get() = vault.destroyCutoff

    val pair: PrivatePair? get() = runCatching {
        val current = state ?: return null
        val remote = current.remote ?: return null
        if (!current.confirmed) return null
        PrivatePair(current.local, remote)
    }.getOrNull()

    val stage: PrivateStage get() = when {
        disconnected -> PrivateStage.DISCONNECTED
        cutoff != null -> PrivateStage.DESTROYING
        identity == null -> PrivateStage.LOCKED
        pair == null -> PrivateStage.PAIRING
        else -> PrivateStage.READY
    }

    val keySupported: Boolean get() = PrivateKeyStore.supported()

    /** 进入页面：读取配对状态与记录（不解锁）。 */
    fun start() {
        refresh()
    }

    fun setConnected(connected: Boolean) {
        disconnected = !connected
        if (!connected) lock()
    }

    /** 锁定：丢弃明文身份、配对与预览（密文仍在保险库）。 */
    fun lock() {
        job?.cancel()
        job = null
        identity = null
        preview = null
        records = emptyList()
        busy = false
        draft = ""
        importing = ""
        fingerprintChecked = false
        refresh()
    }

    fun refresh() {
        error = null
        state = try {
            vault.loadState()
        } catch (failure: PrivateCodecException) {
            error = failure.message
            null
        }
        notice = null
    }

    fun dismissError() {
        error = null
        notice = null
    }

    /** 关闭当前预览：明文立即丢弃。 */
    fun closePreview() {
        preview = null
    }

    /** 界面层（文件选择、录音）发现问题时写入提示。 */
    fun report(message: String) {
        error = message
    }

    // ---------------------------------------------------------------- 解锁

    /**
     * 解锁（或首次创建）本机配对凭据。首次调用只创建被包裹的私钥；
     * 已存在时必须通过强生物识别解出包裹。
     */
    fun unlock(activity: FragmentActivity) {
        if (busy || cutoff != null) return
        if (!PrivateKeyStore.supported() || !PrivateBiometrics.available(activity)) {
            error = PrivateBiometrics.UNAVAILABLE
            return
        }
        error = null
        val wrapped = vault.wrappedKey()
        if (wrapped == null) {
            createIdentity(activity)
            return
        }
        val cipher = keyStore.decryptCipher(wrapped)
        if (cipher == null) {
            error = tr("本机私钥已失效；请重置配对后重新配对。")
            return
        }
        busy = true
        PrivateBiometrics.authenticate(
            activity,
            title = tr("解锁此联系人的私密会话"),
            subtitle = tr("需要强生物识别。不会回退到设备密码。"),
            cipher = cipher,
            onSuccess = { opened ->
                try {
                    val plain = keyStore.open(opened, wrapped)
                    val expected = state?.local?.publicKey ?: vault.loadState()?.local?.publicKey
                    val recovered = if (plain == null || expected == null) {
                        null
                    } else {
                        PrivateKeyBlob.unpack(plain, expected)
                    }
                    if (recovered == null) {
                        error = tr("本机配对凭据无法解出，请重置配对。")
                    } else {
                        acceptIdentity(recovered)
                    }
                } catch (failure: Exception) {
                    error = tr("本机私钥解包失败，请重试。")
                } finally {
                    busy = false
                }
            },
            onFailure = { message ->
                busy = false
                error = message
            },
        )
    }

    /**
     * 首次创建本机凭据：生成 P-256 身份，再用需要强生物识别的包裹密钥加密后落盘。
     * 包裹密钥每次使用都要认证，所以这里同样要走一次提示；失败即删除刚建的密钥。
     */
    private fun createIdentity(activity: FragmentActivity) {
        val created = try {
            PrivateKeys.generate()
        } catch (failure: Exception) {
            error = tr("无法创建本机配对凭据：{0}", failure.message ?: "未知错误")
            return
        }
        if (!keyStore.createKey()) {
            error = tr("无法创建本机保护密钥，请确认已设置强生物识别。")
            return
        }
        val cipher = keyStore.encryptCipher()
        if (cipher == null) {
            keyStore.deleteKey()
            error = tr("无法使用本机保护密钥，请稍后重试。")
            return
        }
        val plain = PrivateKeyBlob.pack(created)
        busy = true
        PrivateBiometrics.authenticate(
            activity,
            title = tr("创建此联系人的私密会话凭据"),
            subtitle = tr("私钥不会展示、复制或备份。"),
            cipher = cipher,
            onSuccess = { opened ->
                try {
                    val sealed = keyStore.seal(opened, plain)
                    if (sealed == null || !vault.storeWrappedKey(sealed)) {
                        keyStore.deleteKey()
                        error = tr("无法保存本机凭据，请稍后重试。")
                        return@authenticate
                    }
                    val local = PrivateCard(account, peer, PrivateKeys.compressed(created))
                    val saved = PrivatePairState(local, state?.remote, state?.offered ?: false, false)
                    if (!vault.save(saved)) {
                        keyStore.deleteKey()
                        error = tr("无法保存配对文件，请稍后重试。")
                        return@authenticate
                    }
                    acceptIdentity(created)
                } catch (failure: Exception) {
                    keyStore.deleteKey()
                    error = tr("无法创建本机配对凭据：{0}", failure.message ?: "未知错误")
                } finally {
                    busy = false
                }
            },
            onFailure = { message ->
                keyStore.deleteKey()
                busy = false
                error = message
            },
        )
    }

    private fun acceptIdentity(opened: PrivateIdentity) {
        identity = opened
        state = vault.state()
        if (state == null) {
            error = tr("配对文件缺失或无法读取。")
            identity = null
            return
        }
        fingerprintChecked = false
        records = vault.records()
    }

    // ---------------------------------------------------------------- 配对

    /** 本机公钥名片；只有尚未展示过时返回一次，展示后立即记账。 */
    fun offerCard(): String? {
        val current = state ?: return null
        if (current.offered) {
            notice = tr("本机公钥名片已领取，不能再次显示或复制。")
            return null
        }
        val next = PrivatePairState(current.local, current.remote, true, current.confirmed)
        if (!vault.save(next)) {
            error = tr("无法保存公钥名片状态。")
            return null
        }
        state = next
        return current.local.encoded()
    }

    fun importCard() {
        val current = state ?: return
        val raw = importing.trim()
        if (raw.isEmpty()) {
            error = tr("请粘贴对方发送的公钥名片。")
            return
        }
        val card = try {
            PrivateCard.parse(raw, from = peer, to = account)
        } catch (failure: PrivateCodecException) {
            error = tr("此名片无效、不是该联系人签发给你的名片，或无法保存。")
            return
        }
        try {
            PrivatePair(current.local, card)
        } catch (failure: Exception) {
            error = tr("此名片与本机会话不匹配。")
            return
        }
        val next = PrivatePairState(current.local, card, current.offered, false)
        if (!vault.save(next)) {
            error = tr("无法保存对方名片。")
            return
        }
        state = next
        importing = ""
        fingerprintChecked = false
        notice = tr("已导入对方名片，请线下核对完整指纹。")
    }

    /** 启用私密会话：要求名片已领取、对方名片已导入且指纹已核对。 */
    fun confirmPair() {
        val current = state ?: return
        val remote = current.remote
        if (remote == null) {
            error = tr("尚未导入对方公钥名片。")
            return
        }
        if (!current.offered) {
            error = tr("本机公钥名片尚未领取，对方无法完成配对。")
            return
        }
        if (!fingerprintChecked) {
            error = tr("请先通过线下渠道核对完整指纹。")
            return
        }
        val candidate = try {
            PrivatePair(current.local, remote)
        } catch (failure: Exception) {
            error = tr("双方名片无法组成配对。")
            return
        }
        val next = PrivatePairState(current.local, remote, true, true)
        if (!vault.save(next)) {
            error = tr("无法保存配对状态。")
            return
        }
        state = next
        records = vault.records()
        notice = tr("私密会话已启用。")
        if (candidate.digest.isEmpty()) error = tr("配对摘要计算失败。")
    }

    /** 重置本机配对：删除私钥与配对文件，密文记录保留。 */
    fun resetPairing() {
        if (identity == null) return
        keyStore.deleteKey()
        if (!vault.reset()) {
            error = tr("本机清理尚未完成，请稍后重试。")
            return
        }
        identity = null
        state = null
        records = emptyList()
        preview = null
        notice = tr("已重置。下次解锁时生成新凭据。")
    }

    // ---------------------------------------------------------------- 记录

    fun deleteRecord(record: PrivateRecord) {
        if (!vault.delete(record)) {
            error = tr("未能删除本机密文。")
            return
        }
        if (preview?.record?.id == record.id) preview = null
        records = vault.records()
    }

    /** 打开一条记录：取出密文、校验配对方向并解密。 */
    fun open(record: PrivateRecord) {
        val current = identity ?: return
        val pair = pair ?: return
        val bytes = vault.bytes(record) ?: run {
            error = tr("本机密文缺失或校验失败。")
            return
        }
        val opened = try {
            PrivateMessageCodec.open(bytes, record.id, pair, current, record.outgoing)
        } catch (failure: PrivateCodecException) {
            error = failure.message
            return
        }
        vault.acceptOpened(record)
        val text = if (opened.kind == PrivateKind.TEXT && PrivateMessageCodec.isValidUtf8(opened.bytes)) {
            String(opened.bytes, Charsets.UTF_8)
        } else {
            null
        }
        preview = PrivatePreview(record, opened.name, opened.kind, text, opened.bytes.size, opened.bytes)
    }

    /** 对接收到的新密文入库（后台调用，静默失败）。[privateID] 来自信封文件名，不是消息行 id。 */
    suspend fun retainIncoming(messageID: String, privateID: UUID, timestamp: Long, outgoing: Boolean) {
        if (cutoff != null) return
        val pair = pair ?: return
        val bytes = host.download(messageID) ?: return
        if (vault.retain(bytes, privateID, outgoing, timestamp)) records = vault.records()
        Log.d(TAG, "private retain=" + pair.digest.size)
    }

    // ---------------------------------------------------------------- 发送

    /** 发送一段文字（名称固定为「文字.txt」，上限 64KiB）。 */
    fun sendText() {
        val text = draft
        if (text.isBlank()) return
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > PrivateMessageCodec.MAX_TEXT_BYTES) {
            error = tr("文字超过 64KB，请改用文件发送。")
            return
        }
        send(PrivateKind.TEXT, tr("文字.txt"), bytes)
    }

    /** 发送一段二进制内容（文件 / 图片 / 语音等）。 */
    fun send(kind: PrivateKind, name: String, bytes: ByteArray) {
        val current = identity ?: return
        val pair = pair ?: return
        if (cutoff != null || busy || bytes.isEmpty() || bytes.size > PrivateMessageCodec.MAX_PAYLOAD) {
            error = tr("单条内容上限 15MB，或当前不可发送。")
            return
        }
        val valid = try {
            PrivateMessageCodec.validName(name)
        } catch (failure: Exception) {
            false
        }
        if (!valid) {
            error = tr("文件名不受支持。")
            return
        }
        val id = UUID.randomUUID()
        busy = true
        error = null
        notice = null
        job = scope.launch {
            try {
                val envelope = withContext(Dispatchers.Default) {
                    PrivateMessageCodec.seal(kind, name, bytes, id, pair, current)
                }
                val filename = PrivateMessageCodec.filename(id)
                if (!vault.retain(envelope, id, true, System.currentTimeMillis() / 1000)) {
                    error = tr("未能保存本机密文，未发送。")
                    return@launch
                }
                records = vault.records()
                draft = ""
                val sent = try {
                    host.sendEncrypted(filename, envelope)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    false
                }
                notice = if (sent) tr("加密文件已提交。") else tr("未确认送达。已保留相同密文；可稍后重试。")
            } finally {
                withContext(NonCancellable) { busy = false }
            }
        }
    }

    // ---------------------------------------------------------------- 销毁

    /** 销毁：先写水位并删除微信端文件，再清本机两个目录。 */
    fun destroy(activity: FragmentActivity) {
        if (busy) return
        val wrapped = vault.wrappedKey()
        if (wrapped == null) {
            error = tr("本机没有配对凭据，无需销毁；可直接返回普通模式。")
            return
        }
        val cipher = keyStore.decryptCipher(wrapped)
        if (cipher == null) {
            error = tr("本机私钥已失效；请先重置配对。")
            return
        }
        busy = true
        PrivateBiometrics.authenticate(
            activity,
            title = tr("销毁此联系人的私密会话"),
            subtitle = tr("需要强生物识别。完成后返回普通模式。"),
            cipher = cipher,
            onSuccess = { _ ->
                val cutoff = vault.beginDestruction()
                lock()
                job = scope.launch {
                    try {
                        if (host.destroy(cutoff)) {
                            if (vault.finishDestruction()) {
                                keyStore.deleteKey()
                                refresh()
                                notice = tr("已销毁本机私密会话，返回普通模式。")
                            } else {
                                error = tr("本机清理尚未完成，内容保持锁定。请稍后验证生物识别并继续销毁。")
                            }
                        } else {
                            error = tr("本机清理尚未完成，内容保持锁定。请稍后验证生物识别并继续销毁。")
                        }
                    } finally {
                        withContext(NonCancellable) { busy = false }
                    }
                }
            },
            onFailure = { message ->
                busy = false
                error = message
            },
        )
    }

    companion object {
        private const val TAG = "PrivateChat"
    }
}