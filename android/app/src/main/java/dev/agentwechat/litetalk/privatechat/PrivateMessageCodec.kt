package dev.agentwechat.litetalk.privatechat

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets.UTF_8
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** 私密信封或名片的解析 / 校验失败。调用方一律按「不可用」处理，绝不降级为明文。 */
internal class PrivateCodecException(message: String) : Exception(message)

/** 与 iOS `PrivateMessageCodec.Kind` 一一对应（wire 值即 metadata.kind）。 */
internal enum class PrivateKind(val wire: String, private val rawTitle: String) {
    TEXT("text", "文字"),
    PICTURE("picture", "图片"),
    VIDEO("video", "视频"),
    VOICE("voice", "语音"),
    STICKER("sticker", "表情"),
    FILE("file", "文件");

    val title: String get() = tr(rawTitle)

    companion object {
        fun of(wire: String): PrivateKind? = values().firstOrNull { it.wire == wire }
    }
}

/** 一次解密后的内容：kind + 原始文件名 + 明文字节。 */
internal class PrivateContent(val kind: PrivateKind, val name: String, val bytes: ByteArray)

/**
 * 公钥名片：`XME1:` + base64(规范 JSON)。
 *
 * 规范 JSON 与 iOS `JSONEncoder(.sortedKeys, .withoutEscapingSlashes)` 逐字节一致：
 * 键序 account / peer / publicKey / version，publicKey 为标准 base64（带填充），
 * 字符串只转义双引号、反斜杠与控制字符（`\n` `\r` `\t` `\b` `\f`，其余 < 0x20 用小写 `\u00xx`），
 * 正斜杠、DEL 与非 ASCII 原样输出 UTF-8。配对摘要直接哈希这段文本，改动任何转义都会算错。
 */
internal class PrivateCard(
    val account: String,
    val peer: String,
    val publicKey: ByteArray,
    val version: Int = 1,
) {
    fun json(): String = "{" +
        PrivateMessageCodec.jsonMember("account", PrivateMessageCodec.jsonQuote(account)) + "," +
        PrivateMessageCodec.jsonMember("peer", PrivateMessageCodec.jsonQuote(peer)) + "," +
        PrivateMessageCodec.jsonMember(
            "publicKey",
            PrivateMessageCodec.jsonQuote(PrivateMessageCodec.base64(publicKey)),
        ) + "," +
        PrivateMessageCodec.jsonMember("version", version.toString()) +
        "}"

    fun encoded(): String =
        PrivateMessageCodec.CARD_PREFIX + PrivateMessageCodec.base64(json().toByteArray(UTF_8))

    companion object {
        /**
         * 解析对方名片。`from` 是对方账号（名片里的 account），`to` 是本机账号（名片里的 peer）。
         * 任何一条不满足都抛 [PrivateCodecException]：长度、前缀、version、账号互换、peer==account、
         * 公钥 33 字节且在 P-256 曲线上。
         */
        fun parse(value: String, from: String, to: String): PrivateCard {
            if (value.toByteArray(UTF_8).size > PrivateMessageCodec.MAX_CARD_BYTES) {
                throw PrivateCodecException(tr("名片过长。"))
            }
            if (!value.startsWith(PrivateMessageCodec.CARD_PREFIX)) {
                throw PrivateCodecException(tr("名片前缀无效。"))
            }
            val json = try {
                String(
                    Base64.getDecoder().decode(value.substring(PrivateMessageCodec.CARD_PREFIX.length)),
                    UTF_8,
                )
            } catch (failure: IllegalArgumentException) {
                throw PrivateCodecException(tr("名片编码无效。"))
            }
            val fields = try {
                JSONObject(json)
            } catch (failure: Exception) {
                throw PrivateCodecException(tr("名片内容无效。"))
            }
            PrivateMessageCodec.requireKeys(fields, setOf("account", "peer", "publicKey", "version"))
            if (PrivateMessageCodec.integral(fields, "version") != 1) {
                throw PrivateCodecException(tr("名片版本不受支持。"))
            }
            val account = PrivateMessageCodec.textField(fields, "account")
            val peer = PrivateMessageCodec.textField(fields, "peer")
            if (account != from || peer != to || from == to) {
                throw PrivateCodecException(tr("名片不属于此会话。"))
            }
            val key = PrivateMessageCodec.base64Decode(
                PrivateMessageCodec.textField(fields, "publicKey"),
            )
            if (key.size != 33) throw PrivateCodecException(tr("名片公钥长度无效。"))
            PrivateMessageCodec.decompressPoint(key)
            return PrivateCard(account, peer, key, 1)
        }
    }
}

