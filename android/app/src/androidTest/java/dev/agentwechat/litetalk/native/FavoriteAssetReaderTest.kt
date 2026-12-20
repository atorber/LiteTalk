package dev.agentwechat.litetalk.native

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 云收藏附件下载器的纯函数：文件名清洗与进度比例。read() 需要真实会话，不在本测试范围内。
 */
@RunWith(AndroidJUnit4::class)
class FavoriteAssetReaderTest {
    @Test
    fun sanitizeNameKeepsDotsAndTheVisibleName() {
        assertEquals("报告.docx", FavoriteAssetReader.sanitizeName("报告.docx"))
        assertEquals("name.txt", FavoriteAssetReader.sanitizeName("name.txt"))
        assertEquals("name.txt", FavoriteAssetReader.sanitizeName("  name.txt  "))
        assertEquals("hidden", FavoriteAssetReader.sanitizeName(".hidden"))
    }

    @Test
    fun sanitizeNameReplacesPathSeparatorsReservedCharactersAndControls() {
        assertEquals("a_b_c", FavoriteAssetReader.sanitizeName("a/b:c"))
        assertEquals("a_b", FavoriteAssetReader.sanitizeName("a\\b"))
        assertEquals("a_b_c_d_e", FavoriteAssetReader.sanitizeName("a?b*c<d>e"))
        assertEquals("a_b", FavoriteAssetReader.sanitizeName("a|b"))
        assertEquals("a_b", FavoriteAssetReader.sanitizeName("a\u0001b"))
        assertEquals("a_b", FavoriteAssetReader.sanitizeName("a\u001fb"))
    }

    @Test
    fun sanitizeNameFallsBackWhenNothingIsLeft() {
        assertEquals("favorite-asset", FavoriteAssetReader.sanitizeName(""))
        assertEquals("favorite-asset", FavoriteAssetReader.sanitizeName("   "))
        assertEquals("favorite-asset", FavoriteAssetReader.sanitizeName("..."))
        assertEquals("_", FavoriteAssetReader.sanitizeName("/"))
    }

    @Test
    fun sanitizeNameTruncatesTo120AndStripsTrailingDots() {
        assertEquals(120, FavoriteAssetReader.sanitizeName("a".repeat(200)).length)
        assertEquals("a".repeat(118), FavoriteAssetReader.sanitizeName("a".repeat(118) + ".."))
        assertEquals("a".repeat(120), FavoriteAssetReader.sanitizeName("a".repeat(120) + "b"))
        assertEquals(120, FavoriteAssetReader.sanitizeName("标".repeat(200)).length)
    }

    @Test
    fun fractionIsZeroForNonPositiveInputs() {
        assertEquals(0f, FavoriteAssetReader.fraction(0, 100), 0f)
        assertEquals(0f, FavoriteAssetReader.fraction(-1, 100), 0f)
        assertEquals(0f, FavoriteAssetReader.fraction(10, 0), 0f)
        assertEquals(0f, FavoriteAssetReader.fraction(10, -5), 0f)
    }

    @Test
    fun fractionReportsPartialProgress() {
        assertEquals(0.5f, FavoriteAssetReader.fraction(50, 100), 0.0001f)
        assertEquals(0.25f, FavoriteAssetReader.fraction(1, 4), 0.0001f)
        assertEquals(1f / 3f, FavoriteAssetReader.fraction(1, 3), 0.0001f)
    }

    @Test
    fun fractionNeverClaimsCompletionBeforeVerification() {
        assertEquals(0.99f, FavoriteAssetReader.fraction(100, 100), 0.0001f)
        assertEquals(0.99f, FavoriteAssetReader.fraction(101, 100), 0.0001f)
        assertEquals(0.99f, FavoriteAssetReader.fraction(200, 100), 0.0001f)
        assertTrue(FavoriteAssetReader.fraction(100, 100) < 1f)
        assertFalse(FavoriteAssetReader.fraction(100, 100) > 0.99f)
    }

    @Test
    fun declaredLimitsMatchTheWireContract() {
        assertEquals(200L * 1024 * 1024, FavoriteAssetReader.MAX_BYTES)
        assertEquals(4096, FavoriteAssetReader.MAX_CONTROL_BYTES)
    }
}
