package dev.agentwechat.litetalk.scanner

import dev.agentwechat.litetalk.i18n.tr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** QrCameraFailure：每种失败都有非空、可读的提示文案。 */
class QrCameraFailureTest {
    private val failures = listOf(
        QrCameraFailure.NoCamera,
        QrCameraFailure.UnsupportedFormat,
        QrCameraFailure.PermissionDenied,
        QrCameraFailure.Disabled,
        QrCameraFailure.InUse,
        QrCameraFailure.Unexpected(null),
        QrCameraFailure.Unexpected("camera exploded"),
    )

    @Test
    fun everyFailureHasNonEmptyMessage() {
        failures.forEach { failure -> assertTrue(failure.message.isNotBlank()) }
    }

    @Test
    fun messagesComeFromTrLiterals() {
        assertEquals(tr("未找到可用的摄像头，无法扫码。"), QrCameraFailure.NoCamera.message)
        assertEquals(tr("当前设备的相机不支持扫码所需的取景格式。"), QrCameraFailure.UnsupportedFormat.message)
        assertEquals(tr("未获得相机权限，请在系统设置中允许访问相机后重试。"), QrCameraFailure.PermissionDenied.message)
        assertEquals(tr("相机已被系统禁用，无法扫码。"), QrCameraFailure.Disabled.message)
        assertEquals(tr("相机正被其他应用占用，请关闭后重试。"), QrCameraFailure.InUse.message)
        assertEquals(tr("相机启动失败，请重试。"), QrCameraFailure.Unexpected(null).message)
        assertEquals(tr("相机启动失败，请重试。"), QrCameraFailure.Unexpected("  ").message)
    }

    @Test
    fun unexpectedIncludesDetailWhenPresent() {
        val message = QrCameraFailure.Unexpected("camera exploded").message
        assertEquals(tr("相机启动失败：{0}", "camera exploded"), message)
        assertTrue(message.contains("camera exploded"))
    }
}
