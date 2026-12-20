package dev.agentwechat.litetalk.favorites

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 云笔记：版本号、段落规则、严格 HTML 反解（任何不认识的标签都必须让笔记变只读）与笔记请求。
 * 全部为纯函数，不需要真实会话或网络。
 */
@RunWith(AndroidJUnit4::class)
class FavoriteNotesTest {
    private val account = "wxid_favorite_notes"
    private val revision = "a".repeat(64)
    private val operation = "1".repeat(32)

    private fun rejected(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            return
        }
        fail("无效输入必须被拒绝")
    }

    // ---- 版本号 ----

    @Test
    fun versionValidityFollowsTheU32AndShaRules() {
        assertTrue(FavoriteNoteVersion(1, 1, revision).valid)
        assertTrue(FavoriteNoteVersion(4_294_967_295L, 4_294_967_295L, revision).valid)
        assertFalse(FavoriteNoteVersion(0, 1, revision).valid)
        assertFalse(FavoriteNoteVersion(1, 0, revision).valid)
        assertFalse(FavoriteNoteVersion(4_294_967_296L, 1, revision).valid)
        assertFalse(FavoriteNoteVersion(1, 1, "A".repeat(64)).valid)
        assertFalse(FavoriteNoteVersion(1, 1, "").valid)
    }

    @Test
    fun versionJsonRoundTripsThroughParse() {
        val version = FavoriteNoteVersion(7, 9, revision)
        val json = version.json()
        assertEquals(7L, json.getLong("id"))
        assertEquals(9L, json.getLong("sequence"))
        assertEquals(revision, json.getString("revision"))
        assertEquals(version, FavoriteNoteVersion.parse(json))
    }

    @Test
    fun versionParseReturnsNullForInvalidValues() {
        assertNull(FavoriteNoteVersion.parse(JSONObject().put("id", 0).put("sequence", 1).put("revision", revision)))
        assertNull(FavoriteNoteVersion.parse(JSONObject().put("id", 1).put("sequence", 0).put("revision", revision)))
        assertNull(FavoriteNoteVersion.parse(JSONObject().put("id", 1).put("sequence", 1).put("revision", "")))
        assertNull(FavoriteNoteVersion.parse(JSONObject().put("id", 1).put("sequence", 1)))
        rejected { FavoriteNoteVersion.parse(JSONObject().put("id", "1").put("sequence", 1).put("revision", revision)) }
    }

    @Test
    fun versionOfReadsTheRichRevision() {
        val record = JSONObject().put("id", 4).put("sequence", 5)
            .put("rich", JSONObject().put("revision", revision))
        assertEquals(FavoriteNoteVersion(4, 5, revision), FavoriteNoteVersion.of(record))
        assertNull(FavoriteNoteVersion.of(JSONObject().put("id", 4).put("sequence", 5)))
        assertNull(FavoriteNoteVersion.of(JSONObject().put("id", 4).put("sequence", 5).put("rich", JSONObject())))
        assertNull(
            FavoriteNoteVersion.of(
                JSONObject().put("id", 4).put("sequence", 5).put("rich", JSONObject().put("revision", "bad")),
            ),
        )
    }

    // ---- 段落规则 ----

    @Test
    fun rulesRejectEmptyAndOversizedBlockLists() {
        assertEquals("笔记内容不能为空.", FavoriteNoteRules.blocksProblem(emptyList()))
        assertNull(FavoriteNoteRules.blocksProblem(List(61) { FavoriteNoteBlock.Text("行") }))
        assertNotNull(FavoriteNoteRules.blocksProblem(List(62) { FavoriteNoteBlock.Text("行") }))
    }

    @Test
    fun rulesBoundTheBodyTextAndEachLine() {
        assertNotNull(FavoriteNoteRules.blocksProblem(listOf(FavoriteNoteBlock.Text("a".repeat(100_001)))))
        assertNotNull(FavoriteNoteRules.blocksProblem(listOf(FavoriteNoteBlock.Text("a".repeat(10_001)))))
        assertNull(FavoriteNoteRules.blocksProblem(listOf(FavoriteNoteBlock.Text("a".repeat(10_000)))))
        assertNull(FavoriteNoteRules.blocksProblem(listOf(FavoriteNoteBlock.Text("a".repeat(10_000) + "\n" + "b".repeat(10_000)))))
    }

    @Test
    fun rulesRejectControlCharactersButAllowLineLayout() {
        assertNotNull(FavoriteNoteRules.blocksProblem(listOf(FavoriteNoteBlock.Text("a\u0001b"))))
        assertNull(FavoriteNoteRules.blocksProblem(listOf(FavoriteNoteBlock.Text("a\nb\tc\rd"))))
    }

    @Test
    fun rulesValidateKeptAnchors() {
        assertNotNull(FavoriteNoteRules.blocksProblem(listOf(FavoriteNoteBlock.Keep("not-a-sha"))))
        assertNotNull(
            FavoriteNoteRules.blocksProblem(
                listOf(FavoriteNoteBlock.Keep(revision), FavoriteNoteBlock.Keep(revision)),
            ),
        )
        assertNull(FavoriteNoteRules.blocksProblem(listOf(FavoriteNoteBlock.Keep(revision))))
    }

    @Test
    fun rulesAcceptMixedTextAndMedia() {
        val blocks = FavoriteNoteRules.blocks("第一行\n第二行", listOf(revision, "b".repeat(64)))
        assertNull(FavoriteNoteRules.blocksProblem(blocks))
        assertEquals(4, blocks.size)
    }

    @Test
    fun textBlocksSplitOnNewlinesAndKeepEmptyLines() {
        assertEquals(listOf(FavoriteNoteBlock.Text("a"), FavoriteNoteBlock.Text("b")), FavoriteNoteRules.textBlocks("a\nb"))
        assertEquals(listOf(FavoriteNoteBlock.Text("a"), FavoriteNoteBlock.Text("")), FavoriteNoteRules.textBlocks("a\n"))
        assertEquals(listOf(FavoriteNoteBlock.Text("")), FavoriteNoteRules.textBlocks(""))
        assertEquals(listOf(FavoriteNoteBlock.Text(""), FavoriteNoteBlock.Text("")), FavoriteNoteRules.textBlocks("\n"))
    }

    @Test
    fun blocksPutTextFirstAndThenKeptMedia() {
        val blocks = FavoriteNoteRules.blocks("正文", listOf(revision))
        assertEquals(2, blocks.size)
        assertEquals(FavoriteNoteBlock.Text("正文"), blocks[0])
        assertEquals(FavoriteNoteBlock.Keep(revision), blocks[1])
        assertEquals("正文", FavoriteNoteRules.plainText(blocks))
        assertEquals(listOf(revision), FavoriteNoteRules.anchors(blocks))
        assertTrue(FavoriteNoteRules.plainText(listOf(FavoriteNoteBlock.Keep(revision))).isEmpty())
        assertTrue(FavoriteNoteRules.anchors(listOf(FavoriteNoteBlock.Text("x"))).isEmpty())
    }

    // ---- 严格 HTML 反解 ----

    private fun read(html: String, vararg anchors: String): List<FavoriteNoteBlock>? =
        FavoriteNoteReader.read(html, anchors.toSet())

    @Test
    fun readerParsesParagraphs() {
        assertEquals(listOf(FavoriteNoteBlock.Text("你好")), read("<p>你好</p>"))
        assertEquals(
            listOf(FavoriteNoteBlock.Text("a"), FavoriteNoteBlock.Text("b")),
            read("<p>a</p><p>b</p>"),
        )
        assertEquals(listOf(FavoriteNoteBlock.Text("")), read("<p></p>"))
        assertEquals(emptyList<FavoriteNoteBlock>(), read(""))
    }

    @Test
    fun readerTreatsEveryBreakFormAsAnEmptyLine() {
        assertEquals(listOf(FavoriteNoteBlock.Text("")), read("<br/>"))
        assertEquals(listOf(FavoriteNoteBlock.Text("")), read("<br>"))
        assertEquals(listOf(FavoriteNoteBlock.Text("")), read("<br />"))
        assertEquals(
            listOf(FavoriteNoteBlock.Text("a"), FavoriteNoteBlock.Text("")),
            read("<p>a</p><br/>"),
        )
        assertEquals(
            listOf(FavoriteNoteBlock.Text(""), FavoriteNoteBlock.Text("")),
            read("<p></p><br/>"),
        )
    }

    @Test
    fun readerUnescapesTheWriterEntities() {
        assertEquals(listOf(FavoriteNoteBlock.Text("a<b>c&d")), read("<p>a&lt;b&gt;c&amp;d</p>"))
        assertEquals(listOf(FavoriteNoteBlock.Text("\"q\"")), read("<p>&quot;q&quot;</p>"))
        assertEquals(listOf(FavoriteNoteBlock.Text("it's")), read("<p>it&apos;s</p>"))
        assertEquals(listOf(FavoriteNoteBlock.Text("a b")), read("<p>a&nbsp;b</p>"))
        assertEquals(listOf(FavoriteNoteBlock.Text("a b")), read("<p>a&#160;b</p>"))
        assertEquals(listOf(FavoriteNoteBlock.Text("&lt;")), read("<p>&amp;lt;</p>"))
    }

    @Test
    fun readerKeepsObjectsWhoseAnchorIsListed() {
        val first = FavoriteNoteReader.anchorOf("media-1")
        assertEquals(listOf(FavoriteNoteBlock.Keep(first)), read("<object id=\"media-1\"/>", first))
        assertEquals(listOf(FavoriteNoteBlock.Keep(first)), read("<object id=\"media-1\"></object>", first))
        assertEquals(listOf(FavoriteNoteBlock.Keep(first)), read("<object id=\"media-1\"> </object>", first))
        assertEquals(
            listOf(FavoriteNoteBlock.Text("正文"), FavoriteNoteBlock.Keep(first)),
            read("<p>正文</p><object id=\"media-1\"/>", first),
        )
    }

    @Test
    fun readerRejectsUnknownMarkup() {
        assertNull(read("<b>粗体</b>"))
        assertNull(read("<div>x</div>"))
        assertNull(read("<p><span>x</span></p>"))
        assertNull(read("<p>a"))
        assertNull(read("</object>"))
        assertNull(read("<object id=\"x\">"))
    }

    @Test
    fun readerRejectsTextOutsideParagraphs() {
        assertNull(read("hello"))
        assertNull(read("x<p>a</p>"))
        assertNull(read("<p>a</p>b"))
        assertNull(read("<p>a<br/>b</p>"))
    }

    @Test
    fun readerRejectsObjectsWithUnknownOrMissingAnchors() {
        val allowed = FavoriteNoteReader.anchorOf("media-1")
        assertNull(read("<object id=\"media-2\"/>", allowed))
        assertNull(read("<object/>", allowed))
        assertNull(read("<object id='media-1'/>", allowed))
        assertNull(read("<object anchor=\"media-1\"/>", allowed))
    }

    @Test
    fun readerRejectsObjectsWithContentOrNoClosingTag() {
        val allowed = FavoriteNoteReader.anchorOf("media-1")
        assertNull(read("<object id=\"media-1\">内容</object>", allowed))
        assertNull(read("<object id=\"media-1\">", allowed))
    }

    @Test
    fun anchorOfIsTheLowercaseHexSha256OfTheHtmlID() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            FavoriteNoteReader.anchorOf(""),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            FavoriteNoteReader.anchorOf("abc"),
        )
        assertTrue(validSha256(FavoriteNoteReader.anchorOf("media-1")))
        assertFalse(FavoriteNoteReader.anchorOf("media-1") == FavoriteNoteReader.anchorOf("media-2"))
    }

    // ---- 笔记请求 ----

    @Test
    fun createRequestShapeIsAccountOperationPlan() {
        val request = FavoriteNoteRequests.create(
            account, operation,
            listOf(FavoriteNoteBlock.Text("第一行"), FavoriteNoteBlock.Keep(revision)),
        )
        assertEquals(setOf("account", "operation", "plan"), request.keys().asSequence().toSet())
        assertEquals(account, request.getString("account"))
        assertEquals(operation, request.getString("operation"))
        val plan = request.getJSONObject("plan")
        assertEquals("create", plan.getString("kind"))
        assertFalse(plan.has("version"))
        val blocks = plan.getJSONArray("blocks")
        assertEquals(2, blocks.length())
        assertEquals("text", blocks.getJSONObject(0).getString("kind"))
        assertEquals("第一行", blocks.getJSONObject(0).getString("text"))
        assertEquals("keep", blocks.getJSONObject(1).getString("kind"))
        assertEquals(revision, blocks.getJSONObject(1).getString("anchor"))
    }

    @Test
    fun editRequestCarriesTheBaseVersion() {
        val version = FavoriteNoteVersion(3, 4, revision)
        val request = FavoriteNoteRequests.edit(account, operation, version, listOf(FavoriteNoteBlock.Text("改后")))
        val plan = request.getJSONObject("plan")
        assertEquals("edit", plan.getString("kind"))
        val base = plan.getJSONObject("version")
        assertEquals(3L, base.getLong("id"))
        assertEquals(4L, base.getLong("sequence"))
        assertEquals(revision, base.getString("revision"))
    }

    @Test
    fun requestsRejectInvalidOperationAndOversizedControls() {
        rejected { FavoriteNoteRequests.create(account, "not-an-operation", listOf(FavoriteNoteBlock.Text("x"))) }
        rejected { FavoriteNoteRequests.create(account, "A".repeat(32), listOf(FavoriteNoteBlock.Text("x"))) }
        rejected {
            FavoriteNoteRequests.create(
                account, operation,
                listOf(FavoriteNoteBlock.Text("a".repeat(FavoriteNoteRequests.MAX_CONTROL_BYTES + 1))),
            )
        }
    }

    @Test
    fun bindAddsGenerationWithoutMutatingThePlan() {
        val request = FavoriteNoteRequests.create(account, operation, listOf(FavoriteNoteBlock.Text("x")))
        val bound = FavoriteNoteRequests.bind(request, 77L)
        assertEquals(77L, bound.getLong("generation"))
        assertEquals(account, bound.getString("account"))
        assertFalse(request.has("generation"))
    }

    @Test
    fun blocksJsonRoundTripsThroughParseBlocks() {
        val blocks = listOf(FavoriteNoteBlock.Text("a"), FavoriteNoteBlock.Keep(revision), FavoriteNoteBlock.Text(""))
        val json = FavoriteNoteRequests.blocksJson(blocks)
        assertEquals(3, json.length())
        assertEquals(blocks, FavoriteNoteRequests.parseBlocks(json))
        assertEquals(blocks, FavoriteNoteRequests.parseBlocks(JSONArray(json.toString())))
    }

    @Test
    fun parseBlocksRejectsUnknownKinds() {
        rejected { FavoriteNoteRequests.parseBlocks(JSONArray(listOf(JSONObject().put("kind", "media")))) }
        rejected { FavoriteNoteRequests.parseBlocks(JSONArray(listOf(JSONObject().put("kind", "text")))) }
    }
}
