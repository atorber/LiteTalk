package dev.agentwechat.litetalk.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 自动下载阈值：边界、clamp、Wi-Fi 可选项与档位映射。 */
class AutoDownloadPolicyTest {
    private val mb = 1024L * 1024L

    @Test
    fun zeroThresholdDisablesEverything() {
        assertFalse(AutoDownloadPolicy.isEnabled(0L))
        assertFalse(AutoDownloadPolicy.shouldAutoDownload(1L, 0L))
        assertFalse(AutoDownloadPolicy.shouldAutoDownload(0L, 0L))
        assertFalse(AutoDownloadPolicy.shouldAutoDownload(null, 0L))
    }

    @Test
    fun byteCountEqualToThresholdIsAllowed() {
        assertTrue(AutoDownloadPolicy.shouldAutoDownload(5L * mb, 5L * mb))
        assertTrue(AutoDownloadPolicy.shouldAutoDownload(1L, 1L))
        assertTrue(AutoDownloadPolicy.shouldAutoDownload(AUTO_DOWNLOAD_MAX_BYTES, AUTO_DOWNLOAD_MAX_BYTES))
    }

    @Test
    fun byteCountAboveThresholdIsRejected() {
        assertFalse(AutoDownloadPolicy.shouldAutoDownload(5L * mb + 1L, 5L * mb))
        assertFalse(AutoDownloadPolicy.shouldAutoDownload(AUTO_DOWNLOAD_MAX_BYTES + 1, AUTO_DOWNLOAD_MAX_BYTES))
    }

    @Test
    fun unknownOrNonPositiveSizeIsNotAutoDownloaded() {
        assertFalse(AutoDownloadPolicy.shouldAutoDownload(null, 5L * mb))
        assertFalse(AutoDownloadPolicy.shouldAutoDownload(0L, 5L * mb))
        assertFalse(AutoDownloadPolicy.shouldAutoDownload(-1L, 5L * mb))
    }

    @Test
    fun wifiOnlyGate() {
        assertFalse(AutoDownloadPolicy.shouldAutoDownload(1L, 5L * mb, onWifi = false, wifiOnly = true))
        assertTrue(AutoDownloadPolicy.shouldAutoDownload(1L, 5L * mb, onWifi = true, wifiOnly = true))
        // 默认不限制网络（新一轮设置页只有阈值，没有「仅 Wi-Fi」开关）。
        assertTrue(AutoDownloadPolicy.shouldAutoDownload(1L, 5L * mb, onWifi = false))
    }

    @Test
    fun clampLowersAndRaisesOutOfRange() {
        assertEquals(0L, AutoDownloadPolicy.clamp(-1L))
        assertEquals(0L, AutoDownloadPolicy.clamp(0L))
        assertEquals(123L, AutoDownloadPolicy.clamp(123L))
        assertEquals(AUTO_DOWNLOAD_MAX_BYTES, AutoDownloadPolicy.clamp(AUTO_DOWNLOAD_MAX_BYTES))
        assertEquals(AUTO_DOWNLOAD_MAX_BYTES, AutoDownloadPolicy.clamp(AUTO_DOWNLOAD_MAX_BYTES + 1))
        assertEquals(AUTO_DOWNLOAD_MAX_BYTES, AutoDownloadPolicy.clamp(Long.MAX_VALUE))
        assertEquals(512L, AUTO_DOWNLOAD_MAX_BYTES / mb)
    }

    @Test
    fun overRangeThresholdIsClampedBeforeComparing() {
        // 传入超过 512MB 的阈值按 512MB 算：513MB 的媒体不自动下载。
        assertFalse(AutoDownloadPolicy.shouldAutoDownload(513L * mb, Long.MAX_VALUE))
        assertTrue(AutoDownloadPolicy.shouldAutoDownload(512L * mb, Long.MAX_VALUE))
        // 负阈值等同关闭。
        assertFalse(AutoDownloadPolicy.shouldAutoDownload(1L, -100L))
    }

    @Test
    fun limitOptionsMatchRequestedTitles() {
        assertEquals(listOf("关闭", "1MB", "5MB", "20MB", "100MB", "不限"), AutoDownloadLimit.entries.map { it.title })
        assertEquals(0L, AutoDownloadLimit.OFF.bytes)
        assertEquals(1L * mb, AutoDownloadLimit.ONE_MB.bytes)
        assertEquals(5L * mb, AutoDownloadLimit.FIVE_MB.bytes)
        assertEquals(20L * mb, AutoDownloadLimit.TWENTY_MB.bytes)
        assertEquals(100L * mb, AutoDownloadLimit.HUNDRED_MB.bytes)
        assertEquals(AUTO_DOWNLOAD_MAX_BYTES, AutoDownloadLimit.UNLIMITED.bytes)
        assertFalse(AutoDownloadLimit.OFF.enabled)
        assertTrue(AutoDownloadLimit.UNLIMITED.enabled)
    }

    @Test
    fun limitFromBytesFallsBackToLargestOptionNotAboveValue() {
        assertEquals(AutoDownloadLimit.OFF, AutoDownloadLimit.fromBytes(0L))
        assertEquals(AutoDownloadLimit.OFF, AutoDownloadLimit.fromBytes(-7L))
        assertEquals(AutoDownloadLimit.FIVE_MB, AutoDownloadLimit.fromBytes(5L * mb))
        assertEquals(AutoDownloadLimit.FIVE_MB, AutoDownloadLimit.fromBytes(5L * mb + 17L))
        assertEquals(AutoDownloadLimit.TWENTY_MB, AutoDownloadLimit.fromBytes(100L * mb - 1L))
        assertEquals(AutoDownloadLimit.UNLIMITED, AutoDownloadLimit.fromBytes(Long.MAX_VALUE))
    }
}