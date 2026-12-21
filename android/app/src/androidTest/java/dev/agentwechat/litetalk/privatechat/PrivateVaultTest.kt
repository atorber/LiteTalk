package dev.agentwechat.litetalk.privatechat

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** 只用测试专用的临时目录与内存偏好；不触碰应用的保险库与 SharedPreferences。 */
@RunWith(AndroidJUnit4::class)
class PrivateVaultTest {
    private class MemoryPrefs : PrivatePrefs {
        val values = HashMap<String, String>()
        override fun read(key: String): String? = values[key]
        override fun write(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value!!
        }
    }

    private val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "private-vault-test-${UUID.randomUUID()}")

    @After fun cleanup() {
        root.deleteRecursively()
    }

    private fun vault(prefs: PrivatePrefs, account: String = "wxid_alice", peer: String = "wxid_bob") =
        PrivateVault(File(root, "files"), File(root, "cache"), prefs, account, peer)

    private class Pairing(val identityA: PrivateIdentity, val identityB: PrivateIdentity, val cardA: PrivateCard, val cardB: PrivateCard) {
        val fromA: PrivatePair get() = PrivatePair(cardA, cardB)
        val fromB: PrivatePair get() = PrivatePair(cardB, cardA)
    }

    private fun pairing(): Pairing {
        val identityA = PrivateKeys.generate()
        val identityB = PrivateKeys.generate()
        val cardA = PrivateCard("wxid_alice", "wxid_bob", PrivateKeys.compressed(identityA))
        val cardB = PrivateCard("wxid_bob", "wxid_alice", PrivateKeys.compressed(identityB))
        return Pairing(identityA, identityB, cardA, cardB)
    }

    private fun pairedVault(prefs: PrivatePrefs, pairing: Pairing): PrivateVault =
        vault(prefs).also {
            assertTrue(it.save(PrivatePairState(pairing.cardA, pairing.cardB, offered = true, confirmed = true)))
        }

    private fun sealed(pairing: Pairing, outgoing: Boolean, id: UUID = UUID.randomUUID()): ByteArray =
        if (outgoing) {
            PrivateMessageCodec.seal(PrivateKind.TEXT, "文字.txt", "hello".toByteArray(), id, pairing.fromA, pairing.identityA)
        } else {
            PrivateMessageCodec.seal(PrivateKind.TEXT, "文字.txt", "hello".toByteArray(), id, pairing.fromB, pairing.identityB)
        }

    /** 保险库目录布局：`<root>/files/<token>/messages/<storageID>/body`。 */
    private fun bodyFile(vault: PrivateVault, record: PrivateRecord) =
        File(File(File(File(File(root, "files"), vault.token), "messages"), record.storageID), "body")

    @Test fun modeFollowsTheKeysAndStaysLockedWhileDestroying() {
        val prefs = MemoryPrefs()
        val vault = vault(prefs)
        assertFalse(vault.enabled)
        assertFalse(PrivateVault.isEnabled(prefs, "wxid_alice", "wxid_bob"))
        assertTrue(vault.setEnabled(true))
        assertTrue(vault.enabled)
        assertTrue(PrivateVault.isEnabled(prefs, "wxid_alice", "wxid_bob"))
        assertFalse(PrivateVault.isEnabled(prefs, "wxid_bob", "wxid_alice"))
        assertTrue(vault.setEnabled(false))
        assertFalse(vault.enabled)
        prefs.write("private-chat.destroying." + vault.token, "5")
        assertEquals(5L, vault.destroyCutoff)
        assertTrue(vault.enabled)
        assertFalse(vault.setEnabled(false))
        assertEquals(64, vault.token.length)
        assertEquals(vault.token, PrivateVault.tokenFor("wxid_alice", "wxid_bob"))
        assertNotEquals(vault.token, PrivateVault.tokenFor("wxid_bob", "wxid_alice"))
    }

    @Test fun retainRequiresAConfirmedPairAndAMatchingEnvelope() {
        val prefs = MemoryPrefs()
        val pairing = pairing()
        val vault = vault(prefs)
        val envelope = sealed(pairing, outgoing = true)
        assertFalse(vault.retain(envelope, UUID.randomUUID(), outgoing = true, date = 10))
        assertTrue(vault.save(PrivatePairState(pairing.cardA, null, offered = false, confirmed = true)))
        assertNull(vault.pair())
        assertFalse(vault.retain(envelope, UUID.randomUUID(), outgoing = true, date = 10))
        assertTrue(vault.save(PrivatePairState(pairing.cardA, pairing.cardB, offered = true, confirmed = false)))
        assertNull(vault.pair())
        assertFalse(vault.retain(envelope, UUID.randomUUID(), outgoing = true, date = 10))
        assertTrue(vault.save(PrivatePairState(pairing.cardA, pairing.cardB, offered = true, confirmed = true)))
        assertNotNull(vault.pair())
        val id = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val own = sealed(pairing, outgoing = true, id = id)
        assertTrue(vault.retain(own, id, outgoing = true, date = 20))
        val record = vault.records().single()
        assertEquals(id, record.id)
        assertTrue(record.outgoing)
        assertEquals(20L, record.date)
        assertEquals(own.size.toLong(), record.bytes)
        assertEquals(PrivateVault.hex(PrivateMessageCodec.sha256(own)), record.digest)
        assertEquals(PrivateVault.hex(pairing.fromA.digest), record.pairDigest)
        assertTrue(vault.bytes(record)!!.contentEquals(own))
        // 同一条密文重复入库是幂等的。
        assertTrue(vault.retain(own, id, outgoing = true, date = 99))
        assertEquals(1, vault.records().size)
        val incomingID = UUID.randomUUID()
        val incoming = sealed(pairing, outgoing = false, id = incomingID)
        assertTrue(vault.retain(incoming, incomingID, outgoing = false, date = 30))
        assertEquals(listOf(30L, 20L), vault.records().map { it.date })
        // 其他配对的密文（配对摘要不同）与空密文不入库。
        val stranger = PrivateKeys.generate()
        val foreignPair = PrivatePair(pairing.cardA, PrivateCard("wxid_bob", "wxid_alice", PrivateKeys.compressed(stranger)))
        val foreign = PrivateMessageCodec.seal(PrivateKind.TEXT, "文字.txt", "hello".toByteArray(), UUID.randomUUID(), foreignPair, pairing.identityA)
        assertFalse(vault.retain(foreign, UUID.randomUUID(), outgoing = true, date = 40))
        assertFalse(vault.retain(ByteArray(0), UUID.randomUUID(), outgoing = true, date = 40))
        assertEquals(2, vault.records().size)
    }

    @Test fun deleteWritesATombstoneAndBlocksTheSameEnvelopeID() {
        val prefs = MemoryPrefs()
        val pairing = pairing()
        val vault = pairedVault(prefs, pairing)
        val id = UUID.randomUUID()
        val envelope = sealed(pairing, outgoing = true, id = id)
        assertTrue(vault.retain(envelope, id, outgoing = true, date = 10))
        val record = vault.records().single()
        assertTrue(vault.delete(record))
        assertTrue(vault.deleted(id))
        assertTrue(vault.records().isEmpty())
        assertNull(vault.bytes(record))
        assertFalse(vault.retain(envelope, id, outgoing = true, date = 11))
        assertFalse(bodyFile(vault, record).exists())
    }

    @Test fun tamperedOrMissingBodyIsRejectedAndOpenedMarkersFollowTheDigest() {
        val prefs = MemoryPrefs()
        val pairing = pairing()
        val vault = pairedVault(prefs, pairing)
        val id = UUID.randomUUID()
        val envelope = sealed(pairing, outgoing = true, id = id)
        assertTrue(vault.retain(envelope, id, outgoing = true, date = 10))
        val record = vault.records().single()
        assertFalse(vault.opened(record))
        assertTrue(vault.acceptOpened(record))
        assertTrue(vault.opened(record))
        assertTrue(vault.acceptOpened(record))
        val body = bodyFile(vault, record)
        val tampered = envelope.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        body.writeBytes(tampered)
        assertNull(vault.bytes(record))
        body.delete()
        assertNull(vault.bytes(record))
        body.writeBytes(envelope)
        assertTrue(vault.bytes(record)!!.contentEquals(envelope))
    }

    @Test fun destructionIsFailClosedUntilFinished() {
        val prefs = MemoryPrefs()
        val pairing = pairing()
        val vault = pairedVault(prefs, pairing).also { assertTrue(it.setEnabled(true)) }
        val id = UUID.randomUUID()
        val envelope = sealed(pairing, outgoing = true, id = id)
        assertTrue(vault.retain(envelope, id, outgoing = true, date = 10))
        val record = vault.records().single()
        val playback = vault.playbackDirectory()!!
        File(playback, "temp").writeBytes(byteArrayOf(1))
        val cutoff = vault.beginDestruction()
        assertTrue(cutoff > 1_700_000_000L)
        assertEquals(cutoff, vault.beginDestruction())
        assertEquals(cutoff, vault.destroyCutoff)
        assertTrue(vault.enabled)
        assertFalse(vault.retain(envelope, UUID.randomUUID(), outgoing = true, date = 11))
        assertTrue(vault.records().isEmpty())
        assertNull(vault.bytes(record))
        assertNull(vault.loadState())
        assertNull(vault.pair())
        assertFalse(vault.save(PrivatePairState(pairing.cardA, pairing.cardB, offered = true, confirmed = true)))
        assertFalse(vault.storeWrappedKey(ByteArray(64)))
        assertFalse(vault.reset())
        assertNull(vault.playbackDirectory())
        assertTrue(File(playback, "temp").exists())
        assertTrue(vault.finishDestruction())
        assertNull(vault.destroyCutoff)
        assertFalse(vault.enabled)
        assertNull(vault.state())
        assertNull(vault.wrappedKey())
        assertTrue(vault.records().isEmpty())
        assertFalse(File(File(root, "files"), vault.token).exists())
        assertFalse(playback.exists())
    }

    @Test fun resetClearsPairAndWrappedKeyButKeepsCiphertextRecords() {
        val prefs = MemoryPrefs()
        val pairing = pairing()
        val vault = pairedVault(prefs, pairing)
        val blob = ByteArray(140) { it.toByte() }
        assertTrue(vault.storeWrappedKey(blob))
        assertTrue(vault.wrappedKey()!!.contentEquals(blob))
        assertFalse(vault.storeWrappedKey(ByteArray(0)))
        assertFalse(vault.storeWrappedKey(ByteArray(PrivateVault.MAX_KEY_BLOB_BYTES + 1)))
        val id = UUID.randomUUID()
        assertTrue(vault.retain(sealed(pairing, outgoing = true, id = id), id, outgoing = true, date = 10))
        assertTrue(vault.reset())
        assertNull(vault.state())
        assertNull(vault.pair())
        assertNull(vault.wrappedKey())
        assertEquals(1, vault.records().size)
        assertFalse(vault.save(PrivatePairState(pairing.cardB, pairing.cardA, offered = true, confirmed = true)))
    }

    @Test fun unreadablePairFileFoldsToUnpairedOrThrowsOnStrictRead() {
        val prefs = MemoryPrefs()
        val vault = vault(prefs)
        assertNull(vault.loadState())
        val dir = File(File(root, "files"), vault.token).also { it.mkdirs() }
        val pairFile = File(dir, "pair.json")
        pairFile.writeBytes(ByteArray(PrivateVault.MAX_PAIR_BYTES + 1))
        try { vault.loadState(); fail("Oversized pair file must be rejected") } catch (_: PrivateCodecException) { }
        assertNull(vault.state())
        pairFile.writeText("{\"local\":{}}")
        try { vault.loadState(); fail("Malformed pair file must be rejected") } catch (_: PrivateCodecException) { }
        assertNull(vault.pair())
    }
}
