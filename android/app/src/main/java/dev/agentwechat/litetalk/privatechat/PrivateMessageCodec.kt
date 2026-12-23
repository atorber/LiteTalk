package dev.agentwechat.litetalk.privatechat

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Wire-compatible Android port of iOS `PrivateMessageCodec`:
 * - `XME1:` pairing cards with 33-byte compressed P-256 public key & canonical JSON
 * - SHA-256 pair digest & 16-byte grouped hex fingerprint
 * - `.xmepriv` envelope with RFC 9180 HPKE Auth mode (`DHKEM(P-256, HKDF-SHA256)`,
 *   `HKDF-SHA256`, `AES-256-GCM`) and 256 KiB chunked AES-256-GCM payload encryption.
 */
internal object PrivateMessageCodec {
    const val SUFFIX = ".xmepriv"
    const val MAX_ENVELOPE = 16 * 1024 * 1024
    const val MAX_PAYLOAD = 15 * 1024 * 1024
    const val CHUNK_SIZE = 256 * 1024
    private val MAGIC = byteArrayOf(0x58, 0x4D, 0x45, 0x50, 0x01)
    private val RANDOM = SecureRandom()

    /**
     * iOS 用 `JSONEncoder(outputFormatting: [.sortedKeys, .withoutEscapingSlashes])` 生成名片与信封头，
     * 而 Android 的 `JSONObject.quote` 会把 `/` 写成 `\/`。base64 里约一半的公钥/密钥含 `/`，于是配对摘要
     * （HPKE info 的一部分）和信封头字节与 iOS 不一致，跨端无法互相打开私密消息。
     * 这里按 Swift 的规则生成字符串字面量：只转义 JSON 必需字符，不转义 `/`。
     */
    private fun jsonString(value: String): String = buildString {
        append('"')
        for (character in value) {
            when (character) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (character < ' ') append(String.format("\\u%04x", character.code)) else append(character)
            }
        }
        append('"')
    }

    // NIST P-256 curve prime & b for compressed-point decompression.
    private val P256_P = BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16)
    private val P256_A = BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFC", 16)
    private val P256_B = BigInteger("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B", 16)
    private val P256_EXP = P256_P.add(BigInteger.ONE).shiftRight(2) // (p + 1) / 4 since p ≡ 3 (mod 4)

    enum class Kind(val wire: String, val title: String) {
        TEXT("text", "文字"),
        PICTURE("picture", "图片"),
        VIDEO("video", "视频"),
        VOICE("voice", "语音"),
        STICKER("sticker", "表情"),
        FILE("file", "文件");

        companion object {
            fun fromWire(value: String): Kind? = entries.firstOrNull { it.wire == value }
        }
    }

    data class Content(val kind: Kind, val name: String, val bytes: ByteArray)

    data class Card(
        val version: Int,
        val account: String,
        val peer: String,
        val publicKeyCompressed: ByteArray,
    ) {
        fun canonicalJson(): String = buildString {
            append('{')
            append("\"account\":").append(jsonString(account)).append(',')
            append("\"peer\":").append(jsonString(peer)).append(',')
            append("\"publicKey\":").append(jsonString(Base64.encodeToString(publicKeyCompressed, Base64.NO_WRAP))).append(',')
            append("\"version\":").append(version)
            append('}')
        }

        fun serialized(): String =
            "XME1:" + Base64.encodeToString(canonicalJson().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

        override fun equals(other: Any?): Boolean =
            other is Card && version == other.version && account == other.account &&
                peer == other.peer && publicKeyCompressed.contentEquals(other.publicKeyCompressed)

        override fun hashCode(): Int {
            var r = version
            r = 31 * r + account.hashCode()
            r = 31 * r + peer.hashCode()
            r = 31 * r + publicKeyCompressed.contentHashCode()
            return r
        }

        companion object {
            fun parse(raw: String, fromPeer: String, toAccount: String): Card {
                val trimmed = raw.trim()
                require(trimmed.toByteArray(Charsets.UTF_8).size <= 2048 && trimmed.startsWith("XME1:")) {
                    "配对卡格式无效"
                }
                val bytes = Base64.decode(trimmed.removePrefix("XME1:"), Base64.DEFAULT)
                val obj = JSONObject(String(bytes, Charsets.UTF_8))
                val version = obj.optInt("version", -1)
                val account = obj.optString("account")
                val peer = obj.optString("peer")
                val pk = Base64.decode(obj.getString("publicKey"), Base64.DEFAULT)
                require(version == 1 && account == fromPeer && peer == toAccount && fromPeer != toAccount && pk.size == 33) {
                    "配对卡与当前账号/联系人不匹配"
                }
                decompressP256PublicKey(pk) // validate point on curve
                return Card(version, account, peer, pk)
            }
        }
    }

    class Pair(val local: Card, val remote: Card) {
        val isFirst: Boolean
        val digest: ByteArray

        init {
            require(
                local.version == 1 && remote.version == 1 &&
                    local.account == remote.peer && local.peer == remote.account &&
                    local.account != remote.account &&
                    !local.publicKeyCompressed.contentEquals(remote.publicKeyCompressed),
            ) { "配对双方信息不匹配" }
            isFirst = compareUnsignedBytes(
                local.account.toByteArray(Charsets.UTF_8),
                remote.account.toByteArray(Charsets.UTF_8),
            ) < 0
            val pairArray = if (isFirst) {
                "[${local.canonicalJson()},${remote.canonicalJson()}]"
            } else {
                "[${remote.canonicalJson()},${local.canonicalJson()}]"
            }
            digest = sha256(pairArray.toByteArray(Charsets.UTF_8))
        }

        val fingerprint: String
            get() {
                val hex = digest.take(16).map { String.format("%02X", it.toInt() and 0xFF) }
                return (0 until hex.size step 2).joinToString(" ") { hex[it] + hex[it + 1] }
            }
    }

    fun generateP256KeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), RANDOM)
        return gen.generateKeyPair()
    }

    fun decodePrivateKey(pkcs8: ByteArray): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))

    fun compressP256PublicKey(pub: PublicKey): ByteArray {
        val ec = pub as ECPublicKey
        val x = bigIntTo32Bytes(ec.w.affineX)
        val prefix: Byte = if (ec.w.affineY.testBit(0)) 0x03 else 0x02
        return byteArrayOf(prefix) + x
    }

    fun uncompressedP256PublicKey(pub: PublicKey): ByteArray {
        val ec = pub as ECPublicKey
        return byteArrayOf(0x04) + bigIntTo32Bytes(ec.w.affineX) + bigIntTo32Bytes(ec.w.affineY)
    }

    fun decompressP256PublicKey(compressed: ByteArray): ECPublicKey {
        require(compressed.size == 33 && (compressed[0] == 0x02.toByte() || compressed[0] == 0x03.toByte())) {
            "无效的 P-256 压缩公钥"
        }
        val x = BigInteger(1, compressed.copyOfRange(1, 33))
        require(x < P256_P)
        val rhs = x.modPow(BigInteger.valueOf(3), P256_P)
            .add(P256_A.multiply(x))
            .add(P256_B)
            .mod(P256_P)
        var y = rhs.modPow(P256_EXP, P256_P)
        require(y.modPow(BigInteger.TWO, P256_P) == rhs) { "公钥不在 P-256 曲线上" }
        val wantOdd = compressed[0] == 0x03.toByte()
        if (y.testBit(0) != wantOdd) {
            y = P256_P.subtract(y)
        }
        val params = p256Spec()
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params)) as ECPublicKey
    }

    fun decodeUncompressedP256PublicKey(uncompressed: ByteArray): ECPublicKey {
        require(uncompressed.size == 65 && uncompressed[0] == 0x04.toByte()) { "无效的未压缩公钥" }
        val x = BigInteger(1, uncompressed.copyOfRange(1, 33))
        val y = BigInteger(1, uncompressed.copyOfRange(33, 65))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), p256Spec())) as ECPublicKey
    }

    fun filename(id: UUID): String = id.toString().lowercase() + SUFFIX

    fun idForFilename(name: String): UUID? {
        if (!name.endsWith(SUFFIX) || name.length != 36 + SUFFIX.length) return null
        return runCatching {
            val id = UUID.fromString(name.removeSuffix(SUFFIX))
            if (filename(id) == name) id else null
        }.getOrNull()
    }

    /** Seal plaintext content into an iOS-compatible `.xmepriv` envelope. */
    fun seal(content: Content, id: UUID, pair: Pair, localPrivateKey: PrivateKey): ByteArray {
        require(content.bytes.size in 1..MAX_PAYLOAD) { "内容体积超出私密消息上限" }
        require(validName(content.name)) { "文件名不合法" }
        val metaJson = "{\"kind\":${jsonString(content.kind.wire)},\"name\":${jsonString(content.name)}}"
            .toByteArray(Charsets.UTF_8)
        require(metaJson.size <= 2048)
        val plain = u32be(metaJson.size) + metaJson + content.bytes
        val contentKey = ByteArray(32).also(RANDOM::nextBytes)

        val remotePub = decompressP256PublicKey(pair.remote.publicKeyCompressed)
        val localPub = decompressP256PublicKey(pair.local.publicKeyCompressed)
        val (remoteEnc, remoteSealedKey) = hpkeAuthSeal(
            recipientPub = remotePub,
            senderPriv = localPrivateKey,
            senderPub = localPub,
            info = hpkeInfo(pair, id, plain.size, pair.isFirst, own = false),
            plaintext = contentKey,
        )
        val (ownEnc, ownSealedKey) = hpkeAuthSeal(
            recipientPub = localPub,
            senderPriv = localPrivateKey,
            senderPub = localPub,
            info = hpkeInfo(pair, id, plain.size, pair.isFirst, own = true),
            plaintext = contentKey,
        )

        val headerJson = buildString {
            append('{')
            append("\"fromFirst\":").append(pair.isFirst).append(',')
            append("\"id\":").append(jsonString(id.toString().uppercase())).append(',')
            append("\"length\":").append(plain.size).append(',')
            append("\"ownEncapsulation\":").append(jsonString(Base64.encodeToString(ownEnc, Base64.NO_WRAP))).append(',')
            append("\"ownKey\":").append(jsonString(Base64.encodeToString(ownSealedKey, Base64.NO_WRAP))).append(',')
            append("\"pair\":").append(jsonString(Base64.encodeToString(pair.digest, Base64.NO_WRAP))).append(',')
            append("\"remoteEncapsulation\":").append(jsonString(Base64.encodeToString(remoteEnc, Base64.NO_WRAP))).append(',')
            append("\"remoteKey\":").append(jsonString(Base64.encodeToString(remoteSealedKey, Base64.NO_WRAP)))
            append('}')
        }.toByteArray(Charsets.UTF_8)

        val prefix = MAGIC + u32be(headerJson.size) + headerJson
        val aadBase = sha256(prefix)
        val chunks = mutableListOf(prefix)
        var index = 0
        var offset = 0
        val aesKey = SecretKeySpec(contentKey, "AES")
        while (offset < plain.size) {
            val end = minOf(offset + CHUNK_SIZE, plain.size)
            val part = plain.copyOfRange(offset, end)
            val nonce = ByteArray(12).also(RANDOM::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, nonce))
            cipher.updateAAD(aadBase + u32be(index))
            val ct = cipher.doFinal(part)
            chunks += (nonce + ct)
            offset = end
            index++
        }
        val total = chunks.sumOf { it.size }
        require(total <= MAX_ENVELOPE)
        val out = ByteArray(total)
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, out, pos, c.size)
            pos += c.size
        }
        return out
    }

    /** Open and authenticate an iOS/Android `.xmepriv` envelope. */
    fun open(data: ByteArray, id: UUID, pair: Pair, localPrivateKey: PrivateKey, outgoing: Boolean): Content {
        require(data.size in 10..MAX_ENVELOPE && data.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            "私密消息信封损坏"
        }
        val headerSize = readU32be(data, MAGIC.size)
        val start = MAGIC.size + 4
        require(headerSize in 1..2048 && start + headerSize <= data.size) { "私密消息头损坏" }
        val headerObj = JSONObject(String(data.copyOfRange(start, start + headerSize), Charsets.UTF_8))
        val headerId = UUID.fromString(headerObj.getString("id"))
        val headerPair = Base64.decode(headerObj.getString("pair"), Base64.DEFAULT)
        val fromFirst = headerObj.getBoolean("fromFirst")
        val plainLen = headerObj.getInt("length")
        require(headerId == id && headerPair.contentEquals(pair.digest)) { "配对凭据不匹配" }
        val own = fromFirst == pair.isFirst
        require(own == outgoing) { "消息方向校验失败" }

        val enc = Base64.decode(headerObj.getString(if (own) "ownEncapsulation" else "remoteEncapsulation"), Base64.DEFAULT)
        val sealedKey = Base64.decode(headerObj.getString(if (own) "ownKey" else "remoteKey"), Base64.DEFAULT)
        val senderPub = decompressP256PublicKey(if (own) pair.local.publicKeyCompressed else pair.remote.publicKeyCompressed)
        val recipientPub = decompressP256PublicKey(pair.local.publicKeyCompressed)
        val contentKey = hpkeAuthOpen(
            enc = enc,
            recipientPriv = localPrivateKey,
            recipientPub = recipientPub,
            senderPub = senderPub,
            info = hpkeInfo(pair, id, plainLen, fromFirst, own = own),
            ciphertext = sealedKey,
        )

        val prefix = data.copyOfRange(0, start + headerSize)
        val aadBase = sha256(prefix)
        val aesKey = SecretKeySpec(contentKey, "AES")
        val plainOut = ByteArray(plainLen)
        var dataOffset = start + headerSize
        var plainOffset = 0
        var chunkIdx = 0
        while (plainOffset < plainLen) {
            val partPlainLen = minOf(CHUNK_SIZE, plainLen - plainOffset)
            val blockLen = 12 + partPlainLen + 16
            require(dataOffset + blockLen <= data.size) { "密文长度不足" }
            val nonce = data.copyOfRange(dataOffset, dataOffset + 12)
            val ct = data.copyOfRange(dataOffset + 12, dataOffset + blockLen)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(128, nonce))
            cipher.updateAAD(aadBase + u32be(chunkIdx))
            val dec = cipher.doFinal(ct)
            System.arraycopy(dec, 0, plainOut, plainOffset, dec.size)
            dataOffset += blockLen
            plainOffset += dec.size
            chunkIdx++
        }
        val metaLen = readU32be(plainOut, 0)
        require(metaLen in 2..2048 && 4 + metaLen <= plainOut.size)
        val meta = JSONObject(String(plainOut.copyOfRange(4, 4 + metaLen), Charsets.UTF_8))
        val kind = Kind.fromWire(meta.getString("kind")) ?: error("未知私密内容类型")
        val name = meta.getString("name")
        require(validName(name))
        return Content(kind, name, plainOut.copyOfRange(4 + metaLen, plainOut.size))
    }

    // --- RFC 9180 HPKE Auth Mode: DHKEM(P-256, HKDF-SHA256) / HKDF-SHA256 / AES-256-GCM ---

    private val KEM_SUITE_ID = "KEM".toByteArray() + byteArrayOf(0x00, 0x10)
    private val HPKE_SUITE_ID = "HPKE".toByteArray() + byteArrayOf(0x00, 0x10, 0x00, 0x01, 0x00, 0x02)

    private fun hpkeAuthSeal(
        recipientPub: ECPublicKey,
        senderPriv: PrivateKey,
        senderPub: ECPublicKey,
        info: ByteArray,
        plaintext: ByteArray,
    ): kotlin.Pair<ByteArray, ByteArray> {
        val eph = generateP256KeyPair()
        val enc = uncompressedP256PublicKey(eph.public)
        val pkR = uncompressedP256PublicKey(recipientPub)
        val pkS = uncompressedP256PublicKey(senderPub)
        val dh1 = ecdh(eph.private, recipientPub)
        val dh2 = ecdh(senderPriv, recipientPub)
        val sharedSecret = extractAndExpand(dh1 + dh2, enc + pkR + pkS)
        val (key, baseNonce) = keyScheduleAuth(sharedSecret, info)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, baseNonce))
        return enc to cipher.doFinal(plaintext)
    }

    private fun hpkeAuthOpen(
        enc: ByteArray,
        recipientPriv: PrivateKey,
        recipientPub: ECPublicKey,
        senderPub: ECPublicKey,
        info: ByteArray,
        ciphertext: ByteArray,
    ): ByteArray {
        val ephPub = decodeUncompressedP256PublicKey(enc)
        val pkR = uncompressedP256PublicKey(recipientPub)
        val pkS = uncompressedP256PublicKey(senderPub)
        val dh1 = ecdh(recipientPriv, ephPub)
        val dh2 = ecdh(recipientPriv, senderPub)
        val sharedSecret = extractAndExpand(dh1 + dh2, enc + pkR + pkS)
        val (key, baseNonce) = keyScheduleAuth(sharedSecret, info)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, baseNonce))
        return cipher.doFinal(ciphertext)
    }

    private fun extractAndExpand(dh: ByteArray, kemContext: ByteArray): ByteArray {
        val eaePrk = labeledExtract(ByteArray(0), KEM_SUITE_ID, "eae_prk", dh)
        return labeledExpand(eaePrk, KEM_SUITE_ID, "shared_secret", kemContext, 32)
    }

    private fun keyScheduleAuth(sharedSecret: ByteArray, info: ByteArray): kotlin.Pair<ByteArray, ByteArray> {
        val modeAuth: Byte = 0x02
        val pskIdHash = labeledExtract(ByteArray(0), HPKE_SUITE_ID, "psk_id_hash", ByteArray(0))
        val infoHash = labeledExtract(ByteArray(0), HPKE_SUITE_ID, "info_hash", info)
        val ctx = byteArrayOf(modeAuth) + pskIdHash + infoHash
        val secret = labeledExtract(sharedSecret, HPKE_SUITE_ID, "secret", ByteArray(0))
        val key = labeledExpand(secret, HPKE_SUITE_ID, "key", ctx, 32)
        val nonce = labeledExpand(secret, HPKE_SUITE_ID, "base_nonce", ctx, 12)
        return key to nonce
    }

    private fun labeledExtract(salt: ByteArray, suiteId: ByteArray, label: String, ikm: ByteArray): ByteArray {
        val labeledIkm = "HPKE-v1".toByteArray() + suiteId + label.toByteArray() + ikm
        return hmacSha256(if (salt.isEmpty()) ByteArray(32) else salt, labeledIkm)
    }

    private fun labeledExpand(prk: ByteArray, suiteId: ByteArray, label: String, info: ByteArray, length: Int): ByteArray {
        val lBytes = byteArrayOf(((length shr 8) and 0xFF).toByte(), (length and 0xFF).toByte())
        val labeledInfo = lBytes + "HPKE-v1".toByteArray() + suiteId + label.toByteArray() + info
        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter: Byte = 1
        while (offset < length) {
            t = hmacSha256(prk, t + labeledInfo + byteArrayOf(counter))
            val take = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, take)
            offset += take
            counter++
        }
        return out
    }

    private fun ecdh(priv: PrivateKey, pub: PublicKey): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(priv)
        ka.doPhase(pub, true)
        return ka.generateSecret()
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    private fun hpkeInfo(pair: Pair, id: UUID, length: Int, fromFirst: Boolean, own: Boolean): ByteArray =
        MAGIC + pair.digest + id.toString().uppercase().toByteArray(Charsets.UTF_8) + u32be(length) +
            byteArrayOf(if (fromFirst) 1 else 0, if (own) 1 else 0)

    private fun validName(name: String): Boolean =
        name.isNotEmpty() && name.toByteArray(Charsets.UTF_8).size <= 255 &&
            name != "." && name != ".." && !name.contains('/') && !name.contains('\\') &&
            name.none { it.isISOControl() }

    private fun p256Spec(): ECParameterSpec {
        val p = AlgorithmParameters.getInstance("EC")
        p.init(ECGenParameterSpec("secp256r1"))
        return p.getParameterSpec(ECParameterSpec::class.java)
    }

    private fun bigIntTo32Bytes(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(32)
        if (raw.size >= 32) {
            System.arraycopy(raw, raw.size - 32, out, 0, 32)
        } else {
            System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
        }
        return out
    }

    private fun u32be(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()
    private fun readU32be(data: ByteArray, offset: Int): Int = ByteBuffer.wrap(data, offset, 4).int

    private fun compareUnsignedBytes(a: ByteArray, b: ByteArray): Int {
        val min = minOf(a.size, b.size)
        for (i in 0 until min) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }
}
