package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.favorites.CloudFavorite
import dev.agentwechat.litetalk.favorites.CloudFavoriteDetail
import dev.agentwechat.litetalk.favorites.CloudFavoritesInventory
import dev.agentwechat.litetalk.favorites.CloudFavoritesPage
import dev.agentwechat.litetalk.favorites.FavoritesReadState
import dev.agentwechat.litetalk.favorites.validFavoriteCursor
import dev.agentwechat.litetalk.favorites.FavoriteCreateJournal
import dev.agentwechat.litetalk.favorites.FavoriteTextCreator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic protocol receipts only; no network, native session, account or mutations. */
@RunWith(AndroidJUnit4::class)
class CloudFavoritesModelTest {
    private val account = "wxid_favorites_test"
    private class Journal : FavoriteCreateJournal {
        var stored: String? = null
        override fun read() = stored?.let(::JSONObject)
        override fun write(value: JSONObject) { stored = value.toString() }
    }
    private fun receipt(outcome: String, id: Long? = null) = JSONObject()
        .put("kind", "cloud_favorite_write").put("account", account)
        .put("cloudFavoriteWrite", JSONObject().put("outcome", outcome).put("id", id ?: JSONObject.NULL))

    private fun row(id: Long = 1, sequence: Long = 1, deleted: Boolean = false) = JSONObject()
        .put("id", id).put("sequence", sequence).put("type", 1).put("updated", 1)
        .put("deleted", deleted).put("title", if (deleted) "" else "标题")
        .put("preview", if (deleted) "" else "正文")

    private fun page(key: String, more: Boolean = true, vararg rows: JSONObject) = JSONObject()
        .put("kind", "cloud_favorites_page").put("account", account)
        .put("cloudFavoritesPage", JSONObject().put("key", key).put("more", more)
            .put("changes", JSONArray(rows.toList())))

    private fun detail(id: Long = 1, deleted: Boolean = false) = JSONObject()
        .put("kind", "cloud_favorite_detail").put("account", account)
        .put("cloudFavoriteDetail", JSONObject().put("id", id).put("sequence", 1)
            .put("deleted", deleted).put("title", if (deleted) "" else "标题")
            .put("body", if (deleted) "" else "详情").put("tags", JSONObject.NULL)
            .put("editableText", false).put("editableLink", false)
            .put("rich", JSONObject().put("link", JSONObject.NULL)))

    private fun rejected(block: () -> Unit) {
        try { block() } catch (_: IllegalArgumentException) { return }
        catch (_: IllegalStateException) { return }
        fail("Invalid protocol receipt must be rejected")
    }

    @Test fun idsUseLongStorageButFollowRustU32Contract() {
        assertEquals(4_294_967_295L, CloudFavorite(row(4_294_967_295L)).id)
        assertEquals(2_147_483_648L, CloudFavorite(row(2_147_483_648L)).id)
        listOf(0L, -1L, 4_294_967_296L, Long.MAX_VALUE).forEach { id ->
            rejected { CloudFavorite(row(id)) }
        }
        rejected { CloudFavorite(row().put("id", "1")) }
        rejected { CloudFavorite(row().put("id", 1.5)) }
        rejected { CloudFavorite(row().put("sequence", -1)) }
    }

    @Test fun cursorMustBeCanonicalBoundedBase64() {
        assertTrue(validFavoriteCursor(""))
        assertTrue(validFavoriteCursor("YQ=="))
        listOf("YQ", "YQ==\n", "!!!!", "A".repeat(10_928)).forEach {
            assertFalse(it, validFavoriteCursor(it))
        }
    }

    @Test fun repeatedAndCyclicCursorsStopContinuation() {
        val inventory = CloudFavoritesInventory()
        inventory.accept(CloudFavoritesPage.parse(page("YQ=="), account), "")
        assertFalse(inventory.blocked)
        inventory.accept(CloudFavoritesPage.parse(page("Yg=="), account), "YQ==")
        inventory.accept(CloudFavoritesPage.parse(page("YQ=="), account), "Yg==")
        assertTrue(inventory.blocked)
        rejected { inventory.accept(CloudFavoritesPage.parse(page("Yw=="), account), "YQ==") }
        inventory.accept(CloudFavoritesPage.parse(page("", false), account), "", reset = true)
        assertFalse(inventory.more)
        assertFalse(inventory.blocked)
        assertEquals(1, inventory.pages.size)
    }

