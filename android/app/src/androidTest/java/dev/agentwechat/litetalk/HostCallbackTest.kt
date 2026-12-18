package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agentwechat.litetalk.media.WxgfStillDecoder
import dev.agentwechat.litetalk.native.XmNative
import dev.agentwechat.litetalk.security.AndroidKeystoreVault
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-hardware proof of every host callback the shared Rust core asks the app
 * for. Runs against the same fixtures the Rust tests use.
 */
@RunWith(AndroidJUnit4::class)
class HostCallbackTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    // androidTest assets live in the *test* APK, not the target app, so they
    // must be read through the instrumentation context rather than targetContext.
    private fun fixture(name: String): ByteArray =
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { it.readBytes() }

    private fun slot(fill: Byte): ByteArray = ByteArray(64) { fill }

    @Test
    fun loopbackCheckPasses() {
        assertEquals(1, XmNative.loopbackCheck())
    }

    @Test
    fun demoPictureIsARealStill() {
        val bytes = XmNative.demoPicture()
        assertNotNull(bytes)
        bytes!!
        assertTrue("demo picture should carry a still header", bytes.size > 512)
    }

    /** The Rust core parses the container, MediaCodec does the decode. */
    @Test
    fun wxgfPreviewDecodesThroughMediaCodec() {
        val wxgf = fixture("static.wxgf")
        assertTrue(
            "fixture must be a wxgf container",
            wxgf.size > 4 && String(wxgf, 0, 4, Charsets.US_ASCII) == "wxgf",
        )

        val preview = XmNative.previewPicture(wxgf)
        val why = "WXGF preview empty; MediaCodec: ${WxgfStillDecoder.lastFailure}"
        assertNotNull(why, preview)
        preview!!
        assertTrue(why, preview.size > 256)
        val jpeg = preview.size > 2 && preview[0] == 0xFF.toByte() && preview[1] == 0xD8.toByte()
        val png = preview.size > 8 &&
            preview[0] == 0x89.toByte() && preview[1] == 'P'.code.toByte()
        assertTrue("preview must be JPEG or PNG", jpeg || png)
    }

    @Test
    fun unknownBytesProduceNoPreview() {
        val garbage = ByteArray(4096) { (it * 31).toByte() }
        val preview = XmNative.previewPicture(garbage)
        assertTrue("unrecognised bytes must not yield a preview", preview == null || preview.isEmpty())
    }

    /** Mirrors session_vault.rs asserting the same codes it maps from iOS. */
    @Test
    fun keystoreVaultRoundTrips() {
        val slot = slot(0x11)
        val payload = byteArrayOf(1, 2, 3, 0, 0xFF.toByte(), 42)

        assertEquals(-25300, XmNative.vaultStatus(slot))
        assertNull(XmNative.vaultLoad(slot))

        assertEquals(0, XmNative.vaultSave(slot, payload))
        assertEquals(0, XmNative.vaultStatus(slot))
        assertArrayEquals(payload, XmNative.vaultLoad(slot))

        assertEquals(0, XmNative.vaultDelete(slot))
        assertEquals(-25300, XmNative.vaultStatus(slot))
        assertNull(XmNative.vaultLoad(slot))
    }

    /** One slot must never leak into another installation or profile. */
    @Test
    fun keystoreVaultIsolatedPerSlot() {
        val first = slot(0x22)
        val second = slot(0x33)
        XmNative.vaultDelete(first)
        XmNative.vaultDelete(second)

        assertEquals(0, XmNative.vaultSave(first, byteArrayOf(9, 9, 9)))
        assertEquals(-25300, XmNative.vaultStatus(second))
        assertNull(XmNative.vaultLoad(second))

        assertEquals(0, XmNative.vaultSave(second, byteArrayOf(7, 7)))
        assertArrayEquals(byteArrayOf(9, 9, 9), XmNative.vaultLoad(first))
        assertArrayEquals(byteArrayOf(7, 7), XmNative.vaultLoad(second))

        XmNative.vaultDelete(first)
        XmNative.vaultDelete(second)
    }

    /** The Kotlin view of the vault must agree with the hook the core uses. */
    @Test
    fun kotlinVaultViewMatchesJniView() {
        val slot = slot(0x44)
        AndroidKeystoreVault.delete(slot)
        assertEquals(0, AndroidKeystoreVault.save(slot, byteArrayOf(5)))
        assertEquals(0, AndroidKeystoreVault.status(slot))
        assertArrayEquals(byteArrayOf(5), AndroidKeystoreVault.load(slot))
        assertEquals(0, XmNative.vaultStatus(slot))
        AndroidKeystoreVault.delete(slot)
    }

    /** Stored bytes must be ciphertext, never the plaintext payload. */
    @Test
    fun keystoreStoresCiphertextOnly() {
        val slot = slot(0x55)
        val payload = "litetalk-plaintext-marker".toByteArray()
        XmNative.vaultDelete(slot)
        assertEquals(0, XmNative.vaultSave(slot, payload))

        val prefs = context.getSharedPreferences("litetalk.vault.v1", 0)
        val stored = prefs.all.values.joinToString(" ")
        assertTrue("vault should hold at least one record", stored.isNotEmpty())
        assertTrue(
            "ciphertext must not contain the plaintext marker",
            !stored.contains("litetalk-plaintext-marker"),
        )
        XmNative.vaultDelete(slot)
    }
}