/**
 * 一对名片构成的配对。`isFirst` 是本机视角（local.account 的 UTF-8 字节序是否更小），
 * `digest` 与视角无关：始终哈希 `[first, second]` 的规范 JSON 数组。
 */
internal class PrivatePair(val local: PrivateCard, val remote: PrivateCard) {
    val isFirst: Boolean = PrivateMessageCodec.compareUtf8(local.account, remote.account) < 0

    val digest: ByteArray = PrivateMessageCodec.sha256(
        ("[" + (if (isFirst) local.json() else remote.json()) + "," +
            (if (isFirst) remote.json() else local.json()) + "]").toByteArray(UTF_8)
    )

    /** 指纹：摘要前 16 字节，大写十六进制，每四个字符一组空格分隔（与 iOS Pair.fingerprint 一致）。 */
    val fingerprint: String = digest.take(16)
        .joinToString("") { String.format(Locale.ROOT, "%02X", it) }
        .chunked(4).joinToString(" ")

    init {
        if (local.account == remote.account) throw PrivateCodecException(tr("配对双方账号相同。"))
        if (local.peer != remote.account || remote.peer != local.account) {
            throw PrivateCodecException(tr("配对名片不匹配。"))
        }
        if (local.publicKey.size != 33 || remote.publicKey.size != 33) {
            throw PrivateCodecException(tr("配对公钥长度无效。"))
        }
        PrivateMessageCodec.decompressPoint(local.publicKey)
        PrivateMessageCodec.decompressPoint(remote.publicKey)
    }
}

/** 一把软件 P-256 私钥及其公钥。私钥的持久化由 PrivateKeyStore 负责（生物识别包裹）。 */
internal class PrivateIdentity(val privateKey: ECPrivateKey, val publicKey: ECPublicKey)

internal object PrivateKeys {
    fun generate(): PrivateIdentity {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        return PrivateIdentity(pair.private as ECPrivateKey, pair.public as ECPublicKey)
    }

    fun fromScalar(scalar: BigInteger, publicKey: ByteArray): PrivateIdentity {
        val point = PrivateMessageCodec.decompressPoint(publicKey)
        val factory = KeyFactory.getInstance("EC")
        val parameters = PrivateMessageCodec.parameters()
        return PrivateIdentity(
            factory.generatePrivate(ECPrivateKeySpec(scalar, parameters)) as ECPrivateKey,
            factory.generatePublic(ECPublicKeySpec(point, parameters)) as ECPublicKey,
        )
    }

    fun fromPkcs8(pkcs8: ByteArray, publicKey: ByteArray): PrivateIdentity {
        val point = PrivateMessageCodec.decompressPoint(publicKey)
        val factory = KeyFactory.getInstance("EC")
        val parameters = PrivateMessageCodec.parameters()
        return PrivateIdentity(
            factory.generatePrivate(PKCS8EncodedKeySpec(pkcs8)) as ECPrivateKey,
            factory.generatePublic(ECPublicKeySpec(point, parameters)) as ECPublicKey,
        )
    }

    fun scalar(identity: PrivateIdentity): BigInteger = identity.privateKey.s

    fun pkcs8(identity: PrivateIdentity): ByteArray = identity.privateKey.encoded

    fun compressed(identity: PrivateIdentity): ByteArray =
        PrivateMessageCodec.compressedPoint(identity.publicKey.w)

    /** 私钥与公钥是否成对：用私钥签一段随机数据，再用公钥验签。 */
    fun matches(identity: PrivateIdentity): Boolean = try {
        val probe = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(identity.privateKey)
        signer.update(probe)
        val signed = signer.sign()
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(identity.publicKey)
        verifier.update(probe)
        verifier.verify(signed)
    } catch (failure: Exception) {
        false
    }
}

