package dev.agentwechat.litetalk.piliplus

import org.junit.Assert.assertEquals
import org.junit.Test

/** WBI 签名纯逻辑测试；期望值由独立的 Python 实现预先算出。 */
class PiliWbiTest {

    private val imgUrl = "https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png"
    private val subUrl = "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"

    @Test
    fun encodeComponentKeepsUnreservedChars() {
        assertEquals("abcXYZ019-_.~", PiliWbi.encodeComponent("abcXYZ019-_.~"))
        assertEquals("", PiliWbi.encodeComponent(""))
    }

    @Test
    fun encodeComponentPercentEncodesOtherBytesInUppercaseHex() {
        assertEquals("%E4%B8%AD%E6%96%87", PiliWbi.encodeComponent("中文"))
        assertEquals("a%20b%21c%27d", PiliWbi.encodeComponent("a b!c'd"))
        assertEquals("%2F%3F%26%3D%23%25", PiliWbi.encodeComponent("/?&=#%"))
        assertEquals("%F0%9F%98%80", PiliWbi.encodeComponent("\uD83D\uDE00"))
    }

    @Test
    fun buildMixinKeyMatchesReference() {
        assertEquals("ea1db124af3c7062474693fa704f4ff8", PiliWbi.buildMixinKey(imgUrl, subUrl))
    }

    @Test
    fun buildMixinKeyIgnoresHostAndQuery() {
        val withQuery = "https://other.cdn/bfs/wbi/7cd084941338484aae1ad9425b84077c.png?w=100&h=50"
        assertEquals(PiliWbi.buildMixinKey(imgUrl, subUrl), PiliWbi.buildMixinKey(withQuery, subUrl))
    }

    @Test
    fun signWbiMatchesReferenceVector() {
        val signed = PiliWbi.signWBI(
            mapOf("foo" to "114", "bar" to "514", "baz" to "1919810"),
            "ea1db124af3c7062474693fa704f4ff8",
            1702204169L,
        )
        assertEquals("114", signed["foo"])
        assertEquals("1702204169", signed["wts"])
        assertEquals("6149fdadf571698ca7e6a567265cd0ee", signed["w_rid"])
    }

    @Test
    fun signWbiStripsSpecialCharsFromValuesBeforeEncoding() {
        val signed = PiliWbi.signWBI(
            mapOf("keyword" to "中文 测试!(x)*", "page" to "2"),
            "ea1db124af3c7062474693fa704f4ff8",
            1700000000L,
        )
        assertEquals("37fcad2f6d5c96a44eb93cab8d655c4b", signed["w_rid"])
        // 原参数值不被修改（剔除只发生在签名串里）
        assertEquals("中文 测试!(x)*", signed["keyword"])
    }

    @Test
    fun signWbiOverridesExistingWts() {
        val signed = PiliWbi.signWBI(mapOf("wts" to "1", "a" to "b"), "k", 99L)
        assertEquals("99", signed["wts"])
    }

    @Test
    fun md5HexIsLowercase() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", PiliWbi.md5Hex(""))
        assertEquals("0cc175b9c0f1b6a831c399e269772661", PiliWbi.md5Hex("a"))
    }
}
