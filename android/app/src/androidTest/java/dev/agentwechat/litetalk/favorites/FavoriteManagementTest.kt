package dev.agentwechat.litetalk.favorites

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.chat.FavoriteTarget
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
 * 云收藏管理协议的纯函数测试：标签目录、写入回执、批量删除/打标签、标签索引与附件元数据。
 * 全部使用合成回执，不触网、不读真实会话。
 */
@RunWith(AndroidJUnit4::class)
class FavoriteManagementTest {
    private val account = "wxid_favorite_manage"
    private val revision = "a".repeat(64)
    private val operation = "0".repeat(32)

    // ---- fixtures ----

    private fun catalogReply(
        revisionValue: String = revision,
        item: JSONObject? = null,
        rows: JSONArray = JSONArray(),
    ): JSONObject {
        val payload = JSONObject().put("revision", revisionValue).put("rows", rows)
        if (item != null) payload.put("item", item)
        return JSONObject().put("kind", "cloud_favorite_catalog").put("account", account)
            .put("cloudFavoriteCatalog", payload)
    }

    private fun row(id: Long = 1L, name: String = "标签", bound: Boolean = false): JSONObject =
        JSONObject().put("id", id).put("name", name).put("bound", bound)

    private fun deleteRow(id: Long, deleted: Boolean = true): JSONObject =
        JSONObject().put("id", id).put("deleted", deleted)

    private fun tagRow(id: Long, status: String = "added"): JSONObject =
        JSONObject().put("id", id).put("status", status)

    private fun writeReply(
        outcome: String,
        id: Long? = null,
        deleteResults: JSONArray? = null,
        tagResults: JSONArray? = null,
        inlineSaveIssue: String? = null,
        saveRejectionCode: String? = null,
        noteSaveIssue: String? = null,
        replyAccount: String = account,
    ): JSONObject {
        val payload = JSONObject().put("outcome", outcome)
        if (id == null) payload.put("id", JSONObject.NULL) else payload.put("id", id)
        if (deleteResults != null) payload.put("deleteResults", deleteResults)
        if (tagResults != null) payload.put("tagResults", tagResults)
        if (inlineSaveIssue != null) payload.put("inlineSaveIssue", inlineSaveIssue)
        if (saveRejectionCode != null) payload.put("saveRejectionCode", saveRejectionCode)
        if (noteSaveIssue != null) payload.put("noteSaveIssue", noteSaveIssue)
        return JSONObject().put("kind", "cloud_favorite_write").put("account", replyAccount)
            .put("cloudFavoriteWrite", payload)
    }

    private fun assetsReply(assets: JSONArray): JSONObject = JSONObject().put("assets", assets)

    private fun assetJson(
        index: Int = 0,
        kind: String = "image",
        title: String = "图片",
        format: String = "JPG",
        size: Long = 10L,
        thumbnail: Boolean = false,
        anchor: String? = null,
    ): JSONObject = JSONObject()
        .put("index", index).put("kind", kind).put("title", title)
        .put("format", format).put("size", size).put("thumbnail", thumbnail)
        .put("anchor", anchor ?: JSONObject.NULL)

