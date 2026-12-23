package dev.agentwechat.litetalk.privatechat

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import java.util.UUID
import javax.crypto.KeyAgreement
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 跨实现互操作：`assets/private-message-kat.json` 是 iOS `PrivateMessageCodec`（Swift）生成的已知答案
 * （固定 P-256 标量、双方名片、三条密文，其中一条跨三个 256 KiB 块）。这里只用它验证 Kotlin 的 `open`，
 * 再验证双向 seal/open 与各条拒绝路径；向量里的密钥只用于测试，不进生产代码。
 */
@RunWith(AndroidJUnit4::class)
class PrivateMessageCodecInteropTest {
    private class Party(val account: String, val peer: String, val privateKey: PrivateKey, val card: PrivateMessageCodec.Card)

    private class Vector(
        val label: String,
        val id: UUID,
        val content: PrivateMessageCodec.Content,
        val envelope: ByteArray,
    )

    private val kat: JSONObject by lazy {
        val raw = InstrumentationRegistry.getInstrumentation().context.assets
            .open("private-message-kat.json").use { it.readBytes() }
        JSONObject(String(raw, Charsets.UTF_8))
    }

    private fun party(key: String): Party {
        val fields = kat.getJSONObject(key)
        val account = fields.getString("account")
        val peer = fields.getString("peer")
        val parameters = AlgorithmParameters.getInstance("EC")
            .apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)
        val privateKey = KeyFactory.getInstance("EC")
            .generatePrivate(ECPrivateKeySpec(BigInteger(fields.getString("private"), 16), parameters))
        return Party(account, peer, privateKey, PrivateMessageCodec.Card.parse(fields.getString("cardB64"), account, peer))
    }

    private fun vectors(): List<Vector> {
        val array = kat.getJSONArray("vectors")
        return (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            Vector(
                item.getString("label"),
                UUID.fromString(item.getString("id")),
                PrivateMessageCodec.Content(
                    PrivateMessageCodec.Kind.fromWire(item.getString("kind"))!!,
                    item.getString("name"),
                    hex(item.getString("bytes")),
                ),
                hex(item.getString("envelope")),
            )
        }
    }

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { index -> value.substring(index * 2, index * 2 + 2).toInt(16).toByte() }

    private fun cardFrom(json: JSONObject): String =
        "XME1:" + Base64.encodeToString(json.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    @Test
    fun pairDigestFingerprintAndFirstFlagMatchTheSwiftVector() {
        val alice = party("a")
        val bob = party("b")
        val fromAlice = PrivateMessageCodec.Pair(alice.card, bob.card)
        val fromBob = PrivateMessageCodec.Pair(bob.card, alice.card)
        assertTrue(kat.getBoolean("isFirst"))
        assertTrue(fromAlice.isFirst)
        assertFalse(fromBob.isFirst)
        assertEquals(kat.getString("pairDigest"), fromAlice.digest.joinToString("") { "%02x".format(it) })
        assertTrue(fromAlice.digest.contentEquals(fromBob.digest))
        val expected = kat.getString("pairDigest").take(32).uppercase().chunked(4).joinToString(" ")
        assertEquals(expected, fromAlice.fingerprint)
        assertEquals(8, fromAlice.fingerprint.split(" ").size)
    }

    @Test
    fun cardsRoundTripAndTheKatKeysBelongTogether() {
        val alice = party("a")
        val bob = party("b")
        assertEquals(1, alice.card.version)
        assertEquals(alice.account, alice.card.account)
        assertEquals(alice.peer, alice.card.peer)
        assertEquals(alice.card, PrivateMessageCodec.Card.parse(alice.card.serialized(), alice.account, alice.peer))
        assertTrue(alice.card.publicKeyCompressed.contentEquals(hex(kat.getJSONObject("a").getString("public"))))
        assertTrue(bob.card.publicKeyCompressed.contentEquals(hex(kat.getJSONObject("b").getString("public"))))

        // iOS 用 .withoutEscapingSlashes；Android 的 JSONObject.quote 会写 \/，名片必须逐字节一致。
        assertFalse(alice.card.canonicalJson().contains("\\/"))
        val canonical = JSONObject(alice.card.canonicalJson())
        assertEquals(setOf("account", "peer", "publicKey", "version"), canonical.keys().asSequence().toSet())
        assertEquals(alice.account, canonical.getString("account"))
        assertEquals(alice.peer, canonical.getString("peer"))
        assertEquals(1, canonical.getInt("version"))
        assertEquals(33, Base64.decode(canonical.getString("publicKey"), Base64.DEFAULT).size)

        val alicePublic = PrivateMessageCodec.decompressP256PublicKey(alice.card.publicKeyCompressed)
        val bobPublic = PrivateMessageCodec.decompressP256PublicKey(bob.card.publicKeyCompressed)
        val fromAlice = KeyAgreement.getInstance("ECDH")
            .apply { init(alice.privateKey); doPhase(bobPublic, true) }.generateSecret()
        val fromBob = KeyAgreement.getInstance("ECDH")
            .apply { init(bob.privateKey); doPhase(alicePublic, true) }.generateSecret()
        assertArrayEquals(fromAlice, fromBob)

        val uncompressed = PrivateMessageCodec.uncompressedP256PublicKey(alicePublic)
        assertEquals(65, uncompressed.size)
        assertEquals(0x04.toByte(), uncompressed[0])
        val reloaded = PrivateMessageCodec.decodeUncompressedP256PublicKey(uncompressed)
        assertTrue(PrivateMessageCodec.compressP256PublicKey(reloaded).contentEquals(alice.card.publicKeyCompressed))
    }

    @Test
    fun cardParseRejectsForeignAndMalformedCards() {
        val alice = party("a")
        val raw = alice.card.serialized()
        assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.Card.parse(raw, alice.peer, alice.account)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.Card.parse(raw, alice.account, alice.account)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.Card.parse("XME2:" + raw.removePrefix("XME1:"), alice.account, alice.peer)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.Card.parse("not a card", alice.account, alice.peer)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.Card.parse("XME1:" + "A".repeat(2100), alice.account, alice.peer)
        }
        val otherVersion = cardFrom(JSONObject(alice.card.canonicalJson()).put("version", 2))
        assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.Card.parse(otherVersion, alice.account, alice.peer)
        }
        val shortKey = cardFrom(
            JSONObject(alice.card.canonicalJson())
                .put("publicKey", Base64.encodeToString(ByteArray(32), Base64.NO_WRAP)),
        )
        assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.Card.parse(shortKey, alice.account, alice.peer)
        }
    }

    @Test
    fun pairRejectsMismatchedSides() {
        val alice = party("a")
        val bob = party("b")
        assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.Pair(alice.card, alice.card)
        }
        val stranger = PrivateMessageCodec.Card(1, "wxid_carol", "wxid_alice", bob.card.publicKeyCompressed)
        assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.Pair(alice.card, stranger)
        }
        val sameKey = PrivateMessageCodec.Card(1, bob.account, bob.peer, alice.card.publicKeyCompressed)
        assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.Pair(alice.card, sameKey)
        }
    }

    @Test
    fun knownAnswerEnvelopesOpenOnBothSidesAndFreshSealsMatchTheirLength() {
        val alice = party("a")
        val bob = party("b")
        val fromAlice = PrivateMessageCodec.Pair(alice.card, bob.card)
        val fromBob = PrivateMessageCodec.Pair(bob.card, alice.card)
        val vectors = vectors()
        assertEquals(listOf("text-ascii", "picture-name", "two-chunks"), vectors.map { it.label })

        for (vector in vectors) {
            val byAlice = PrivateMessageCodec.open(vector.envelope, vector.id, fromAlice, alice.privateKey, outgoing = true)
            assertEquals(vector.label, vector.content.kind, byAlice.kind)
            assertEquals(vector.label, vector.content.name, byAlice.name)
            assertArrayEquals(vector.label, vector.content.bytes, byAlice.bytes)
            val byBob = PrivateMessageCodec.open(vector.envelope, vector.id, fromBob, bob.privateKey, outgoing = false)
            assertEquals(vector.label, vector.content.kind, byBob.kind)
            assertEquals(vector.label, vector.content.name, byBob.name)
            assertArrayEquals(vector.label, vector.content.bytes, byBob.bytes)

            val sealed = PrivateMessageCodec.seal(vector.content, vector.id, fromAlice, alice.privateKey)
            assertEquals(vector.label, vector.envelope.size, sealed.size)
            val roundTripAlice = PrivateMessageCodec.open(sealed, vector.id, fromAlice, alice.privateKey, outgoing = true)
            val roundTripBob = PrivateMessageCodec.open(sealed, vector.id, fromBob, bob.privateKey, outgoing = false)
            for (opened in listOf(roundTripAlice, roundTripBob)) {
                assertEquals(vector.label, vector.content.kind, opened.kind)
                assertEquals(vector.label, vector.content.name, opened.name)
                assertArrayEquals(vector.label, vector.content.bytes, opened.bytes)
            }
        }

        val twoChunks = vectors.last()
        assertTrue(twoChunks.content.bytes.size > PrivateMessageCodec.CHUNK_SIZE * 2)
    }

    @Test
    fun openRejectsForeignIdsDirectionsAndDamagedEnvelopes() {
        val alice = party("a")
        val bob = party("b")
        val fromAlice = PrivateMessageCodec.Pair(alice.card, bob.card)
        val vector = vectors().first()

        assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.open(vector.envelope, UUID.randomUUID(), fromAlice, alice.privateKey, outgoing = true)
        }
        val wrongDirection = assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.open(vector.envelope, vector.id, fromAlice, alice.privateKey, outgoing = false)
        }
        assertEquals("消息方向校验失败", wrongDirection.message)

        val short = assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.open(vector.envelope.copyOf(9), vector.id, fromAlice, alice.privateKey, outgoing = true)
        }
        assertEquals("私密消息信封损坏", short.message)
        val badMagic = vector.envelope.copyOf()
        badMagic[0] = 0x00
        assertEquals(
            "私密消息信封损坏",
            assertThrows(IllegalArgumentException::class.java) {
                PrivateMessageCodec.open(badMagic, vector.id, fromAlice, alice.privateKey, outgoing = true)
            }.message,
        )
        val truncated = assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.open(
                vector.envelope.copyOf(vector.envelope.size - 1),
                vector.id,
                fromAlice,
                alice.privateKey,
                outgoing = true,
            )
        }
        assertEquals("密文长度不足", truncated.message)

        val tampered = vector.envelope.copyOf()
        tampered[tampered.size - 5] = (tampered[tampered.size - 5].toInt() xor 0x01).toByte()
        assertThrows(GeneralSecurityException::class.java) {
            PrivateMessageCodec.open(tampered, vector.id, fromAlice, alice.privateKey, outgoing = true)
        }
        assertEquals(bob.account, fromAlice.remote.account)
    }

    @Test
    fun sealRejectsInvalidNamesAndEmptyPayloads() {
        val alice = party("a")
        val bob = party("b")
        val pair = PrivateMessageCodec.Pair(alice.card, bob.card)
        val id = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val payload = "hello".toByteArray(Charsets.UTF_8)

        for (name in listOf("", ".", "..", "a/b", "a\\b", "tab\tname", "x".repeat(256))) {
            val rejected = assertThrows(IllegalArgumentException::class.java) {
                PrivateMessageCodec.seal(PrivateMessageCodec.Content(PrivateMessageCodec.Kind.TEXT, name, payload), id, pair, alice.privateKey)
            }
            assertEquals(name, "文件名不合法", rejected.message)
        }
        val empty = assertThrows(IllegalArgumentException::class.java) {
            PrivateMessageCodec.seal(PrivateMessageCodec.Content(PrivateMessageCodec.Kind.TEXT, "ok.txt", ByteArray(0)), id, pair, alice.privateKey)
        }
        assertEquals("内容体积超出私密消息上限", empty.message)

        val sealed = PrivateMessageCodec.seal(PrivateMessageCodec.Content(PrivateMessageCodec.Kind.FILE, "x".repeat(255), payload), id, pair, alice.privateKey)
        assertEquals("x".repeat(255), PrivateMessageCodec.open(sealed, id, pair, alice.privateKey, outgoing = true).name)
    }

    @Test
    fun filenamesKeepTheCanonicalLowercaseForm() {
        val id = UUID.fromString("11111111-1111-4111-8111-11111111111A")
        assertEquals(".xmepriv", PrivateMessageCodec.SUFFIX)
        assertEquals("11111111-1111-4111-8111-11111111111a.xmepriv", PrivateMessageCodec.filename(id))
        assertEquals(id, PrivateMessageCodec.idForFilename(PrivateMessageCodec.filename(id)))
        assertNull(PrivateMessageCodec.idForFilename("11111111-1111-4111-8111-11111111111A.xmepriv"))
        assertNull(PrivateMessageCodec.idForFilename("11111111-1111-4111-8111-111111111111.xme"))
        assertNull(PrivateMessageCodec.idForFilename("11111111-1111-4111-8111-11111111111.xmepriv"))
        assertNull(PrivateMessageCodec.idForFilename("11111111-1111-4111-8111-11111111111a.XMEPRIV"))
        assertNull(PrivateMessageCodec.idForFilename("not-a-uuid-1111-4111-8111-111111111111.xmepriv"))
    }

    @Test
    fun kindWireNamesMatchTheEnvelopeMeta() {
        val expected = mapOf(
            "text" to "文字",
            "picture" to "图片",
            "video" to "视频",
            "voice" to "语音",
            "sticker" to "表情",
            "file" to "文件",
        )
        assertEquals(expected, PrivateMessageCodec.Kind.entries.associate { it.wire to it.title })
        for ((wire, title) in expected) {
            assertEquals(title, PrivateMessageCodec.Kind.fromWire(wire)?.title)
        }
        assertNull(PrivateMessageCodec.Kind.fromWire("unknown"))
        assertNull(PrivateMessageCodec.Kind.fromWire(""))
    }
}