/**
 * 私密信封编解码，与 iOS `PrivateMessageCodec.swift` 逐字节兼容。
 *
 * 布局：`magic("XMEP"+0x01) | BE32(header 长度) | header(JSON) | 分块密文`。
 * header 含 `pair` 摘要、UUID、`fromFirst`、`length` 以及同一把 32 字节内容密钥的两次
 * HPKE Auth 封装（给对方公钥与本机公钥），因此发送方自己也能解开自己发出的信封。
 * 每个 256 KiB 明文块用 `AES-GCM(nonce12 || ct || tag16)` 封装，
 * AAD = SHA256(prefix) || BE32(块序号)。
 *
 * HPKE 参数与 iOS `HPKE.Sender(.P256_SHA256_AES_GCM_256, authenticatedBy:)` 一致：
 * KEM suite 0x0010、HPKE suite 0x0010/0x0001/0x0002、mode = Auth(0x02)。
 */
internal object PrivateMessageCodec {
    const val SUFFIX = ".xmepriv"
    const val CARD_PREFIX = "XME1:"
    const val MAX_ENVELOPE = 16 * 1024 * 1024
    const val MAX_PAYLOAD = 15 * 1024 * 1024
    const val CHUNK = 256 * 1024
    const val MAX_TEXT_BYTES = 64 * 1024
    const val MAX_CARD_BYTES = 2048
    const val MAX_HEADER_BYTES = 2048
    const val MAX_METADATA_BYTES = 2048

    private const val HEADER_PREFIX = 9
    private const val MODE_AUTH = 0x02
   private const val QUOTE = "\""
   private const val ESCAPED_QUOTE = "\\\""
    private const val ESCAPED_BACKSLASH = "\\\\"
   private const val ESCAPED_B = "\\b"
    private const val ESCAPED_F = "\\f"
    private const val ESCAPED_N = "\\n"
    private const val ESCAPED_R = "\\r"
    private const val ESCAPED_T = "\\t"
    private const val ESCAPED_CONTROL = "\\u%04x"
    private val MAGIC = byteArrayOf(0x58, 0x4D, 0x45, 0x50, 0x01)
    private val KEM_SUITE = byteArrayOf(0x4B, 0x45, 0x4D, 0x00, 0x10)
    private val HPKE_SUITE = byteArrayOf(0x48, 0x50, 0x4B, 0x45, 0x00, 0x10, 0x00, 0x01, 0x00, 0x02)
    private val HEADER_KEYS = setOf(
        "fromFirst", "id", "length", "ownEncapsulation", "ownKey", "pair",
        "remoteEncapsulation", "remoteKey",
    )
    private val random = SecureRandom()

    private val PARAMETERS: ECParameterSpec by lazy {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        (generator.generateKeyPair().public as ECPublicKey).params
    }

    internal fun parameters(): ECParameterSpec = PARAMETERS

    /** 发送方视角的文件名：`<uuid 小写>.xmepriv`。 */
    fun filename(id: UUID): String = id.toString().lowercase(Locale.ROOT) + SUFFIX

    /**
     * 从文件名还原 UUID：必须恰好 36+8 字节、后缀精确为 `.xmepriv`、
     * 且去掉后缀的部分与 UUID 往返一致（大小写不敏感）。
     */
    fun idFor(name: String): UUID? {
        if (name.length != 36 + SUFFIX.length || !name.endsWith(SUFFIX)) return null
        val stem = name.substring(0, 36)
        val id = try {
            UUID.fromString(stem)
        } catch (failure: IllegalArgumentException) {
            return null
        }
        return if (id.toString() == stem) id else null
    }

    fun isPrivateFileName(name: String): Boolean = idFor(name) != null

    /** 内容文件名规则：非空、≤255 字节、不是 `.`/`..`、不含正斜杠、反斜杠与控制字符。 */
    fun validName(value: String): Boolean {
        if (value.isEmpty() || value == "." || value == "..") return false
        if (value.toByteArray(UTF_8).size > 255) return false
        if (value.contains("/") || value.contains("\\")) return false
        return value.none { it.isISOControl() }
    }

    fun isValidUtf8(bytes: ByteArray): Boolean = try {
        UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
        true
    } catch (failure: CharacterCodingException) {
        false
    }

