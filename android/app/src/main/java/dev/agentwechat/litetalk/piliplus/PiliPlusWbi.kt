package dev.agentwechat.litetalk.piliplus

/**
 * B 站 WBI 签名，对应 iOS `PiliPlusAPI` 中的 `mixinKeyEncTab / stem / wbiEncodeComponent / signWBI`。
 *
 * 本文件是纯逻辑层：输入「图片密钥 URL + 等长算法表」与待签名参数，输出含 `wts / w_rid` 的签名参数，
 * 不依赖 android.* / androidx.*，可在宿主单测中断言签名串。
 */

internal object PiliWbi {

    /** 与 iOS 完全一致的取值下标表。 */
    private val mixinKeyEncTab = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50,
        10, 31, 58, 3, 45, 35, 27, 43, 5, 49,
        33, 9, 42, 19, 29, 28, 14, 39, 12, 38,
        41, 13,
    )

    /** 签名时从参数值中剔除的字符集合（与 iOS `stripSet` 一致）。 */
    private val stripSet = setOf('!', '\'', '(', ')', '*')

    /**
     * 从 `wbi_img.img_url / sub_url` 计算 mixin key，对应 iOS `stem` + 取表拼接。
     *
     * 取 URL 最后一个路径段的文件名（去扩展名）作为 key：`imgKey` + `subKey` 拼接后，
     * 按下标表抽取对应字符组成 32 位 mixin key。
     */
    fun buildMixinKey(imgUrl: String, subUrl: String): String {
        val imgKey = stemKey(imgUrl)
        val subKey = stemKey(subUrl)
        val combined = imgKey + subKey
        val builder = StringBuilder()
        for (idx in mixinKeyEncTab) {
            if (idx < combined.length) builder.append(combined[idx])
        }
        return builder.toString()
    }

    /** URL 末段去扩展名，对应 iOS `stem`。 */
    private fun stemKey(url: String): String {
        val raw = url.substringBeforeLast('?').substringAfterLast('/')
        return raw.substringBeforeLast('.')
    }

    /**
     * 参数编码，对应 iOS `wbiEncodeComponent`：除 ASCII 字母数字与 `-_.~` 外全部按 UTF-8 百分号编码，
     * 十六进制大写。与 Swift `CharacterSet.alphanumerics + "-_.~"` 的实际行为一致。
     */
    fun encodeComponent(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val out = StringBuilder()
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val allowed = (c in '0'.code..'9'.code) || (c in 'A'.code..'Z'.code) || (c in 'a'.code..'z'.code) ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
            if (allowed) {
                out.append(c.toChar())
            } else {
                out.append('%')
                out.append(HEX[(c shr 4) and 0xF])
                out.append(HEX[c and 0xF])
            }
        }
        return out.toString()
    }

    private val HEX = "0123456789ABCDEF".toCharArray()

    /**
     * WBI 签名，对应 iOS `signWBI`：
     * 1. 加入 `wts`（秒级时间戳）；
     * 2. 值先剔除 `!'()*` 再编码，键名按字典序排序；
     * 3. `k=v` 以 `&` 拼接为 query；
     * 4. `md5(query + mixinKey)` 小写十六进制即 `w_rid`。
     *
     * 返回值包含原参数与 `wts / w_rid`，可直接作为请求查询参数。
     */
    fun signWBI(params: Map<String, String>, mixinKey: String, wtsSeconds: Long): Map<String, String> {
        val signed = LinkedHashMap<String, String>()
        signed.putAll(params)
        signed["wts"] = wtsSeconds.toString()

        val encoded = signed.toSortedMap().map { (k, v) ->
            val cleaned = v.filter { it !in stripSet }
            encodeComponent(k) + "=" + encodeComponent(cleaned)
        }
        val query = encoded.joinToString("&")
        signed["w_rid"] = md5Hex(query + mixinKey)
        return signed
    }

    /** 小写十六进制 MD5（`java.security.MessageDigest`，无第三方依赖）。 */
    fun md5Hex(text: String): String {
        val digest = java.security.MessageDigest.getInstance("MD5")
        val bytes = digest.digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
