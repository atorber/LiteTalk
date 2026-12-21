package dev.agentwechat.litetalk.calls.video

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** CallVideoTransform 是纯 float 数学：校验 center-crop、旋转、镜像与相机预览角度。 */
class CallVideoTransformTest {

    private fun near(expected: Float, actual: Float, eps: Float = 0.01f) {
        assertTrue("expected $expected got $actual", abs(expected - actual) <= eps)
    }

    @Test
    fun identityIsIdentity() {
        assertEquals(1f, CallVideoTransform.identity()[0])
        assertEquals(1f, CallVideoTransform.identity()[4])
        assertEquals(1f, CallVideoTransform.identity()[8])
        val mapped = CallVideoTransform.map(CallVideoTransform.identity(), 12f, 34f)
        assertEquals(12f, mapped.x)
        assertEquals(34f, mapped.y)
    }

    @Test
    fun coverKeepsCenterAndCoversViewport() {
        // 1920x1080 横屏视频放进 1080x1200 的竖视图：按高度铺满，左右裁掉。
        val w = 1080f
        val h = 1200f
        val m = CallVideoTransform.cover(w, h, 1920f, 1080f, 0, mirror = false)
        val c = CallVideoTransform.map(m, w / 2f, h / 2f)
        near(w / 2f, c.x)
        near(h / 2f, c.y)
        // 4 个角都落在视图外或边界上：视频铺满、无黑边。
        val corners = listOf(
            CallVideoTransform.map(m, 0f, 0f),
            CallVideoTransform.map(m, w, 0f),
            CallVideoTransform.map(m, 0f, h),
            CallVideoTransform.map(m, w, h),
        )
        assertEquals(4, corners.size)
        assertTrue(corners.minOf { it.x } <= 0.01f)
        assertTrue(corners.maxOf { it.x } >= w - 0.01f)
        assertTrue(corners.minOf { it.y } <= 0.01f)
        assertTrue(corners.maxOf { it.y } >= h - 0.01f)
    }

    @Test
    fun coverPortraitVideoIntoLandscapeViewport() {
        val w = 800f
        val h = 400f
        val m = CallVideoTransform.cover(w, h, 1080f, 1920f, 0, mirror = false)
        val c = CallVideoTransform.map(m, w / 2f, h / 2f)
        near(w / 2f, c.x)
        near(h / 2f, c.y)
        // 竖屏视频在横屏里按宽度铺满 → 高度远大于视图高度，上下裁掉。
        val topLeft = CallVideoTransform.map(m, 0f, 0f)
        assertEquals(0f, topLeft.x, 0.01f)
        assertTrue(topLeft.y < 0f)
    }

    @Test
    fun quarterRotationSwapsCoverage() {
        // 解码 1920x1080，orientation 要求旋转 90° → 屏幕上变成 1080x1920 的竖屏。
        val w = 1080f
        val h = 1920f
        val m = CallVideoTransform.cover(w, h, 1920f, 1080f, 90, mirror = false)
        val c = CallVideoTransform.map(m, w / 2f, h / 2f)
        near(w / 2f, c.x)
        near(h / 2f, c.y)
        // 旋转后刚好铺满：视频投影的边界接近视图边界。
        val tl = CallVideoTransform.map(m, 0f, 0f)
        val tr = CallVideoTransform.map(m, w, 0f)
        val bl = CallVideoTransform.map(m, 0f, h)
        val minX = minOf(tl.x, tr.x, bl.x)
        val maxX = maxOf(tl.x, tr.x, bl.x)
        assertTrue(minX <= 0.01f && maxX >= w - 0.01f)
    }

    @Test
    fun mirrorReflectsAroundCenter() {
        val w = 300f
        val h = 400f
        val normal = CallVideoTransform.cover(w, h, 400f, 300f, 0, mirror = false)
        val mirrored = CallVideoTransform.cover(w, h, 400f, 300f, 0, mirror = true)
        val a = CallVideoTransform.map(normal, 0f, h / 2f)
        val b = CallVideoTransform.map(mirrored, w, h / 2f)
        near(a.x, b.x)
        near(a.y, b.y)
        val c = CallVideoTransform.map(mirrored, w / 2f, h / 2f)
        near(w / 2f, c.x)
        near(h / 2f, c.y)
    }

    @Test
    fun invalidSizesFallBackToIdentity() {
        val m = CallVideoTransform.cover(0f, 100f, 100f, 100f, 0, mirror = false)
        assertEquals(1f, m[0])
        assertEquals(0f, m[1])
        val n = CallVideoTransform.cover(Float.NaN, 100f, 100f, 100f, 0, mirror = false)
        assertEquals(1f, n[0])
    }

    @Test
    fun orientationFieldMapsToOneAndOtherwiseZero() {
        assertEquals(90, CallVideoTransform.orientationDegrees(1))
        assertEquals(0, CallVideoTransform.orientationDegrees(0))
        assertEquals(0, CallVideoTransform.orientationDegrees(2))
    }

    @Test
    fun previewRotationRearCamera() {
        // 常见后置传感器 90°：竖屏 90，横屏 0。
        assertEquals(90, CallVideoTransform.previewRotationDegrees(90, 0, front = false))
        assertEquals(0, CallVideoTransform.previewRotationDegrees(90, 90, front = false))
        assertEquals(180, CallVideoTransform.previewRotationDegrees(270, 90, front = false))
        assertEquals(270, CallVideoTransform.previewRotationDegrees(0, 90, front = false))
    }

    @Test
    fun previewRotationFrontCamera() {
        // 常见前置传感器 270°：竖屏 270，横屏 0（再镜像）。
        assertEquals(270, CallVideoTransform.previewRotationDegrees(270, 0, front = true))
        assertEquals(0, CallVideoTransform.previewRotationDegrees(270, 90, front = true))
        assertEquals(90, CallVideoTransform.previewRotationDegrees(0, 90, front = true))
    }
}