    /**
     * 只读信封头里的 `pair` 摘要，用于入库前确认「这封密文确实属于当前配对」。
     * 任何格式问题都返回 null（调用方按不属于本配对处理）。
     */
   fun inspect(envelope: ByteArray, id: UUID): ByteArray? = try {
        val header = parseHeader(envelope, id)
        requireShape(envelope, header)
        val pair = base64Decode(textField(header, "pair"))
       if (pair.size == 32) pair else null
   } catch (failure: Exception) {
        null
    }

    /**
     * 封装一条私密内容。`identity` 的公钥必须等于 `pair.local.publicKey`，
     * 否则说明本机配对凭据与名片不一致，直接拒绝。
     */
    fun seal(
        kind: PrivateKind,
        name: String,
        content: ByteArray,
        id: UUID,
        pair: PrivatePair,
        identity: PrivateIdentity,
    ): ByteArray {
        if (content.size > MAX_PAYLOAD) throw PrivateCodecException(tr("内容超过上限。"))
        if (!validName(name)) throw PrivateCodecException(tr("文件名不受支持。"))
        if (!compressedPoint(identity.publicKey.w).contentEquals(pair.local.publicKey)) {
            throw PrivateCodecException(tr("本机密钥与配对名片不一致。"))
        }
        val meta = ("{" +
            jsonMember("kind", jsonQuote(kind.wire)) + "," +
            jsonMember("name", jsonQuote(name)) +
            "}").toByteArray(UTF_8)
        if (meta.size !in 1..MAX_METADATA_BYTES) throw PrivateCodecException(tr("内容描述过长。"))
        val plain = i2osp(meta.size, 4) + meta + content
        val length = plain.size
        val contentKey = ByteArray(32).also { random.nextBytes(it) }

        val remotePublic = publicKeyOf(decompressPoint(pair.remote.publicKey))
        val remoteEncap = authEncap(remotePublic, identity.privateKey, identity.publicKey)
        val remoteSchedule = keySchedule(
            remoteEncap.shared,
            info(pair.digest, id, length, pair.isFirst, own = false),
        )
        val remoteKey = gcmSeal(remoteSchedule[0], remoteSchedule[1], ByteArray(0), contentKey)

        val ownEncap = authEncap(identity.publicKey, identity.privateKey, identity.publicKey)
        val ownSchedule = keySchedule(
            ownEncap.shared,
            info(pair.digest, id, length, pair.isFirst, own = true),
        )
        val ownKey = gcmSeal(ownSchedule[0], ownSchedule[1], ByteArray(0), contentKey)

        val header = ("{" +
            jsonMember("fromFirst", if (pair.isFirst) "true" else "false") + "," +
            jsonMember("id", jsonQuote(id.toString().uppercase(Locale.ROOT))) + "," +
            jsonMember("length", length.toString()) + "," +
            jsonMember("ownEncapsulation", jsonQuote(base64(ownEncap.enc))) + "," +
            jsonMember("ownKey", jsonQuote(base64(ownKey))) + "," +
            jsonMember("pair", jsonQuote(base64(pair.digest))) + "," +
            jsonMember("remoteEncapsulation", jsonQuote(base64(remoteEncap.enc))) + "," +
            jsonMember("remoteKey", jsonQuote(base64(remoteKey))) +
            "}").toByteArray(UTF_8)
        if (header.size !in 1..MAX_HEADER_BYTES) throw PrivateCodecException(tr("信封头过长。"))

        val prefix = MAGIC + i2osp(header.size, 4) + header
        val aad = sha256(prefix)
        val out = ByteArrayOutputStream(prefix.size + length + 28 * chunks(length))
        out.write(prefix)
        var index = 0
        var offset = 0
        while (offset < length) {
            val end = minOf(offset + CHUNK, length)
            val nonce = ByteArray(12).also { random.nextBytes(it) }
            out.write(nonce)
            out.write(gcmSeal(contentKey, nonce, aad + i2osp(index, 4), plain.copyOfRange(offset, end)))
            offset = end
            index++
        }
        val envelope = out.toByteArray()
        if (envelope.size > MAX_ENVELOPE) throw PrivateCodecException(tr("信封超过上限。"))
        return envelope
    }

