package dev.agentwechat.litetalk.privatechat

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** 被生物识别包裹的明文布局：必须与名片里的压缩公钥、blob 里的未压缩公钥三方自洽。 */
@RunWith(AndroidJUnit4::class)
class PrivateKeyBlobTest {
    @Test fun packUnpackRoundTripsOnlyForTheMatchingCard() {
        val identity = PrivateKeys.generate()
        val compressed = PrivateKeys.compressed(identity)
        val blob = PrivateKeyBlob.pack(identity)
        val restored = PrivateKeyBlob.unpack(blob, compressed)!!
        assertEquals(PrivateKeys.scalar(identity), PrivateKeys.scalar(restored))
        assertTrue(PrivateKeys.matches(restored))
        assertEquals(PrivateKeys.pkcs8(identity).size + 69, blob.size)
        assertNull(PrivateKeyBlob.unpack(blob, PrivateKeys.compressed(PrivateKeys.generate())))
        assertNull(PrivateKeyBlob.unpack(blob, ByteArray(33)))
        assertNull(PrivateKeyBlob.unpack(blob.copyOf(blob.size - 1), compressed))
        assertNull(PrivateKeyBlob.unpack(blob.copyOf(10), compressed))
        val flippedKey = blob.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }
        assertNull(PrivateKeyBlob.unpack(flippedKey, compressed))
        val flippedPublic = blob.copyOf().also { it[blob.size - 1] = (it[blob.size - 1].toInt() xor 1).toByte() }
        assertNull(PrivateKeyBlob.unpack(flippedPublic, compressed))
        val flippedLength = blob.copyOf().also { it[3] = (it[3].toInt() xor 1).toByte() }
        assertNull(PrivateKeyBlob.unpack(flippedLength, compressed))
        val flippedCard = compressed.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }
        assertNull(PrivateKeyBlob.unpack(blob, flippedCard))
        assertEquals("xme-private-v1-" + "abc", PrivateKeyStore.aliasFor("abc"))
        assertEquals(28, PrivateKeyStore.MIN_SDK)
        assertTrue(PrivateKeyStore.supported())
    }
}