    @Test fun emptyAndUnchangedContinuationAreBlockedAndPageLimitApplies() {
        for (next in listOf("", "YQ==")) {
            val inventory = CloudFavoritesInventory()
            inventory.accept(CloudFavoritesPage.parse(page("YQ=="), account), "")
            inventory.accept(CloudFavoritesPage.parse(page(next), account), "YQ==")
            assertTrue(inventory.blocked)
        }
        val limited = CloudFavoritesInventory(pageLimit = 1)
        limited.accept(CloudFavoritesPage.parse(page("YQ=="), account), "")
        assertTrue(limited.blocked)
    }

    @Test fun tombstonesRejectOlderAndEqualVersionResurrection() {
        val inventory = CloudFavoritesInventory()
        inventory.accept(CloudFavoritesPage.parse(page("YQ==", true, row(sequence = 5)), account), "")
        inventory.accept(CloudFavoritesPage.parse(page("Yg==", true, row(sequence = 6, deleted = true)), account), "YQ==")
        inventory.accept(CloudFavoritesPage.parse(page("", false, row(sequence = 5), row(sequence = 6)), account), "Yg==")
        assertTrue(inventory.rows.getValue(1).deleted)
        assertFalse(inventory.rows.getValue(1).matches("", null, ""))
        rejected { CloudFavorite(row(deleted = true).put("title", "unexpected")) }
    }

    @Test fun pageAndDetailValidateAccountKindAndIdAndRetainUnknownFields() {
        rejected { CloudFavoritesPage.parse(page("", false).put("account", "other"), account) }
        rejected { CloudFavoritesPage.parse(page("", false).put("kind", "error"), account) }
        rejected { CloudFavoriteDetail.parse(detail().put("account", "other"), account, 1) }
        rejected { CloudFavoriteDetail.parse(detail(2), account, 1) }
        val receipt = detail(4_294_967_295L).put("future", JSONObject().put("opaque", "kept"))
        val parsed = CloudFavoriteDetail.parse(receipt, account, 4_294_967_295L)
        assertEquals("kept", parsed.reply.getJSONObject("future").getString("opaque"))
        assertEquals("详情", parsed.body)
        assertTrue(CloudFavoriteDetail.parse(detail(deleted = true), account, 1).deleted)
        val invalidDeleted = detail(deleted = true)
        invalidDeleted.getJSONObject("cloudFavoriteDetail").put("body", "unexpected")
        rejected { CloudFavoriteDetail.parse(invalidDeleted, account, 1) }
    }

    @Test fun errorDoesNotAdvancePageAndRetryUsesSameCursor() = runBlocking {
        val state = FavoritesReadState(account)
        val cursors = mutableListOf<String>()
        state.loadPage(this, { request -> cursors += request.getString("cursor"); page("YQ==") })
        yield()
        state.loadPage(this, { request -> cursors += request.getString("cursor"); JSONObject().put("kind", "error").put("error", "cancelled") })
        yield()
        assertEquals(1, state.pages.size)
        assertTrue(state.error.orEmpty().contains("cancelled"))
        state.loadPage(this, { request -> cursors += request.getString("cursor"); page("", false) })
        yield()
        assertEquals(listOf("", "YQ==", "YQ=="), cursors)
        assertEquals(2, state.pages.size)
    }

    @Test fun cancellationDropsLatePageEvenIfCallerDoesNotCancelTransport() = runBlocking {
        val state = FavoritesReadState(account)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        state.loadPage(this, {
            withContext(NonCancellable) { started.complete(Unit); release.await(); page("", false, row()) }
        })
        started.await()
        state.cancel()
        assertFalse(state.busy)
        release.complete(Unit)
        yield()
        assertTrue(state.rows.isEmpty())
        assertTrue(state.pages.isEmpty())
    }

    @Test fun backgroundStateDoesNotStartReadsAndDetailCanRetryAfterForeground() = runBlocking {
        val state = FavoritesReadState(account)
        var calls = 0
        state.setForeground(false)
        state.loadPage(this, { calls++; page("", false) })
        state.loadDetail(this, { calls++; detail() }, 1)
        yield()
        assertEquals(0, calls)
        assertNull(state.selectedId)
        state.setForeground(true)
        state.loadDetail(this, { calls++; detail() }, 1)
        yield()
        assertEquals(1, calls)
        assertEquals("详情", state.detail?.body)
        state.closeDetail()
        assertNull(state.detail)
        assertNull(state.selectedId)
    }