    /**
     * 打开一封私密信封。`outgoing` 必须与信封方向一致
     * （`header.fromFirst == pair.isFirst` 即本机发出），否则拒绝：
     * 方向混淆等于允许把对方密文当本机发出内容重放。
     */
    fun open(
        envelope: ByteArray,
        id: UUID,
        pair: PrivatePair,
        identity: PrivateIdentity,
        outgoing: Boolean,
    ): PrivateContent {
        val header = parseHeader(envelope, id)
        val pairBytes = base64Decode(textField(header, "pair"))
        if (pairBytes.size != 32 || !pairBytes.contentEquals(pair.digest)) {
            throw PrivateCodecException(tr("密文不属于当前配对。"))
        }
        val fromFirst = booleanField(header, "fromFirst")
        val own = fromFirst == pair.isFirst
        if (own != outgoing) throw PrivateCodecException(tr("密文方向与本机记录不一致。"))
        if (!compressedPoint(identity.publicKey.w).contentEquals(pair.local.publicKey)) {
            throw PrivateCodecException(tr("本机密钥与配对名片不一致。"))
        }
       val length = integral(header, "length")
        val body = requireShape(envelope, header)
       val enc = base64Decode(textField(header, if (own) "ownEncapsulation" else "remoteEncapsulation"))
        val sealedKey = base64Decode(textField(header, if (own) "ownKey" else "remoteKey"))
        if (enc.size != 65 || sealedKey.size != 48) throw PrivateCodecException(tr("信封密钥封装无效。"))
        val sender = if (own) identity.publicKey else publicKeyOf(decompressPoint(pair.remote.publicKey))
        val shared = authDecap(identity.publicKey, identity.privateKey, sender, enc)
        val schedule = keySchedule(shared, info(pair.digest, id, length, fromFirst, own))
        val contentKey = try {
            gcmOpen(schedule[0], schedule[1], ByteArray(0), sealedKey)
        } catch (failure: Exception) {
            throw PrivateCodecException(tr("内容密钥无法解封。"))
        }
        if (contentKey.size != 32) throw PrivateCodecException(tr("内容密钥长度无效。"))

        val aad = sha256(envelope.copyOfRange(0, body))
        val plain = ByteArray(length)
        var at = 0
        var offset = body
        var index = 0
        while (at < length) {
            val size = minOf(CHUNK, length - at) + 28
            val part = try {
                gcmOpen(
                    contentKey,
                    envelope.copyOfRange(offset, offset + 12),
                    aad + i2osp(index, 4),
                    envelope.copyOfRange(offset + 12, offset + size),
                )
            } catch (failure: Exception) {
                throw PrivateCodecException(tr("密文块校验失败。"))
            }
            if (part.size != size - 28) throw PrivateCodecException(tr("密文块长度无效。"))
            System.arraycopy(part, 0, plain, at, part.size)
            at += part.size
            offset += size
            index++
        }

        val metaSize = readInt(plain, 0)
        if (metaSize !in 1..MAX_METADATA_BYTES || 4 + metaSize >= plain.size) {
            throw PrivateCodecException(tr("内容描述无效。"))
        }
        if (plain.size - 4 - metaSize > MAX_PAYLOAD) throw PrivateCodecException(tr("内容超过上限。"))
        val meta = try {
            JSONObject(String(plain, 4, metaSize, UTF_8))
        } catch (failure: Exception) {
            throw PrivateCodecException(tr("内容描述无法解析。"))
        }
        requireKeys(meta, setOf("kind", "name"))
        val kind = PrivateKind.of(textField(meta, "kind"))
            ?: throw PrivateCodecException(tr("内容类型不受支持。"))
        val name = textField(meta, "name")
        if (!validName(name)) throw PrivateCodecException(tr("内容文件名不受支持。"))
        val payload = plain.copyOfRange(4 + metaSize, plain.size)
        if (kind == PrivateKind.TEXT && !isValidUtf8(payload)) {
            throw PrivateCodecException(tr("文字内容不是合法 UTF-8。"))
        }
        return PrivateContent(kind, name, payload)
    }

    // ------------------------------------------------------------------ 内部：信封头与 JSON

