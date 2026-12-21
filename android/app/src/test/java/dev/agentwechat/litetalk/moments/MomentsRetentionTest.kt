package dev.agentwechat.litetalk.moments

import dev.agentwechat.litetalk.moments.retention.MomentsRetentionCodec
import dev.agentwechat.litetalk.moments.retention.MomentsRetentionPolicy
import dev.agentwechat.litetalk.moments.retention.MomentsRetentionRecord
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsRetentionTest {
    private val account = "acct-a"
    private val version = "a".repeat(64)

    private fun post(
        id: Long,
        content: String = "内容-$id",
        version: String = this.version,
        deleted: Boolean = false,
    ): MomentPost = MomentPost(
        id = id.toString(),
        publisher = "wxid_publisher",
        author = "作者$id",
        createdAt = 1_700_000_000L + id,
        content = content,
        location = "上海 · 外滩",
        mediaCount = 0,
        shareTitle = "",
        shareSource = "",
        likeCount = null,
        commentCount = null,
        likes = emptyList(),
        comments = emptyList(),
        deleted = deleted,
        version = version,
        liked = null,
    )

    private fun richPost(): MomentPost = MomentPost(
        id = "12345678901234567890",
        publisher = "wxid_publisher",
        author = "昵称",
        createdAt = 1_700_000_000L,
        content = "今天天气不错\n第二行",
        location = "上海 · 外滩",
        mediaCount = 1,
        shareTitle = "一篇文章",
        shareSource = "公众号",
        likeCount = 3L,
        commentCount = 1L,
        likes = listOf("张三", "李四", "王五"),
        comments = listOf(
            MomentComment(
                author = "评论作者",
                username = "wxid_commenter",
                content = "说得好",
                createdAt = 1_700_000_100L,
                replyUsername = "wxid_replied",
                images = listOf(
                    MomentCommentImage(
                        index = 0,
                        cacheKey = "c".repeat(64),
                        width = 640,
                        height = 480,
                        previewAvailable = true,
                        originalAvailable = false,
                        sourceHosts = listOf("img.example.com"),
                        unavailableReason = null,
                    ),
                ),
                emojis = listOf(
                    MomentCommentEmoji(
                        index = 1,
                        md5 = "d".repeat(32),
                        width = 64,
                        height = 64,
                        size = 2048,
                        desc = "微笑",
                        available = true,
                    ),
                ),
                imageCount = 2,
                emojiDescriptions = listOf("微笑", "鼓掌"),
                id = 7,
                id2 = "12345678901234567890",
                replyCommentId = 8,
                replyCommentId2 = "9876543210",
            ),
        ),
        deleted = false,
        version = "b".repeat(64),
        liked = true,
        shareUrl = "https://example.com/post",
        shareSubtitle = "摘要",
        media = listOf(
            MomentMedia(
                index = 0,
                cacheKey = "e".repeat(64),
                mediaType = 6,
                width = 1920,
                height = 1080,
                previewAvailable = true,
                originalAvailable = true,
                sourceHosts = listOf("cdn.example.com"),
                unavailableReason = null,
            ),
        ),
        mediaIssue = "部分资源不可用",
    )

    @Test
    fun codecRoundTripsEveryDisplayField() {
        val rich = richPost()
        val encoded = MomentsRetentionCodec.encode(rich)
        val decoded = MomentsRetentionCodec.decode(encoded)
        assertEquals(rich, decoded)
        assertEquals(1, JSONObject(encoded).getInt("schema"))
        assertEquals("今天天气不错\n第二行", decoded.content)
        assertNotNull(decoded.shareUrl)
        assertEquals(1, decoded.comments.single().images.size)
        assertEquals(2, decoded.comments.single().imageCount)
        assertEquals("微笑", decoded.comments.single().emojis.single().desc)
        assertEquals(6, decoded.media.single().mediaType)
        assertEquals("部分资源不可用", decoded.mediaIssue)
        assertEquals(64, decoded.comments.single().emojis.single().width)

        val bare = post(7)
        val bareDecoded = MomentsRetentionCodec.decode(MomentsRetentionCodec.encode(bare))
        assertEquals(bare, bareDecoded)
        assertNull(bareDecoded.likeCount)
        assertNull(bareDecoded.commentCount)
        assertNull(bareDecoded.liked)
        assertNull(bareDecoded.shareUrl)
        assertTrue(bareDecoded.comments.isEmpty())
        assertTrue(bareDecoded.media.isEmpty())
    }

    @Test
    fun codecRejectsWrongSchemaBadIdBadVersion() {
        val encoded = MomentsRetentionCodec.encode(richPost())
        assertThrows(IllegalArgumentException::class.java) {
            MomentsRetentionCodec.decode(JSONObject(encoded).put("schema", 2).toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            MomentsRetentionCodec.decode(JSONObject(encoded).put("id", "01").toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            MomentsRetentionCodec.decode(JSONObject(encoded).put("version", "A".repeat(64)).toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            MomentsRetentionCodec.decode("{not json")
        }
    }

    @Test
    fun canonicalIdsAndVersionsAreStrict() {
        assertTrue(MomentsRetentionCodec.canonicalId("1"))
        assertTrue(MomentsRetentionCodec.canonicalId("18446744073709551615"))
        assertFalse(MomentsRetentionCodec.canonicalId("0"))
        assertFalse(MomentsRetentionCodec.canonicalId("01"))
        assertFalse(MomentsRetentionCodec.canonicalId(""))
        assertFalse(MomentsRetentionCodec.canonicalId("18446744073709551616"))
        assertTrue(MomentsRetentionCodec.validVersion("a".repeat(64)))
        assertFalse(MomentsRetentionCodec.validVersion("a".repeat(63)))
        assertFalse(MomentsRetentionCodec.validVersion("A".repeat(64)))
    }

    @Test
    fun activeWindowIs500AndEvictsTheOldestId() {
        val incoming = (1..501).map { post(it.toLong()) }
        val merged = MomentsRetentionPolicy.merge(account, emptyList(), incoming, now = 1000)
        assertEquals(501, merged.saved)
        assertEquals(0, merged.skipped)
        assertEquals(1, merged.evicted)
        assertEquals(500, merged.records.size)
        assertEquals(500, merged.records.map { it.postId }.distinct().size)
        assertEquals("501", merged.records.first().postId)
        assertEquals("2", merged.records.last().postId)
        assertFalse(merged.records.any { it.postId == "1" })
    }

    @Test
    fun leastRecentlyViewedIsEvictedAndRevisitRevivesIt() {
        var records = MomentsRetentionPolicy.merge(account, emptyList(), listOf(post(1)), now = 100).records
        records = MomentsRetentionPolicy.merge(account, records, listOf(post(2)), now = 200, window = 2).records
        records = MomentsRetentionPolicy.merge(account, records, listOf(post(3)), now = 300, window = 2).records
        assertEquals(listOf("3", "2"), records.map { it.postId })

        records = MomentsRetentionPolicy.merge(account, records, listOf(post(2)), now = 400, window = 2).records
        assertEquals(listOf("2", "3"), records.map { it.postId })

        val result = MomentsRetentionPolicy.merge(account, records, listOf(post(4)), now = 500, window = 2)
        assertEquals(listOf("4", "2"), result.records.map { it.postId })
        assertEquals(1, result.evicted)
    }

    @Test
    fun equalViewTimesKeepHigherIds() {
        val merged = MomentsRetentionPolicy.merge(
            account, emptyList(), listOf(post(1), post(2), post(3)), now = 500, window = 2,
        )
        assertEquals(listOf("3", "2"), merged.records.map { it.postId })
        assertEquals(1, merged.evicted)
    }

    @Test
    fun accountsAreIsolatedInMergeAndHide() {
        val bRecords = MomentsRetentionPolicy.merge("acct-b", emptyList(), listOf(post(1), post(2)), now = 100).records
        val aRecords = MomentsRetentionPolicy.merge(account, emptyList(), listOf(post(3), post(4)), now = 200).records
        val merged = MomentsRetentionPolicy.merge(account, bRecords + aRecords, listOf(post(5)), now = 300, window = 2)
        assertEquals(bRecords, merged.records.filter { it.account == "acct-b" })
        assertEquals(listOf("5", "4"), merged.records.filter { it.account == account }.map { it.postId })
        assertEquals(1, merged.evicted)

        val hidden = MomentsRetentionPolicy.setHidden(bRecords + aRecords, "acct-b", "1", true, 42)
        assertTrue(hidden.first { it.account == "acct-b" && it.postId == "1" }.hidden)
        assertEquals(42L, hidden.first { it.account == "acct-b" && it.postId == "1" }.hiddenAt)
        assertEquals(aRecords, hidden.filter { it.account == account })
        assertFalse(hidden.first { it.account == "acct-b" && it.postId == "2" }.hidden)
        assertEquals(bRecords, MomentsRetentionPolicy.setHidden(bRecords + aRecords, account, "1", true, 42).filter { it.account == "acct-b" })
    }

    @Test
    fun hiddenPostStaysHiddenAcrossRefreshAndIsNotRereadAsNew() {
        val first = MomentsRetentionPolicy.merge(account, emptyList(), listOf(post(1)), now = 10).records
        val hiddenRecords = MomentsRetentionPolicy.setHidden(first, account, "1", true, 20)
        val refreshed = MomentsRetentionPolicy.merge(
            account, hiddenRecords, listOf(post(1, content = "更新后的内容")), now = 30,
        ).records
        val record = refreshed.single()
        assertTrue(record.hidden)
        assertEquals(20L, record.hiddenAt)
        assertEquals(10L, record.lastViewedAt)
        assertEquals("更新后的内容", MomentsRetentionCodec.decode(record.postJson).content)
        assertTrue(MomentsRetentionPolicy.snapshot(account, refreshed).posts.isEmpty())
        assertEquals(0, MomentsRetentionPolicy.snapshot(account, refreshed).posts.size)

        val unhidden = MomentsRetentionPolicy.setHidden(refreshed, account, "1", false, 0)
        assertFalse(unhidden.single().hidden)
        assertEquals(0L, unhidden.single().hiddenAt)
        assertEquals(listOf("1"), MomentsRetentionPolicy.snapshot(account, unhidden).posts.map { it.id })
    }

    @Test
    fun mergeSkipsInvalidIdsVersionsAndOversizedPosts() {
        val badId = post(2).copy(id = "02")
        val zeroId = post(0)
        val badVersion = post(3).copy(version = "z".repeat(64))
        val oversized = post(4, content = "x".repeat(MomentsRetentionCodec.MAX_POST_BYTES + 10))
        val merged = MomentsRetentionPolicy.merge(
            account, emptyList(), listOf(post(5), badId, zeroId, badVersion, oversized), now = 5,
        )
        assertEquals(1, merged.saved)
        assertEquals(4, merged.skipped)
        assertEquals(listOf("5"), merged.records.map { it.postId })
    }

    @Test
    fun mergeRejectsDuplicateIncomingIds() {
        assertThrows(IllegalArgumentException::class.java) {
            MomentsRetentionPolicy.merge(account, emptyList(), listOf(post(1), post(1)), now = 1)
        }
    }

    @Test
    fun byteBudgetEvictsOldestUntilWithinLimit() {
        val unit = MomentsRetentionPolicy.merge(account, emptyList(), listOf(post(1)), now = 1).records.single().payloadBytes
        val merged = MomentsRetentionPolicy.merge(
            account, emptyList(), listOf(post(1), post(2), post(3)), now = 10,
            maxBytes = unit.toLong() * 2,
        )
        assertEquals(2, merged.records.size)
        assertEquals(listOf("3", "2"), merged.records.map { it.postId })
        assertEquals(1, merged.evicted)
        assertTrue(merged.records.sumOf { it.payloadBytes.toLong() } <= unit.toLong() * 2)
    }

    @Test
    fun snapshotFiltersAccountHiddenAndBrokenRecordsAndSortsByIdDesc() {
        val aRecords = MomentsRetentionPolicy.merge(account, emptyList(), listOf(post(1), post(2), post(3)), now = 1).records
        val bRecords = MomentsRetentionPolicy.merge("acct-b", emptyList(), listOf(post(100)), now = 2).records
        val hidden = MomentsRetentionPolicy.setHidden(aRecords, account, "2", true, 3)
        val broken = hidden.first { it.postId == "1" }.copy(postJson = "{broken")
        val mismatch = hidden.first { it.postId == "3" }.copy(postJson = hidden.first { it.postId == "2" }.postJson)
        val all = bRecords + hidden.filterNot { it.postId == "1" || it.postId == "3" } + broken + mismatch

        val snapshot = MomentsRetentionPolicy.snapshot(account, all, more = true, limited = false)
        assertTrue(snapshot.posts.isEmpty())
        assertTrue(snapshot.more)
        assertFalse(snapshot.limited)

        val plain = MomentsRetentionPolicy.snapshot(account, bRecords + hidden)
        assertEquals(listOf("3", "1"), plain.posts.map { it.id })
        assertEquals(listOf("100"), MomentsRetentionPolicy.visiblePosts("acct-b", bRecords + hidden).map { it.id })
    }

    @Test
    fun withoutPostOnlyRemovesThatPost() {
        val snapshot = MomentsSnapshot(listOf(post(1), post(2)), more = true, limited = true)
        val result = MomentsRetentionPolicy.withoutPost(snapshot, "1")
        assertEquals(listOf("2"), result.posts.map { it.id })
        assertTrue(result.more)
        assertTrue(result.limited)
        assertEquals(2, snapshot.posts.size)
    }

    @Test
    fun localVerificationCountsValidHiddenInvalidExcessAndBytes() {
        val records = MomentsRetentionPolicy.merge(account, emptyList(), listOf(post(1), post(2), post(3)), now = 10).records
        val hidden = MomentsRetentionPolicy.setHidden(records, account, "2", true, 20)

        val intact = MomentsRetentionPolicy.verification(account, hidden)
        assertEquals(3, intact.total)
        assertEquals(3, intact.valid)
        assertEquals(0, intact.invalid)
        assertEquals(1, intact.hidden)
        assertEquals(0, intact.excess)
        assertEquals(2, intact.active)
        assertTrue(intact.healthy)
        assertEquals(10L, intact.oldestViewedAt)
        assertEquals(10L, intact.newestViewedAt)
        assertEquals(hidden.sumOf { it.payloadBytes.toLong() }, intact.bytes)

        val broken = hidden.first { it.postId == "1" }.copy(postJson = "{broken")
        val duplicate = hidden.first { it.postId == "3" }
        val damaged = hidden.filterNot { it.postId == "1" } + broken + duplicate
        val verification = MomentsRetentionPolicy.verification(account, damaged)
        assertEquals(4, verification.total)
        assertEquals(2, verification.valid)
        assertEquals(2, verification.invalid)
        assertEquals(1, verification.hidden)
        assertFalse(verification.healthy)

        val overflow = MomentsRetentionPolicy.verification(account, hidden, window = 2)
        assertEquals(1, overflow.excess)
        assertFalse(overflow.healthy)

        val overBytes = MomentsRetentionPolicy.verification(account, hidden, maxBytes = 1)
        assertEquals(0, overBytes.excess)
        assertFalse(overBytes.healthy)

        val otherAccount = MomentsRetentionPolicy.verification("acct-b", hidden)
        assertEquals(0, otherAccount.total)
        assertTrue(otherAccount.healthy)
        assertNull(otherAccount.oldestViewedAt)
    }

    @Test
    fun verificationTargetsSkipDeletedAndHiddenAndCapAt100() {
        val posts = (1..120).map { post(it.toLong(), deleted = it % 30 == 0) }
        val records = MomentsRetentionPolicy.setHidden(
            MomentsRetentionPolicy.merge(account, emptyList(), posts, now = 1).records, account, "1", true, 2,
        )
        val allTargets = MomentsRetentionPolicy.verificationTargets(account, records, limit = 200)
        assertEquals(115, allTargets.size)
        assertFalse(allTargets.any { it.deleted || it.id == "1" })
        assertEquals(listOf("119", "118", "117"), allTargets.take(3).map { it.id })

        val capped = MomentsRetentionPolicy.verificationTargets(account, records)
        assertEquals(MomentsRetentionPolicy.VERIFY_TARGET_LIMIT, capped.size)
        assertFalse(capped.any { it.deleted || it.id == "1" })
    }
}