    @Test fun createPersistsBeforeSendingExactSaveTextShapeAndConfirmsId() = runBlocking {
        val journal = Journal()
        val creator = FavoriteTextCreator(account, journal)
        creator.setForeground(true)
        var refreshed = false
        creator.submit(this, "hello", true, true, { request ->
            assertEquals("submitting", journal.read()?.getString("phase"))
            assertEquals(setOf("action", "account", "command"), request.keys().asSequence().toSet())
            assertEquals("cloud_favorite_write", request.getString("action"))
            assertEquals(account, request.getString("account"))
            val command = request.getJSONObject("command")
            assertEquals(setOf("kind", "operation", "text"), command.keys().asSequence().toSet())
            assertEquals("save_text", command.getString("kind"))
            assertEquals("hello", command.getString("text"))
            assertTrue(command.getString("operation").matches(Regex("[0-9a-f]{32}")))
            receipt("accepted", 4_294_967_295L).put("rawPacket", "must-not-retain")
        }, { refreshed = true })
        yield()
        assertEquals("accepted", creator.phase)
        assertTrue(refreshed)
        assertFalse(journal.stored.orEmpty().contains("rawPacket"))
        assertEquals(4_294_967_295L, journal.read()?.getJSONObject("receipt")?.getLong("id"))
        var repeated = false
        creator.submit(this, "hello", true, true, { repeated = true; receipt("accepted", 1) }, {})
        yield()
        assertFalse(repeated)
    }

    @Test fun duplicateClickDoesNotResendAndUncertainRestartStaysBlocked() = runBlocking {
        val journal = Journal()
        val creator = FavoriteTextCreator(account, journal)
        creator.setForeground(true)
        var calls = 0
        val release = CompletableDeferred<Unit>()
        creator.submit(this, "hello", true, true, {
            calls++; withContext(NonCancellable) { release.await(); receipt("accepted", 1) }
        }, {})
        yield()
        val operation = creator.entry?.getString("operation")
        creator.submit(this, "hello", true, true, { calls++; receipt("accepted", 1) }, {})
        assertEquals(1, calls)
        creator.setForeground(false)
        assertEquals("needs_review", creator.phase)
        release.complete(Unit)
        yield()
        assertEquals(operation, creator.entry?.getString("operation"))
        val recovered = FavoriteTextCreator(account, journal)
        recovered.setForeground(true)
        recovered.submit(this, "hello", true, true, { calls++; receipt("accepted", 1) }, {})
        yield()
        assertEquals(1, calls)
        assertEquals("needs_review", recovered.phase)
    }

    @Test fun submittingProcessRecoveryAndUnknownRepliesRequireReview() = runBlocking {
        for (response in listOf(JSONObject().put("kind", "error").put("error", "invalid_state"),
            receipt("unknown"), receipt("accepted"), receipt("accepted", 1).put("account", "other"))) {
            val journal = Journal()
            val creator = FavoriteTextCreator(account, journal)
            creator.setForeground(true)
            creator.submit(this, "hello", true, true, { response }, {})
            yield()
            assertEquals("needs_review", creator.phase)
            journal.write(requireNotNull(creator.entry).put("phase", "submitting"))
            assertEquals("needs_review", FavoriteTextCreator(account, journal).phase)
        }
    }

    @Test fun onlyKnownNotSubmittedCanBeRetriedWithFreshOperation() = runBlocking {
        val creator = FavoriteTextCreator(account, Journal())
        creator.setForeground(true)
        var calls = 0
        creator.submit(this, "hello", true, true, { calls++; receipt("not_submitted") }, {})
        yield()
        val previous = creator.entry?.getString("operation")
        assertEquals("not_submitted", creator.phase)
        creator.submit(this, "hello", true, true, { calls++; receipt("rejected") }, {})
        yield()
        assertNotEquals(previous, creator.entry?.getString("operation"))
        assertEquals("rejected", creator.phase)
        assertEquals(2, calls)
    }

    @Test fun offlineBackgroundUnreadyAndInvalidTextDoNotSubmit() = runBlocking {
        val creator = FavoriteTextCreator(account, Journal())
        var calls = 0
        val call: suspend (JSONObject) -> JSONObject = { calls++; receipt("accepted", 1) }
        creator.submit(this, "hello", true, true, call, {})
        creator.setForeground(true)
        creator.submit(this, "hello", false, true, call, {})
        creator.submit(this, "hello", true, false, call, {})
        creator.submit(this, " ", true, true, call, {})
        creator.submit(this, "a".repeat(8193), true, true, call, {})
        yield()
        assertEquals(0, calls)
        assertNull(creator.entry)
    }

    @Test fun journalFailurePreventsCloudCall() = runBlocking {
        val creator = FavoriteTextCreator(account, object : FavoriteCreateJournal {
            override fun read(): JSONObject? = null
            override fun write(value: JSONObject) { error("storage full") }
        })
        creator.setForeground(true)
        var called = false
        creator.submit(this, "hello", true, true, { called = true; receipt("accepted", 1) }, {})
        yield()
        assertFalse(called)
        assertFalse(creator.canCreate)
    }
}