    private fun rejected(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            return
        }
        fail("无效输入必须被拒绝")
    }

    // ---- 标签目录 ----

    @Test
    fun catalogParsesRevisionItemAndRows() {
        val catalog = FavoriteCatalog.parse(
            catalogReply(
                item = JSONObject().put("id", 7).put("sequence", 9),
                rows = JSONArray(listOf(row(1, "工作", true), row(2, "重要"))),
            ),
            account,
        )
        assertEquals(revision, catalog.revision)
        assertEquals(FavoriteTarget(7, 9), catalog.item)
        assertEquals(2, catalog.rows.size)
        assertEquals(FavoriteCatalogRow(1, "工作", true), catalog.find(1))
        assertFalse(requireNotNull(catalog.find(2)).bound)
        assertNull(catalog.find(3))
    }

    @Test
    fun catalogWithoutItemIsAllowed() {
        val catalog = FavoriteCatalog.parse(catalogReply(), account)
        assertNull(catalog.item)
        assertTrue(catalog.rows.isEmpty())
    }

    @Test
    fun catalogRejectsWrongKindOrAccount() {
        rejected { FavoriteCatalog.parse(catalogReply().put("kind", "other"), account) }
        rejected { FavoriteCatalog.parse(catalogReply().put("account", "wxid_other"), account) }
        rejected { FavoriteCatalog.parse(JSONObject().put("kind", "cloud_favorite_catalog"), account) }
    }

    @Test
    fun catalogRejectsInvalidRevision() {
        listOf("", "A".repeat(64), "a".repeat(63), "a".repeat(65), "g".repeat(64)).forEach { bad ->
            rejected { FavoriteCatalog.parse(catalogReply(bad), account) }
        }
    }

    @Test
    fun catalogRejectsDuplicateOrInvalidRows() {
        rejected { FavoriteCatalog.parse(catalogReply(rows = JSONArray(listOf(row(1), row(1)))), account) }
        rejected { FavoriteCatalog.parse(catalogReply(rows = JSONArray(listOf(row(0)))), account) }
        rejected { FavoriteCatalog.parse(catalogReply(rows = JSONArray(listOf(row(4_294_967_296L)))), account) }
        rejected { FavoriteCatalog.parse(catalogReply(rows = JSONArray(listOf(row(1, " 前后空白 ")))), account) }
        rejected { FavoriteCatalog.parse(catalogReply(rows = JSONArray(listOf(row(1, "逗号,名")))), account) }
        rejected { FavoriteCatalog.parse(catalogReply(rows = JSONArray(listOf(row(1, "标".repeat(41))))), account) }
        rejected { FavoriteCatalog.parse(catalogReply(rows = JSONArray(listOf(JSONObject().put("id", 1).put("name", "x")))), account) }
    }

    @Test
    fun catalogRejectsMoreThanOneThousandRows() {
        val many = JSONArray((1..1001L).map { row(it) })
        rejected { FavoriteCatalog.parse(catalogReply(rows = many), account) }
    }

    @Test
    fun catalogRejectsInvalidItemTarget() {
        rejected { FavoriteCatalog.parse(catalogReply(item = JSONObject().put("id", 0).put("sequence", 1)), account) }
        rejected { FavoriteCatalog.parse(catalogReply(item = JSONObject().put("id", 1).put("sequence", 0)), account) }
        rejected { FavoriteCatalog.parse(catalogReply(item = JSONObject().put("id", 4_294_967_296L).put("sequence", 1)), account) }
    }

    @Test
    fun catalogNameProblemMatchesTheWireRules() {
        assertNull(catalogNameProblem("工作"))
        assertEquals("标签名不能为空", catalogNameProblem("   "))
        assertEquals("标签名最多 80 字节", catalogNameProblem("标".repeat(27)))
        assertEquals("标签名首尾不能有空白", catalogNameProblem("工作 "))
        assertNotNull(catalogNameProblem("工作,学习"))
        assertNotNull(catalogNameProblem("工作，学习"))
        assertNotNull(catalogNameProblem("工作\u0001"))
    }

    // ---- 标签目录请求 ----

    @Test
    fun catalogReadRequestCarriesOptionalItem() {
        val withoutItem = FavoriteCatalogRequests.read(account, null)
        assertEquals(setOf("action", "account", "request"), withoutItem.keys().asSequence().toSet())
        assertEquals("cloud_favorite_catalog", withoutItem.getString("action"))
        assertFalse(withoutItem.getJSONObject("request").has("item"))

        val withItem = FavoriteCatalogRequests.read(account, FavoriteTarget(5, 6))
        val item = withItem.getJSONObject("request").getJSONObject("item")
        assertEquals(5L, item.getLong("id"))
        assertEquals(6L, item.getLong("sequence"))
    }

    @Test
    fun catalogEditRequestsCarryOperationRevisionAndChange() {
        val rename = FavoriteCatalogRequests.rename(account, operation, revision, 3, "新名")
        assertEquals("cloud_favorite_catalog", rename.getString("action"))
        assertEquals(account, rename.getString("account"))
        assertCatalogEdit(rename, "rename") { change ->
            assertEquals(3L, change.getLong("id"))
            assertEquals("新名", change.getString("name"))
        }
        assertCatalogEdit(FavoriteCatalogRequests.delete(account, operation, revision, 4), "delete") { change ->
            assertEquals(4L, change.getLong("id"))
        }
        assertCatalogEdit(FavoriteCatalogRequests.bind(account, operation, revision, 5), "bind") { change ->
            assertEquals(5L, change.getLong("id"))
        }
        assertCatalogEdit(FavoriteCatalogRequests.unbind(account, operation, revision, 6), "unbind") { change ->
            assertEquals(6L, change.getLong("id"))
        }
        assertCatalogEdit(FavoriteCatalogRequests.create(account, operation, revision, "新标签"), "create") { change ->
            assertEquals("新标签", change.getString("name"))
        }
    }

    private fun assertCatalogEdit(
        request: JSONObject,
        kind: String,
        check: (JSONObject) -> Unit,
    ) {
        val edit = request.getJSONObject("request").getJSONObject("edit")
        assertEquals(operation, edit.getString("operation"))
        assertEquals(revision, edit.getString("revision"))
        val change = edit.getJSONObject("change")
        assertEquals(kind, change.getString("kind"))
        check(change)
    }

    @Test
    fun catalogEditRejectsInvalidOperationOrRevision() {
        rejected { FavoriteCatalogRequests.delete(account, "A".repeat(32), revision, 1) }
        rejected { FavoriteCatalogRequests.delete(account, "0".repeat(31), revision, 1) }
        rejected { FavoriteCatalogRequests.delete(account, operation, "A".repeat(64), 1) }
    }

    @Test
    fun catalogEditRejectsInvalidTagName() {
        // 改名与新建在本地就套用与回执解析相同的标签名规则，非法名称不会发往云端。
        rejected { FavoriteCatalogRequests.rename(account, operation, revision, 1, " 前后空白 ") }
        rejected { FavoriteCatalogRequests.rename(account, operation, revision, 1, "") }
        rejected { FavoriteCatalogRequests.rename(account, operation, revision, 1, "甲,乙") }
        rejected { FavoriteCatalogRequests.create(account, operation, revision, "甲，乙") }
        rejected { FavoriteCatalogRequests.create(account, operation, revision, "a".repeat(81)) }
        assertEquals("a".repeat(80), FavoriteCatalogRequests.create(account, operation, revision, "a".repeat(80))
            .getJSONObject("request").getJSONObject("edit").getJSONObject("change").getString("name"))
    }

    // ---- 写入回执 ----

    @Test
    fun writeReceiptAcceptedCarriesId() {
        val receipt = FavoriteWriteReceipt.parse(writeReply("accepted", 4_294_967_295L), account)
        assertTrue(receipt.accepted)
        assertFalse(receipt.notSubmitted)
        assertEquals(4_294_967_295L, receipt.id)
        assertTrue(receipt.deleteResults.isEmpty())
        assertTrue(receipt.tagResults.isEmpty())
        assertNull(receipt.inlineSaveIssue)
        assertNull(receipt.saveRejectionCode)
        assertNull(receipt.noteSaveIssue)
    }

    @Test
    fun writeReceiptRejectsWrongKindAccountOrOutcome() {
        rejected { FavoriteWriteReceipt.parse(writeReply("accepted", 1).put("kind", "other"), account) }
        rejected { FavoriteWriteReceipt.parse(writeReply("accepted", 1, replyAccount = "wxid_other"), account) }
        rejected { FavoriteWriteReceipt.parse(writeReply("maybe", 1), account) }
        rejected { FavoriteWriteReceipt.parse(JSONObject().put("kind", "cloud_favorite_write").put("account", account), account) }
    }

    @Test
    fun writeReceiptRejectsIdOutsideItsOutcome() {
        rejected { FavoriteWriteReceipt.parse(writeReply("rejected", 1), account) }
        rejected { FavoriteWriteReceipt.parse(writeReply("not_submitted", 1), account) }
        rejected { FavoriteWriteReceipt.parse(writeReply("accepted", 0), account) }
        rejected { FavoriteWriteReceipt.parse(writeReply("accepted", 4_294_967_296L), account) }
        // 回执层允许 accepted/needs_review 不带编号；是否缺编号由 FavoriteCreator 再收紧。
        assertNull(FavoriteWriteReceipt.parse(writeReply("accepted"), account).id)
        assertEquals(9L, FavoriteWriteReceipt.parse(writeReply("needs_review", 9), account).id)
    }

    @Test
    fun writeReceiptParsesDeleteResults() {
        val receipt = FavoriteWriteReceipt.parse(
            writeReply("accepted", 1, deleteResults = JSONArray(listOf(deleteRow(3, true), deleteRow(4, false)))),
            account,
        )
        assertEquals(listOf(BatchDeleteResult(3, true), BatchDeleteResult(4, false)), receipt.deleteResults)
        assertTrue(receipt.tagResults.isEmpty())
    }

    @Test
    fun writeReceiptParsesTagResults() {
        val receipt = FavoriteWriteReceipt.parse(
            writeReply("needs_review", null, tagResults = JSONArray(listOf(tagRow(3, "added"), tagRow(4, "skipped")))),
            account,
        )
        assertEquals(listOf(BatchTagResult(3, "added"), BatchTagResult(4, "skipped")), receipt.tagResults)
        assertTrue(receipt.deleteResults.isEmpty())
    }

    @Test
    fun writeReceiptRejectsBothBatchArraysAtOnce() {
        rejected {
            FavoriteWriteReceipt.parse(
                writeReply(
                    "accepted", 1,
                    deleteResults = JSONArray(listOf(deleteRow(1))),
                    tagResults = JSONArray(listOf(tagRow(2))),
                ),
                account,
            )
        }
    }

    @Test
    fun writeReceiptRejectsInlineSaveFieldsOnBatchResults() {
        rejected {
            FavoriteWriteReceipt.parse(
                writeReply("accepted", 1, deleteResults = JSONArray(listOf(deleteRow(1))), inlineSaveIssue = "collision"),
                account,
            )
        }
        rejected {
            FavoriteWriteReceipt.parse(
                writeReply("accepted", 1, tagResults = JSONArray(listOf(tagRow(1))), saveRejectionCode = "invalid_tag"),
                account,
            )
        }
        // noteSaveIssue 不属于互斥字段，可与批量结果一起出现。
        val receipt = FavoriteWriteReceipt.parse(
            writeReply("accepted", 1, deleteResults = JSONArray(listOf(deleteRow(1))), noteSaveIssue = "note_conflict"),
            account,
        )
        assertEquals("note_conflict", receipt.noteSaveIssue)
    }

    @Test
    fun writeReceiptValidatesBatchRows() {
        rejected { FavoriteWriteReceipt.parse(writeReply("accepted", 1, deleteResults = JSONArray()), account) }
        rejected {
            FavoriteWriteReceipt.parse(
                writeReply("accepted", 1, deleteResults = JSONArray((1..21L).map { deleteRow(it) })),
                account,
            )
        }
        rejected {
            FavoriteWriteReceipt.parse(
                writeReply("accepted", 1, deleteResults = JSONArray(listOf(deleteRow(1), deleteRow(1)))),
                account,
            )
        }
        rejected {
            FavoriteWriteReceipt.parse(
                writeReply("accepted", 1, deleteResults = JSONArray(listOf(JSONObject().put("id", 1).put("deleted", "yes")))),
                account,
            )
        }
        rejected {
            FavoriteWriteReceipt.parse(writeReply("accepted", 1, deleteResults = JSONArray(listOf(deleteRow(0)))), account)
        }
        rejected { FavoriteWriteReceipt.parse(writeReply("accepted", 1, tagResults = JSONArray(listOf(tagRow(1, "")))), account) }
        rejected {
            FavoriteWriteReceipt.parse(writeReply("accepted", 1, tagResults = JSONArray(listOf(tagRow(1, "a".repeat(33))))), account)
        }
    }

    @Test
    fun writeReceiptCapturesInlineSaveFields() {
        val receipt = FavoriteWriteReceipt.parse(
            writeReply(
                "rejected",
                inlineSaveIssue = "duplicate",
                saveRejectionCode = "invalid_parameter",
                noteSaveIssue = "note_busy",
            ),
            account,
        )
        assertEquals("duplicate", receipt.inlineSaveIssue)
        assertEquals("invalid_parameter", receipt.saveRejectionCode)
        assertEquals("note_busy", receipt.noteSaveIssue)
        assertFalse(receipt.accepted)
    }

    @Test
    fun outcomeLabelsTellTheUserWhatToDo() {
        assertTrue(outcomeLabelFor("accepted").contains("云端已确认"))
        assertTrue(outcomeLabelFor("rejected").contains("拒绝"))
        assertTrue(outcomeLabelFor("not_submitted").contains("尚未提交"))
        assertTrue(outcomeLabelFor("needs_review").contains("待核对"))
    }

    private fun outcomeLabelFor(outcome: String): String =
        FavoriteWrites.outcomeLabel(FavoriteWriteReceipt.parse(writeReply(outcome, if (outcome == "accepted") 1 else null), account))

    // ---- 链接收藏 ----

    @Test
    fun linkProblemEnforcesTitleAndAddressRules() {
        assertEquals("标题不能为空", FavoriteWrites.linkProblem("   ", "https://example.com"))
        assertEquals("标题最多 256 字节", FavoriteWrites.linkProblem("a".repeat(257), "https://example.com"))
        assertEquals("标题不能含控制字符", FavoriteWrites.linkProblem("标题\u0001", "https://example.com"))
        assertEquals("网址不能为空", FavoriteWrites.linkProblem("标题", "   "))
        assertEquals("网址最多 8192 字节", FavoriteWrites.linkProblem("标题", "https://" + "a".repeat(8192)))
        assertEquals("网址不能含空白或控制字符", FavoriteWrites.linkProblem("标题", "https://a b"))
        assertEquals("网址需带协议头，如 https://", FavoriteWrites.linkProblem("标题", "example.com"))
        assertNull(FavoriteWrites.linkProblem(" 标题 ", " https://example.com/path "))
        assertNull(FavoriteWrites.linkProblem("标题", "a://b"))
        assertNull(FavoriteWrites.linkProblem("标".repeat(85), "https://example.com"))
    }

    @Test
    fun newLinkAndEditLinkTrimAndWrapTheCommand() {
        val created = FavoriteWrites.newLink(account, operation, " 标题 ", " https://example.com ")
        assertEquals("cloud_favorite_write", created.getString("action"))
        assertEquals(account, created.getString("account"))
        val command = created.getJSONObject("command")
        assertEquals("save_link", command.getString("kind"))
        assertEquals(operation, command.getString("operation"))
        assertEquals("标题", command.getString("title"))
        assertEquals("https://example.com", command.getString("address"))

        val edited = FavoriteWrites.editLink(account, operation, 8, 9, "标题", "https://example.com")
        val edit = edited.getJSONObject("command")
        assertEquals("edit_link", edit.getString("kind"))
        assertEquals(8L, edit.getLong("id"))
        assertEquals(9L, edit.getLong("sequence"))
    }

    // ---- 批量写入 ----

    @Test
    fun batchProblemRequiresTwoToLimitItemsWithStrictlyIncreasingIds() {
        assertEquals("至少选择 2 条收藏", FavoriteWrites.batchProblem(emptyList(), 10))
        assertEquals("至少选择 2 条收藏", FavoriteWrites.batchProblem(listOf(FavoriteTarget(1, 1)), 10))
        assertEquals("一次最多操作 2 条收藏", FavoriteWrites.batchProblem((1..3L).map { FavoriteTarget(it, it) }, 2))
        assertNull(FavoriteWrites.batchProblem(listOf(FavoriteTarget(3, 1), FavoriteTarget(1, 1)), 10))
        assertEquals("所选收藏必须按编号严格递增", FavoriteWrites.batchProblem(listOf(FavoriteTarget(1, 1), FavoriteTarget(1, 2)), 10))
        assertEquals("所选收藏编号无效", FavoriteWrites.batchProblem(listOf(FavoriteTarget(0, 1), FavoriteTarget(1, 1)), 10))
        assertEquals("所选收藏编号无效", FavoriteWrites.batchProblem(listOf(FavoriteTarget(1, 0), FavoriteTarget(2, 1)), 10))
        assertEquals("所选收藏编号无效", FavoriteWrites.batchProblem(listOf(FavoriteTarget(1, 4_294_967_296L), FavoriteTarget(2, 1)), 10))
    }

    @Test
    fun deleteBatchSortsTargetsAndIsBounded() {
        val request = FavoriteWrites.deleteBatch(
            account, operation,
            listOf(FavoriteTarget(9, 2), FavoriteTarget(3, 1)),
        )
        val command = request.getJSONObject("command")
        assertEquals("delete_batch", command.getString("kind"))
        val targets = command.getJSONArray("targets")
        assertEquals(2, targets.length())
        assertEquals(3L, targets.getJSONObject(0).getLong("id"))
        assertEquals(1L, targets.getJSONObject(0).getLong("sequence"))
        assertEquals(9L, targets.getJSONObject(1).getLong("id"))
        assertEquals(2L, targets.getJSONObject(1).getLong("sequence"))

        val ten = (1..10L).map { FavoriteTarget(it, it) }
        assertEquals(10, FavoriteWrites.deleteBatch(account, operation, ten).getJSONObject("command").getJSONArray("targets").length())
        rejected { FavoriteWrites.deleteBatch(account, operation, (1..11L).map { FavoriteTarget(it, it) }) }
        rejected { FavoriteWrites.deleteBatch(account, operation, emptyList()) }
    }

    @Test
    fun tagsProblemEnforcesCountBytesAndCharacters() {
        assertEquals("每条追加 1–12 个标签", FavoriteWrites.tagsProblem(emptyList()))
        assertEquals("每条追加 1–12 个标签", FavoriteWrites.tagsProblem((1..13).map { "t" + it }))
        assertEquals("每个标签 1–80 字节", FavoriteWrites.tagsProblem(listOf("")))
        assertEquals("每个标签 1–80 字节", FavoriteWrites.tagsProblem(listOf("a".repeat(81))))
        assertNotNull(FavoriteWrites.tagsProblem(listOf(" 前导空格")))
        assertNotNull(FavoriteWrites.tagsProblem(listOf("a,b")))
        assertNotNull(FavoriteWrites.tagsProblem(listOf("a，b")))
        assertNotNull(FavoriteWrites.tagsProblem(listOf("a\u0001b")))
        assertEquals("标签不能重复", FavoriteWrites.tagsProblem(listOf("a", "a")))
        assertNull(FavoriteWrites.tagsProblem(listOf("工作", "重要", "a".repeat(80))))
        assertNull(FavoriteWrites.tagsProblem((1..12).map { "t" + it }))
    }

    @Test
    fun addTagsBatchCarriesSharedTagsAndSortedTargets() {
        val request = FavoriteWrites.addTagsBatch(
            account, operation,
            listOf(FavoriteTarget(5, 1), FavoriteTarget(2, 3)),
            listOf("工作", "重要"),
        )
        val command = request.getJSONObject("command")
        assertEquals("add_tags_batch", command.getString("kind"))
        assertEquals(listOf("工作", "重要"), command.getJSONArray("tags").let { array -> List(array.length()) { array.getString(it) } })
        assertEquals(2L, command.getJSONArray("targets").getJSONObject(0).getLong("id"))
        rejected { FavoriteWrites.addTagsBatch(account, operation, listOf(FavoriteTarget(1, 1), FavoriteTarget(2, 2)), emptyList()) }
        rejected {
            FavoriteWrites.addTagsBatch(
                account, operation,
                (1..21L).map { FavoriteTarget(it, it) },
                listOf("工作"),
            )
        }
    }

    // ---- 标签索引 ----

    private fun tagIndexReply(entries: JSONArray, replyAccount: String = account): JSONObject =
        JSONObject().put("kind", "cloud_favorite_tag_index").put("account", replyAccount)
            .put("cloudFavoriteTagIndex", JSONObject().put("entries", entries))

    private fun entry(id: Long, tags: JSONArray?): JSONObject =
        JSONObject().put("id", id).apply { if (tags != null) put("tags", tags) else put("tags", JSONObject.NULL) }

    @Test
    fun tagIndexRequestCarriesOneToTwentyTargets() {
        val request = FavoriteTagIndex.request(account, listOf(FavoriteTarget(1, 2), FavoriteTarget(3, 4)))
        assertEquals("cloud_favorite_tag_index", request.getString("action"))
        assertEquals(account, request.getString("account"))
        assertEquals(2, request.getJSONArray("targets").length())
        rejected { FavoriteTagIndex.request(account, emptyList()) }
        rejected { FavoriteTagIndex.request(account, (1..21L).map { FavoriteTarget(it, it) }) }
        rejected { FavoriteTagIndex.request(account, listOf(FavoriteTarget(0, 1))) }
        rejected { FavoriteTagIndex.request(account, listOf(FavoriteTarget(1, 4_294_967_296L))) }
    }

    @Test
    fun tagIndexParseKeepsMissingTagsAsNull() {
        val parsed = FavoriteTagIndex.parse(
            tagIndexReply(
                JSONArray(
                    listOf(
                        entry(1, JSONArray(listOf("工作", "重要"))),
                        entry(2, null),
                        entry(3, JSONArray()),
                    ),
                ),
            ),
            account,
        )
        assertEquals(listOf("工作", "重要"), parsed[1])
        assertNull(parsed[2])
        assertEquals(emptyList<String>(), parsed[3])
        assertEquals(3, parsed.size)
    }

    @Test
    fun tagIndexParseRejectsOversizeDuplicateAndInvalidRows() {
        rejected { FavoriteTagIndex.parse(tagIndexReply(JSONArray(), replyAccount = "wxid_other"), account) }
        rejected {
            FavoriteTagIndex.parse(
                tagIndexReply(JSONArray((1..21L).map { entry(it, null) })),
                account,
            )
        }
        rejected { FavoriteTagIndex.parse(tagIndexReply(JSONArray(listOf(entry(1, null), entry(1, null)))), account) }
        rejected { FavoriteTagIndex.parse(tagIndexReply(JSONArray(listOf(entry(0, null)))), account) }
        rejected {
            FavoriteTagIndex.parse(
                tagIndexReply(JSONArray(listOf(entry(1, JSONArray((1..13).map { "t" + it }))))),
                account,
            )
        }
        rejected {
            FavoriteTagIndex.parse(
                tagIndexReply(JSONArray(listOf(entry(1, JSONArray(listOf("a".repeat(81))))))),
                account,
            )
        }
    }

    // ---- 附件元数据 ----

    @Test
    fun assetParseMapsEveryField() {
        val assets = FavoriteAsset.parse(
            assetsReply(
                JSONArray(
                    listOf(
                        assetJson(index = 2, kind = "video", title = "视频", format = "MP4", size = 1024, thumbnail = true),
                        assetJson(index = 3, kind = "image", anchor = revision),
                    ),
                ),
            ),
        )
        assertEquals(2, assets.size)
        assertEquals(2, assets[0].index)
        assertEquals("video", assets[0].kind)
        assertEquals("视频", assets[0].title)
        assertEquals("MP4", assets[0].format)
        assertEquals(1024L, assets[0].bytes)
        assertTrue(assets[0].thumbnail)
        assertNull(assets[0].anchor)
        assertEquals(revision, assets[1].anchor)
    }

    @Test
    fun assetParseWithoutAssetsArrayIsEmpty() {
        assertTrue(FavoriteAsset.parse(JSONObject()).isEmpty())
    }

    @Test
    fun assetParseRejectsInvalidRows() {
        rejected { FavoriteAsset.parse(assetsReply(JSONArray(listOf(assetJson(index = 256))))) }
        rejected { FavoriteAsset.parse(assetsReply(JSONArray(listOf(assetJson(index = -1))))) }
        rejected { FavoriteAsset.parse(assetsReply(JSONArray(listOf(assetJson(anchor = "not-a-sha"))))) }
        rejected { FavoriteAsset.parse(assetsReply(JSONArray(listOf(assetJson(anchor = "A".repeat(64)))))) }
        rejected { FavoriteAsset.parse(assetsReply(JSONArray((1..257).map { assetJson(index = 0) }))) }
        rejected { FavoriteAsset.parse(assetsReply(JSONArray(listOf(JSONObject().put("index", 0).put("size", 1))))) }
    }

    @Test
    fun assetNegativeSizeIsClamped() {
        assertEquals(0L, FavoriteAsset.parse(assetsReply(JSONArray(listOf(assetJson(size = -5)))))[0].bytes)
    }

    @Test
    fun assetExportableCoversMediaAndFilesOnly() {
        assertTrue(assetOf(kind = "image").exportable)
        assertTrue(assetOf(kind = "video").exportable)
        assertTrue(assetOf(kind = "file").exportable)
        assertFalse(assetOf(kind = "note").exportable)
        assertFalse(assetOf(kind = "body").exportable)
        assertFalse(assetOf(kind = "audio").exportable)
    }

    private fun assetOf(kind: String, format: String = "JPG", title: String = "x", index: Int = 0): FavoriteAsset =
        FavoriteAsset.parse(assetsReply(JSONArray(listOf(assetJson(index = index, kind = kind, format = format, title = title)))))[0]

    @Test
    fun assetExtensionAndMimeFollowTheFormat() {
        assertEquals("jpg", assetOf(kind = "image", format = "JPG").extension)
        assertEquals("jpg", assetOf(kind = "image", format = "jpg").extension)
        assertEquals("bin", assetOf(kind = "file", format = "").extension)
        assertEquals("image/jpeg", assetOf(kind = "image", format = "jpg").mime)
        assertEquals("image/jpeg", assetOf(kind = "image", format = "JPEG").mime)
        assertEquals("image/png", assetOf(kind = "image", format = "png").mime)
        assertEquals("image/gif", assetOf(kind = "image", format = "gif").mime)
        assertEquals("image/webp", assetOf(kind = "image", format = "webp").mime)
        assertEquals("video/mp4", assetOf(kind = "video", format = "mp4").mime)
        assertEquals("application/pdf", assetOf(kind = "file", format = "pdf").mime)
        assertEquals("application/octet-stream", assetOf(kind = "file", format = "zip").mime)
        assertEquals("application/octet-stream", assetOf(kind = "file", format = "").mime)
    }

    @Test
    fun assetSuggestedNameSanitizesAndFallsBackToItsIndex() {
        assertEquals("favorite-asset-3.jpg", assetOf(kind = "image", title = "   ", index = 3).suggestedName)
        assertEquals("a_b_c.jpg", assetOf(kind = "image", title = "a/b:c").suggestedName)
        assertEquals("a_b_c_d.jpg", assetOf(kind = "image", title = "a\\b?c*d").suggestedName)
        assertEquals("报告.pdf", assetOf(kind = "file", format = "pdf", title = "报告").suggestedName)
        // 与 FavoriteAssetReader.sanitizeName 一致的清洗顺序：去掉首尾空白与首尾点，并截到 120 字符。
        assertEquals("a.jpg", assetOf(kind = "image", title = "  a  ").suggestedName)
        assertEquals("_a.jpg", assetOf(kind = "image", title = ".a.").suggestedName)
        assertEquals("a".repeat(120) + ".jpg", assetOf(kind = "image", title = "a".repeat(200)).suggestedName)
    }

    @Test
    fun assetFetchControlPinsIdSequenceRevisionAndSlot() {
        val record = JSONObject().put("id", 5).put("sequence", 9)
            .put("rich", JSONObject().put("revision", revision))
        val asset = FavoriteAsset.parse(assetsReply(JSONArray(listOf(assetJson(index = 2, thumbnail = true)))))[0]
        val control = FavoriteAsset.fetchControl(account, 42L, record, asset)
        assertEquals(42L, control.getLong("generation"))
        assertEquals(account, control.getString("account"))
        val selection = control.getJSONObject("selection")
        assertEquals(5L, selection.getLong("id"))
        assertEquals(9L, selection.getLong("sequence"))
        assertEquals(revision, selection.getString("revision"))
        assertEquals(2, selection.getInt("index"))
        assertTrue(selection.getBoolean("thumbnail"))
        assertEquals(2, asset.index)
    }

    // ---- 操作号与校验值 ----

    @Test
    fun sha256AndOperationValidatorsAreStrictLowercaseHex() {
        assertTrue(validSha256("a".repeat(64)))
        assertTrue(validSha256(revision))
        assertFalse(validSha256("A".repeat(64)))
        assertFalse(validSha256("a".repeat(63)))
        assertFalse(validSha256("a".repeat(65)))
        assertFalse(validSha256("g".repeat(64)))
        assertFalse(validSha256(""))

        assertTrue(validFavoriteOperation("0".repeat(32)))
        assertFalse(validFavoriteOperation("0".repeat(31)))
        assertFalse(validFavoriteOperation("0".repeat(33)))
        assertFalse(validFavoriteOperation("A".repeat(32)))
        assertFalse(validFavoriteOperation("11111111-2222-3333-4444-555555555555"))
    }

    @Test
    fun newFavoriteOperationIsAFreshThirtyTwoDigitHexToken() {
        val first = newFavoriteOperation()
        val second = newFavoriteOperation()
        assertTrue(first.matches(Regex("[0-9a-f]{32}")))
        assertTrue(validFavoriteOperation(first))
        assertFalse(first == second)
    }
}
