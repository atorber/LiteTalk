package dev.agentwechat.litetalk.privatechat

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.math.BigInteger
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 跨实现互操作：`assets/private-message-kat.json` 是 iOS `PrivateMessageCodec`（Swift）生成的已知答案
 * （固定 P-256 标量、双方名片、三条密文，其中一条跨三个 256 KiB 块）。这里只用它验证 Kotlin
 * 的 `open`，再验证双向 seal/open 与各条拒绝路径；向量里的密钥只用于测试，不进生产代码。
 */
@RunWith(AndroidJUnit4::class)
class PrivateMessageCodecTest {
    private class Party(val account: String, val peer: String, val identity: PrivateIdentity, val card: PrivateCard)

    private class Vector(val id: UUID, val kind: PrivateKind, val name: String, val bytes: ByteArray, val envelope: ByteArray)

    private val kat: JSONObject by lazy {
        val raw = InstrumentationRegistry.getInstrumentation().context.assets
            .open("private-message-kat.json").use { it.readBytes() }
        JSONObject(String(raw, Charsets.UTF_8))
    }

    private fun party(key: String): Party {
        val fields = kat.getJSONObject(key)
        return Party(
            fields.getString("account"),
            fields.getString("peer"),
            PrivateKeys.fromScalar(BigInteger(fields.getString("private"), 16), hex(fields.getString("public"))),
            PrivateCard.parse(fields.getString("cardB64"), fields.getString("account"), fields.getString("peer")),
        )
    }