    private fun parseHeader(envelope: ByteArray, id: UUID): JSONObject {
        if (envelope.size < HEADER_PREFIX + 1 || envelope.size > MAX_ENVELOPE) {
            throw PrivateCodecException(tr("信封长度无效。"))
        }
        for (at in MAGIC.indices) {
            if (envelope[at] != MAGIC[at]) throw PrivateCodecException(tr("信封标识无效。"))
        }
        val headerSize = readInt(envelope, 5)
        if (headerSize !in 1..MAX_HEADER_BYTES) throw PrivateCodecException(tr("信封头长度无效。"))
        if (HEADER_PREFIX + headerSize > envelope.size) throw PrivateCodecException(tr("信封头越界。"))
        val header = try {
            JSONObject(String(envelope, HEADER_PREFIX, headerSize, UTF_8))
        } catch (failure: Exception) {
            throw PrivateCodecException(tr("信封头无法解析。"))
        }
        requireKeys(header, HEADER_KEYS)
        val headerID = try {
            UUID.fromString(textField(header, "id"))
        } catch (failure: Exception) {
            throw PrivateCodecException(tr("信封标识符无效。"))
        }
        if (headerID != id) throw PrivateCodecException(tr("信封标识符与记录不一致。"))
        return header
    }

    /**
     * 与 iOS `parse` 一致的整体形状校验：长度范围、两个封装（65 字节）与
     * 两个密钥（48 字节）的尺寸，以及总长度必须正好等于
     * 「头 + 载荷 + 每块 28 字节开销」。返回正文起点。
     */
    private fun requireShape(envelope: ByteArray, header: JSONObject): Int {
        val length = integral(header, "length")
        if (length < 6 || length > MAX_PAYLOAD + MAX_METADATA_BYTES + 4) {
            throw PrivateCodecException(tr("信封长度无效。"))
        }
        val ownEncap = base64Decode(textField(header, "ownEncapsulation"))
        val remoteEncap = base64Decode(textField(header, "remoteEncapsulation"))
        if (ownEncap.size != 65 || remoteEncap.size != 65) {
            throw PrivateCodecException(tr("信封密钥封装无效。"))
        }
        val ownKey = base64Decode(textField(header, "ownKey"))
        val remoteKey = base64Decode(textField(header, "remoteKey"))
        if (ownKey.size != 48 || remoteKey.size != 48) {
            throw PrivateCodecException(tr("信封密钥封装无效。"))
        }
        val body = HEADER_PREFIX + readInt(envelope, 5)
        if (envelope.size != body + length + 28 * chunks(length)) {
            throw PrivateCodecException(tr("信封长度与分块不一致。"))
        }
        return body
    }

   internal fun requireKeys(fields: JSONObject, keys: Set<String>) {
       for (key in keys) {
            if (!fields.has(key)) throw PrivateCodecException(tr("缺少字段 ") + key)
        }
    }

    internal fun textField(fields: JSONObject, key: String): String {
        val raw = fields.opt(key) ?: throw PrivateCodecException(tr("缺少字段 ") + key)
        if (raw !is String) throw PrivateCodecException(tr("字段类型无效：") + key)
        return raw
    }

    internal fun integral(fields: JSONObject, key: String): Int {
        val raw = fields.opt(key) ?: throw PrivateCodecException(tr("缺少字段 ") + key)
        if (raw !is Number) throw PrivateCodecException(tr("字段类型无效：") + key)
        val value = raw.toDouble()
        if (value != Math.floor(value) || value < 0 || value > Int.MAX_VALUE.toDouble()) {
            throw PrivateCodecException(tr("字段取值无效：") + key)
        }
        return value.toInt()
    }

    private fun booleanField(fields: JSONObject, key: String): Boolean {
        val raw = fields.opt(key) ?: throw PrivateCodecException(tr("缺少字段 ") + key)
        if (raw !is Boolean) throw PrivateCodecException(tr("字段类型无效：") + key)
        return raw
    }

    internal fun jsonMember(key: String, rawValue: String): String = jsonQuote(key) + ":" + rawValue

