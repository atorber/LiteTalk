package dev.agentwechat.litetalk.piliplus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

/** 弹幕 deflate 解压与 XML 解析测试。 */
class PiliDanmakuTest {

    private fun rawDeflate(text: String): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        deflater.setInput(text.toByteArray(Charsets.UTF_8))
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (!deflater.finished()) {
            val n = deflater.deflate(buffer)
            out.write(buffer, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    private val xml = """<?xml version="1.0" encoding="UTF-8"?><i><chatserver>chat.bilibili.com</chatserver>""" +
        "<d p=\"1.5,1,25,16777215,1700000000,0,abcd1234,9001\">第一条</d>" +
        "<d p=\"0.5,5,18,255,1700000001,1,hash2,9002\">顶部</d>" +
        "<d p=\"2.0,4,30,65280,1700000002,0,h3,9003\">底部</d>" +
        "<d p=\"3.0,7,25,16711680,1700000003,0,h4,9004\">高级</d>" +
        "<d p=\"4.0,1\">参数不足</d>" +
        "<d p=\"x,1,25,16777215,1,0,h,9005\">时间非法</d>" +
        "<d p=\"5.0,1,25,16777215,1,0,h,9006\">   </d>" +
        "</i>"

    @Test
    fun parsesPlainXmlAndSortsByTime() {
        val items = PiliDanmaku.parseResponseBytes(xml.toByteArray(Charsets.UTF_8))
        assertEquals(4, items.size)
        assertEquals(listOf("顶部", "第一条", "底部", "高级"), items.map { it.text })
        assertEquals(0.5, items[0].timeSeconds, 0.0001)
    }

    @Test
    fun mapsModesAndClampsFontSize() {
        val items = PiliDanmaku.parseResponseBytes(xml.toByteArray(Charsets.UTF_8))
        assertEquals(PiliDanmakuMode.Top, items[0].mode)
        assertEquals(PiliDanmakuMode.Scroll, items[1].mode)
        assertEquals(PiliDanmakuMode.Bottom, items[2].mode)
        assertEquals(PiliDanmakuMode.Advanced, items[3].mode)
        // 18*0.72=12.96 → 夹到 14；25*0.72=18；30*0.72=21.6
        assertEquals(14.0, items[0].fontSize, 0.0001)
        assertEquals(18.0, items[1].fontSize, 0.0001)
        assertEquals(21.6, items[2].fontSize, 0.0001)
    }

    @Test
    fun keepsColourPoolAndUserHash() {
        val items = PiliDanmaku.parseResponseBytes(xml.toByteArray(Charsets.UTF_8))
        assertEquals(0xFFFFFFL, items[1].colorRGB)
        assertEquals(65280L, items[2].colorRGB)
        assertEquals(0, items[1].pool)
        assertEquals(1, items[0].pool)
        assertEquals("hash2", items[0].userHash)
        assertEquals(9002L, items[0].rawDmid)
        assertTrue(items[0].id.startsWith("9002_"))
    }

    @Test
    fun decompressesRawDeflateBeforeParsing() {
        val compressed = rawDeflate(xml)
        val items = PiliDanmaku.parseResponseBytes(compressed)
        assertEquals(4, items.size)
        assertEquals("第一条", items[1].text)
    }

    @Test
    fun decompressIgnoresZlibHeader() {
        // 带 zlib 头（nowrap=false）的负载不是 raw deflate，应当失败而非产出垃圾。
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, false)
        deflater.setInput(xml.toByteArray(Charsets.UTF_8))
        deflater.finish()
        val out = ByteArray(8192)
        val n = deflater.deflate(out)
        deflater.end()
        assertNull(PiliDanmaku.decompressRawDeflate(out.copyOf(n)))
    }

    @Test
    fun emptyAndGarbageInputsReturnEmptyList() {
        assertTrue(PiliDanmaku.parseResponseBytes(ByteArray(0)).isEmpty())
        assertTrue(PiliDanmaku.parseResponseBytes(byteArrayOf(1, 2, 3, 4, 5)).isEmpty())
        assertNull(PiliDanmaku.decompressRawDeflate(ByteArray(0)))
    }

    @Test
    fun parsesWithoutXmlDeclaration() {
        val body = "<i><d p=\"2,1,25,16777215,1,0,h,1\">b</d><d p=\"1,1,25,16777215,1,0,h,2\">a</d></i>"
        val items = PiliDanmaku.parseXML(body.toByteArray(Charsets.UTF_8))
        assertEquals(listOf("a", "b"), items.map { it.text })
    }
}