    private fun vectors(): List<Vector> {
        val array = kat.getJSONArray("vectors")
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            Vector(
                UUID.fromString(item.getString("id")),
                PrivateKind.of(item.getString("kind"))!!,
                item.getString("name"),
                hex(item.getString("bytes")),
                hex(item.getString("envelope")),
            )
        }
    }

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { index -> value.substring(index * 2, index * 2 + 2).toInt(16).toByte() }

    private fun expectRejection(block: () -> Any?) {
        try {
            block()
            fail("Must be rejected")
        } catch (_: PrivateCodecException) {
        }
    }

    @Test fun pairDigestAndFirstFlagMatchTheSwiftVector() {
        val alice = party("a")
        val bob = party("b")
        val fromAlice = PrivatePair(alice.card, bob.card)
        val fromBob = PrivatePair(bob.card, alice.card)
        assertTrue(kat.getBoolean("isFirst"))
        assertTrue(fromAlice.isFirst)
        assertFalse(fromBob.isFirst)
        assertEquals(kat.getString("pairDigest"), PrivateVault.hex(fromAlice.digest))
        assertTrue(fromAlice.digest.contentEquals(fromBob.digest))
        assertEquals("D157 E61D 2B33 0FFB 0C68 74F7 8D36 B8F5 9224 4EAF 801B 8805 5539 80FC 8735 DA3A", fromAlice.fingerprint)
    }

    @Test fun swiftVectorsOpenOnAndroidForBothParties() {
        val alice = party("a")
        val bob = party("b")
        val fromAlice = PrivatePair(alice.card, bob.card)
        val fromBob = PrivatePair(bob.card, alice.card)
        val vectors = vectors()
        assertEquals(listOf(602, 594, 600641), vectors.map { it.envelope.size })
        for (vector in vectors) {
            val own = PrivateMessageCodec.open(vector.envelope, vector.id, fromAlice, alice.identity, outgoing = true)
            assertEquals(vector.kind, own.kind)
            assertEquals(vector.name, own.name)
            assertArrayEquals(vector.bytes, own.bytes)
            val received = PrivateMessageCodec.open(vector.envelope, vector.id, fromBob, bob.identity, outgoing = false)
            assertEquals(vector.kind, received.kind)
            assertEquals(vector.name, received.name)
            assertArrayEquals(vector.bytes, received.bytes)
        }
    }

    @Test fun androidSealOpensForSenderAndRecipientInBothDirections() {
        val alice = party("a")
        val bob = party("b")
        val fromAlice = PrivatePair(alice.card, bob.card)
        val fromBob = PrivatePair(bob.card, alice.card)
        val id = UUID.randomUUID()
        val text = "android → swift 你好".toByteArray(Charsets.UTF_8)
        val sealedByAlice = PrivateMessageCodec.seal(PrivateKind.TEXT, "文字.txt", text, id, fromAlice, alice.identity)
        assertArrayEquals(text, PrivateMessageCodec.open(sealedByAlice, id, fromAlice, alice.identity, outgoing = true).bytes)
        assertArrayEquals(text, PrivateMessageCodec.open(sealedByAlice, id, fromBob, bob.identity, outgoing = false).bytes)
        val sealedByBob = PrivateMessageCodec.seal(PrivateKind.TEXT, "回复.txt", text, id, fromBob, bob.identity)
        assertArrayEquals(text, PrivateMessageCodec.open(sealedByBob, id, fromBob, bob.identity, outgoing = true).bytes)
        assertArrayEquals(text, PrivateMessageCodec.open(sealedByBob, id, fromAlice, alice.identity, outgoing = false).bytes)
    }

    @Test fun multiChunkPayloadRoundTripsAndKeepsTheSwiftEnvelopeShape() {
        val alice = party("a")
        val bob = party("b")
        val fromAlice = PrivatePair(alice.card, bob.card)
        val fromBob = PrivatePair(bob.card, alice.card)
        val swift = vectors().single { it.bytes.size == 600_000 }
        val sealed = PrivateMessageCodec.seal(PrivateKind.FILE, swift.name, swift.bytes, swift.id, fromAlice, alice.identity)
        // 信封 = 9 字节前缀 + 信封头 + 每块 28 字节开销 + 明文；明文 = 4 字节长度 + 元数据 + 内容。
        val metaSize = "{\"kind\":\"file\",\"name\":\"notes.bin\"}".toByteArray(Charsets.UTF_8).size
        val plain = 4 + metaSize + swift.bytes.size
        val chunks = (plain + PrivateMessageCodec.CHUNK - 1) / PrivateMessageCodec.CHUNK
        assertEquals(3, chunks)
        assertTrue(sealed.size - (9 + plain + 28 * chunks) in 1..PrivateMessageCodec.MAX_HEADER_BYTES)
        assertTrue(sealed.size in (swift.envelope.size - 64)..(swift.envelope.size + 64))
        assertArrayEquals(swift.bytes, PrivateMessageCodec.open(sealed, swift.id, fromBob, bob.identity, outgoing = false).bytes)
        // 恰好一块与多一个字节：信封只多出 1 字节内容与 28 字节新块开销。
        val oneChunk = ByteArray(PrivateMessageCodec.CHUNK - 4 - metaSize) { 7 }
        val first = PrivateMessageCodec.seal(PrivateKind.FILE, swift.name, oneChunk, UUID.randomUUID(), fromAlice, alice.identity)
        val second = PrivateMessageCodec.seal(PrivateKind.FILE, swift.name, oneChunk + ByteArray(1) { 7 }, UUID.randomUUID(), fromAlice, alice.identity)
        assertEquals(29, second.size - first.size)
    }

    @Test fun wrongIdTamperDirectionAndForeignKeysAreRejected() {
        val alice = party("a")
        val bob = party("b")
        val fromAlice = PrivatePair(alice.card, bob.card)
        val vector = vectors().first()
        val tampered = vector.envelope.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        expectRejection { PrivateMessageCodec.open(vector.envelope, UUID.randomUUID(), fromAlice, alice.identity, outgoing = true) }
        expectRejection { PrivateMessageCodec.open(tampered, vector.id, fromAlice, alice.identity, outgoing = true) }
        expectRejection { PrivateMessageCodec.open(vector.envelope, vector.id, fromAlice, alice.identity, outgoing = false) }
        expectRejection { PrivateMessageCodec.open(vector.envelope, vector.id, fromAlice, PrivateKeys.generate(), outgoing = true) }
        expectRejection { PrivateMessageCodec.open(vector.envelope.copyOf(40), vector.id, fromAlice, alice.identity, outgoing = true) }
        expectRejection { PrivateMessageCodec.open(vector.envelope.copyOf().also { it[0] = 0 }, vector.id, fromAlice, alice.identity, outgoing = true) }
    }

    @Test fun inspectReadsOnlyThePairDigestOfAMatchingEnvelope() {
        val alice = party("a")
        val bob = party("b")
        val pair = PrivatePair(alice.card, bob.card)
        val vector = vectors().first()
        assertTrue(PrivateMessageCodec.inspect(vector.envelope, vector.id)!!.contentEquals(pair.digest))
        assertNull(PrivateMessageCodec.inspect(vector.envelope, UUID.randomUUID()))
        assertNull(PrivateMessageCodec.inspect(vector.envelope.copyOf(40), vector.id))
        // 只读信封头：密文块被改写后摘要仍然读得到，所以入库后还要靠 bytes() 的摘要校验兜底。
        val tampered = vector.envelope.copyOf().also { it[it.size - 1] = 1 }
        assertTrue(PrivateMessageCodec.inspect(tampered, vector.id)!!.contentEquals(pair.digest))
    }

    @Test fun sealedEnvelopeIsBoundToItsPair() {
        val alice = party("a")
        val bob = party("b")
        val stranger = PrivateCard(bob.account, alice.account, alice.card.publicKey)
        val fromAlice = PrivatePair(alice.card, bob.card)
        val id = UUID.randomUUID()
        val sealed = PrivateMessageCodec.seal(PrivateKind.TEXT, "a.txt", byteArrayOf(1), id, fromAlice, alice.identity)
        expectRejection { PrivateMessageCodec.open(sealed, id, PrivatePair(alice.card, stranger), alice.identity, outgoing = true) }
        expectRejection { PrivateMessageCodec.seal(PrivateKind.TEXT, "a.txt", byteArrayOf(1), id, PrivatePair(bob.card, alice.card), alice.identity) }
    }

    @Test fun filenameAndContentNameRulesAreStrict() {
        val id = UUID.fromString("11111111-1111-4111-8111-111111111111")
        assertEquals("11111111-1111-4111-8111-111111111111.xmepriv", PrivateMessageCodec.filename(id))
        assertEquals(id, PrivateMessageCodec.idFor(PrivateMessageCodec.filename(id)))
        assertTrue(PrivateMessageCodec.isPrivateFileName(PrivateMessageCodec.filename(id)))
        assertNull(PrivateMessageCodec.idFor("11111111-1111-4111-8111-111111111112.xmepriv"))
        assertNull(PrivateMessageCodec.idFor("11111111-1111-4111-8111-111111111111.xmepriv.bak"))
        assertNull(PrivateMessageCodec.idFor("notes.bin"))
        for (valid in listOf("notes.bin", "图片.jpg", "a\"b")) assertTrue(valid, PrivateMessageCodec.validName(valid))
        for (invalid in listOf("", ".", "..", "a/b", "a\\b", "a\nb", "x".repeat(256))) {
            assertFalse(invalid, PrivateMessageCodec.validName(invalid))
            expectRejection { PrivateMessageCodec.seal(PrivateKind.FILE, invalid, byteArrayOf(1), id, PrivatePair(party("a").card, party("b").card), party("a").identity) }
        }
    }

    @Test fun cardParseBindsTheCardToItsIssuerAndRecipient() {
        val alice = party("a")
        val bob = party("b")
        assertEquals(bob.account, bob.card.account)
        assertEquals(alice.account, bob.card.peer)
        expectRejection { PrivateCard.parse(kat.getJSONObject("b").getString("cardB64"), alice.account, bob.account) }
        expectRejection { PrivateCard.parse("XME1:" + PrivateMessageCodec.base64("{\"account\":\"x\"}".toByteArray()), bob.account, alice.account) }
        assertArrayEquals(hex(kat.getJSONObject("b").getString("public")), bob.card.publicKey)
        assertTrue(PrivateKeys.matches(alice.identity))
        assertTrue(PrivateKeys.matches(bob.identity))
    }
}
