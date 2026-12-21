package dev.agentwechat.litetalk.piliplus

/**
 * 弹幕 XML 解析与 deflate 解压，对应 iOS `PiliDanmakuXMLParser` 与 `decompressRawDeflate`。
 *
 * 解压使用 `java.util.zip.Inflater(true)`（raw deflate，与 iOS `COMPRESSION_ZLIB` 对齐）；
 * 解析使用 `javax.xml.parsers`（SAX），只处理 `<d p="...">文本</d>` 节点。
 */

internal object PiliDanmaku {

    /** 解压输出上限 16MB，与 iOS 一致。 */
    private const val MAX_DECOMPRESSED = 16 * 1024 * 1024

    /**
     * 解析弹幕响应字节：若已以 `<?xml` 或 `<i` 开头则直接解析，否则先 raw-deflate 解压。
     * 任何失败都返回空列表（与 iOS 的静默降级一致）。
     */
    fun parseResponseBytes(bytes: ByteArray): List<PiliDanmakuItem> {
        if (bytes.isEmpty()) return emptyList()
        val xmlBytes = if (startsWith(bytes, "<?xml") || startsWith(bytes, "<i")) {
            bytes
        } else {
            decompressRawDeflate(bytes) ?: return emptyList()
        }
        if (xmlBytes.isEmpty()) return emptyList()
        return parseXML(xmlBytes)
    }

    private fun startsWith(bytes: ByteArray, prefix: String): Boolean {
        val p = prefix.toByteArray(Charsets.UTF_8)
        if (bytes.size < p.size) return false
        for (i in p.indices) if (bytes[i] != p[i]) return false
        return true
    }

    /**
     * raw deflate 解压：容量从 `max(64K, 6x输入)` 起步，按需翻倍直到 16MB；
     * `Inflater` 解出满容量或抛错都视为失败（与 iOS 判定一致）。
     */
    fun decompressRawDeflate(data: ByteArray): ByteArray? {
        if (data.isEmpty()) return null
        var cap = maxOf(65_536, data.size * 6)
        val maxCap = MAX_DECOMPRESSED
        while (cap <= maxCap) {
            val inflater = java.util.zip.Inflater(true)
            try {
                inflater.setInput(data)
                val out = ByteArray(cap)
                val decoded = inflater.inflate(out)
                if (decoded in 1 until cap) return out.copyOf(decoded)
                if (decoded == 0 || cap == maxCap) return null
            } catch (_: Exception) {
                return null
            } finally {
                inflater.end()
            }
            cap = minOf(maxCap, cap * 2)
        }
        return null
    }

    /** SAX 解析弹幕 XML：收集 `<d p="…">text</d>`，最后按时间排序。 */
    fun parseXML(xmlBytes: ByteArray): List<PiliDanmakuItem> {
        val items = mutableListOf<PiliDanmakuItem>()
        try {
            val factory = javax.xml.parsers.SAXParserFactory.newInstance()
            val parser = factory.newSAXParser()
            val handler = DanmakuHandler(items)
            val input = org.xml.sax.InputSource(java.io.ByteArrayInputStream(xmlBytes))
            parser.parse(input, handler)
        } catch (_: Exception) {
            // 与 iOS 一致：解析失败则按已收集内容返回。
        }
        return items.sortedBy { it.timeSeconds }
    }

    /** SAX 回调：只在 `<d>` 元素内累计文本，结束时生成弹幕条目。 */
    private class DanmakuHandler(private val items: MutableList<PiliDanmakuItem>) :
        org.xml.sax.helpers.DefaultHandler() {

        private var collecting = false
        private var currentAttrs: List<String> = emptyList()
        private val text = java.lang.StringBuilder()

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: org.xml.sax.Attributes?) {
            if (qName == "d" || localName == "d") {
                val p = attributes?.getValue("p") ?: return
                currentAttrs = p.split(',')
                text.setLength(0)
                collecting = true
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (collecting) text.append(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            if (!(qName == "d" || localName == "d") || !collecting) return
            collecting = false
            val trimmed = text.toString().trim()
            if (trimmed.isEmpty() || currentAttrs.size < 4) return
            val time = currentAttrs[0].toDoubleOrNull() ?: return
            val rawMode = currentAttrs.getOrNull(1)?.toIntOrNull() ?: 1
            val rawFontSize = currentAttrs.getOrNull(2)?.toDoubleOrNull() ?: 25.0
            val rgb = currentAttrs.getOrNull(3)?.toLongOrNull() ?: 0xFFFFFFL
            val pool = currentAttrs.getOrNull(5)?.toIntOrNull() ?: 0
            val userHash = currentAttrs.getOrNull(6) ?: ""
            val dmidStr = currentAttrs.getOrNull(7) ?: items.size.toString()
            val rawDmid = dmidStr.toLongOrNull() ?: 0L
            items.add(
                PiliDanmakuItem(
                    id = "${dmidStr}_${items.size}",
                    timeSeconds = time,
                    mode = PiliDanmakuMode.fromRaw(rawMode),
                    fontSize = maxOf(14.0, minOf(28.0, rawFontSize * 0.72)),
                    colorRGB = rgb,
                    text = trimmed,
                    rawDmid = rawDmid,
                    userHash = userHash,
                    pool = pool,
                )
            )
        }
    }
}
