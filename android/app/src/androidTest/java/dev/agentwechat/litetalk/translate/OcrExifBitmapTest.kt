package dev.agentwechat.litetalk.translate

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented bitmap orientation check for EXIF 5 (transpose), 6 (rotate 90),
 * 7 (transverse) and 8 (rotate 270). Host JVM tests cover the matrix algebra;
 * this test compiles with androidTest and runs on a device during真机验收.
 */
@RunWith(AndroidJUnit4::class)
class OcrExifBitmapTest {

    private fun fixture(): Bitmap {
        // 2 wide x 3 high; distinct colors at the four corners.
        val bitmap = Bitmap.createBitmap(2, 3, Bitmap.Config.ARGB_8888)
        bitmap.setPixel(0, 0, Color.RED)      // top-left
        bitmap.setPixel(1, 0, Color.GREEN)    // top-right
        bitmap.setPixel(0, 2, Color.BLUE)     // bottom-left
        bitmap.setPixel(1, 2, Color.YELLOW)   // bottom-right
        return bitmap
    }

    @Test
    fun exif5TransposeSwapsAxesAndKeepsTopLeftCorner() {
        val source = fixture()
        val out = OcrBitmapLoader.applyExifTransform(source, OcrImageDownsampling.EXIF_ORIENTATION_TRANSPOSE)
        assertEquals(3, out.width)
        assertEquals(2, out.height)
        // Transpose: (x,y) -> (y,x), so top-right (1,0) moves to (0,1).
        assertEquals(Color.GREEN, out.getPixel(0, 1))
        assertEquals(Color.RED, out.getPixel(0, 0))
        if (out !== source) source.recycle()
        out.recycle()
    }

    @Test
    fun exif7TransverseMapsTopRightToBottomLeft() {
        val source = fixture()
        val out = OcrBitmapLoader.applyExifTransform(source, OcrImageDownsampling.EXIF_ORIENTATION_TRANSVERSE)
        assertEquals(3, out.width)
        assertEquals(2, out.height)
        // Transverse (anti-diagonal reflection): top-right stays top-right, top-left moves bottom-right.
        assertEquals(Color.GREEN, out.getPixel(out.width - 1, 0))
        assertEquals(Color.RED, out.getPixel(out.width - 1, out.height - 1))
        if (out !== source) source.recycle()
        out.recycle()
    }

    @Test
    fun exif6And8RotateWithoutMirroring() {
        val source6 = fixture()
        val out6 = OcrBitmapLoader.applyExifTransform(source6, OcrImageDownsampling.EXIF_ORIENTATION_ROTATE_90)
        assertEquals(3, out6.width)
        assertEquals(2, out6.height)
        // Rotate 90 CW: old top-left moves to top-right.
        assertEquals(Color.RED, out6.getPixel(out6.width - 1, 0))
        if (out6 !== source6) source6.recycle()
        out6.recycle()

        val source8 = fixture()
        val out8 = OcrBitmapLoader.applyExifTransform(source8, OcrImageDownsampling.EXIF_ORIENTATION_ROTATE_270)
        assertEquals(3, out8.width)
        assertEquals(2, out8.height)
        // Rotate 270 CW (=90 CCW): old top-left moves to bottom-left.
        assertEquals(Color.RED, out8.getPixel(0, out8.height - 1))
        if (out8 !== source8) source8.recycle()
        out8.recycle()
    }
}