    internal fun jsonQuote(value: String): String {
        val out = StringBuilder(value.length + 2)
        out.append(QUOTE)
        for (char in value) {
            when (char.code) {
                0x22 -> out.append(ESCAPED_QUOTE)
                0x5C -> out.append(ESCAPED_BACKSLASH)
                0x08 -> out.append(ESCAPED_B)
                0x0C -> out.append(ESCAPED_F)
                0x0A -> out.append(ESCAPED_N)
                0x0D -> out.append(ESCAPED_R)
                0x09 -> out.append(ESCAPED_T)
                else -> if (char.code < 0x20) {
                    out.append(String.format(Locale.ROOT, ESCAPED_CONTROL, char.code))
                } else {
                    out.append(char)
                }
            }
        }
        return out.append(QUOTE).toString()
    }

    internal fun base64(value: ByteArray): String = Base64.getEncoder().encodeToString(value)

    internal fun base64Decode(value: String): ByteArray = try {
        Base64.getDecoder().decode(value)
    } catch (failure: IllegalArgumentException) {
        throw PrivateCodecException(tr("base64 无效。"))
    }

    internal fun compareUtf8(left: String, right: String): Int {
        val a = left.toByteArray(UTF_8)
        val b = right.toByteArray(UTF_8)
        val size = minOf(a.size, b.size)
        for (at in 0 until size) {
            val diff = (a[at].toInt() and 0xff) - (b[at].toInt() and 0xff)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    internal fun sha256(value: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(value)

    // ------------------------------------------------------------------ 内部：字节与曲线

    private fun chunks(length: Int): Int = if (length == 0) 0 else (length + CHUNK - 1) / CHUNK

    private fun i2osp(value: Int, size: Int): ByteArray {
        val out = ByteArray(size)
        var rest = value
        for (at in size - 1 downTo 0) {
            out[at] = (rest and 0xff).toByte()
            rest = rest ushr 8
        }
        return out
    }

    private fun readInt(value: ByteArray, at: Int): Int =
        ((value[at].toInt() and 0xff) shl 24) or
            ((value[at + 1].toInt() and 0xff) shl 16) or
            ((value[at + 2].toInt() and 0xff) shl 8) or
            (value[at + 3].toInt() and 0xff)

    private fun fixed(value: BigInteger, size: Int): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(size)
        if (raw.size > size) {
            System.arraycopy(raw, raw.size - size, out, 0, size)
        } else {
            System.arraycopy(raw, 0, out, size - raw.size, raw.size)
        }
        return out
    }

    internal fun uncompressedPoint(point: ECPoint): ByteArray =
        byteArrayOf(0x04) + fixed(point.affineX, 32) + fixed(point.affineY, 32)

    internal fun compressedPoint(point: ECPoint): ByteArray =
        byteArrayOf(if (point.affineY.testBit(0)) 0x03 else 0x02) + fixed(point.affineX, 32)

    /** 33 字节压缩点 → 曲线点；不在 P-256 上或格式不对一律抛异常。 */
    internal fun decompressPoint(value: ByteArray): ECPoint {
        if (value.size != 33 || (value[0] != 0x02.toByte() && value[0] != 0x03.toByte())) {
            throw PrivateCodecException(tr("公钥格式无效。"))
        }
        val curve = PARAMETERS.curve
        val prime = (curve.field as ECFieldFp).p
        val x = BigInteger(1, value.copyOfRange(1, 33))
        if (x >= prime) throw PrivateCodecException(tr("公钥坐标越界。"))
        val rhs = x.multiply(x).add(curve.a).multiply(x).add(curve.b).mod(prime)
        var y = rhs.modPow(prime.add(BigInteger.ONE).shiftRight(2), prime)
        if (y.multiply(y).mod(prime) != rhs) throw PrivateCodecException(tr("公钥不在曲线上。"))
        if (y.testBit(0) != (value[0] == 0x03.toByte())) y = prime.subtract(y)
        return ECPoint(x, y)
    }

    private fun publicKeyOf(point: ECPoint): ECPublicKey =
        KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, PARAMETERS)) as ECPublicKey

    private fun ecdh(mine: ECPrivateKey, theirs: ECPublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(mine)
        agreement.doPhase(theirs, true)
        return agreement.generateSecret()
    }

    // ------------------------------------------------------------------ 内部：HPKE（RFC 9180，Auth 模式）

    private fun info(pairDigest: ByteArray, id: UUID, length: Int, fromFirst: Boolean, own: Boolean):
        ByteArray =
        MAGIC + pairDigest + id.toString().uppercase(Locale.ROOT).toByteArray(UTF_8) +
            i2osp(length, 4) + byteArrayOf(if (fromFirst) 1 else 0, if (own) 1 else 0)

    private class Encap(val enc: ByteArray, val shared: ByteArray)

    private fun authEncap(
        recipient: ECPublicKey,
        senderPrivate: ECPrivateKey,
        senderPublic: ECPublicKey,
    ): Encap {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(PARAMETERS)
        val ephemeral = generator.generateKeyPair()
        val enc = uncompressedPoint((ephemeral.public as ECPublicKey).w)
        val dh = ecdh(ephemeral.private as ECPrivateKey, recipient) + ecdh(senderPrivate, recipient)
        val context = enc + uncompressedPoint(recipient.w) + uncompressedPoint(senderPublic.w)
        val prk = labeledExtract(KEM_SUITE, ByteArray(0), "eae_prk", dh)
        return Encap(enc, labeledExpand(KEM_SUITE, prk, "shared_secret", context, 32))
    }

    private fun authDecap(
        recipient: ECPublicKey,
        recipientPrivate: ECPrivateKey,
        senderPublic: ECPublicKey,
        enc: ByteArray,
    ): ByteArray {
        if (enc.size != 65 || enc[0] != 0x04.toByte()) throw PrivateCodecException(tr("封装公钥无效。"))
        val point = ECPoint(
            BigInteger(1, enc.copyOfRange(1, 33)),
            BigInteger(1, enc.copyOfRange(33, 65)),
        )
        val curve = PARAMETERS.curve
        val prime = (curve.field as ECFieldFp).p
        val x = point.affineX
        val y = point.affineY
        if (x >= prime || y >= prime) throw PrivateCodecException(tr("封装公钥越界。"))
        if (y.multiply(y).mod(prime) != x.multiply(x).add(curve.a).multiply(x).add(curve.b).mod(prime)) {
            throw PrivateCodecException(tr("封装公钥不在曲线上。"))
        }
        val dh = ecdh(recipientPrivate, publicKeyOf(point)) + ecdh(recipientPrivate, senderPublic)
        val context = enc + uncompressedPoint(recipient.w) + uncompressedPoint(senderPublic.w)
        val prk = labeledExtract(KEM_SUITE, ByteArray(0), "eae_prk", dh)
        return labeledExpand(KEM_SUITE, prk, "shared_secret", context, 32)
    }

    private fun extract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        return mac.doFinal(ikm)
    }

    private fun expand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var at = 0
        var previous = ByteArray(0)
        var counter = 1
        while (at < length) {
            mac.reset()
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val take = minOf(previous.size, length - at)
            System.arraycopy(previous, 0, out, at, take)
            at += take
            counter++
        }
        return out
    }

    private fun labeledExtract(suite: ByteArray, salt: ByteArray, label: String, ikm: ByteArray):
        ByteArray = extract(salt, "HPKE-v1".toByteArray(UTF_8) + suite + label.toByteArray(UTF_8) + ikm)

    private fun labeledExpand(
        suite: ByteArray,
        prk: ByteArray,
        label: String,
        info: ByteArray,
        length: Int,
    ): ByteArray = expand(
        prk,
        i2osp(length, 2) + "HPKE-v1".toByteArray(UTF_8) + suite + label.toByteArray(UTF_8) + info,
        length,
    )

    private fun keySchedule(shared: ByteArray, info: ByteArray): Array<ByteArray> {
        val pskIdHash = labeledExtract(HPKE_SUITE, ByteArray(0), "psk_id_hash", ByteArray(0))
        val infoHash = labeledExtract(HPKE_SUITE, ByteArray(0), "info_hash", info)
        val context = byteArrayOf(MODE_AUTH.toByte()) + pskIdHash + infoHash
        val secret = labeledExtract(HPKE_SUITE, shared, "secret", ByteArray(0))
        return arrayOf(
            labeledExpand(HPKE_SUITE, secret, "key", context, 32),
            labeledExpand(HPKE_SUITE, secret, "base_nonce", context, 12),
        )
    }

    private fun gcmSeal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plain)
    }

    private fun gcmOpen(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(sealed)
    }
}
