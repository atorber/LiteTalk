package dev.agentwechat.litetalk.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServicesModelsTest {
    private val cover = RedPacketCover(coverId = "c1", title = "红包", packetId = "p1")

    @Test
    fun redPacketCoversStateTransitions() {
        val initial = RedPacketCoversState()
        assertFalse(initial.isEmpty)
        val loading = initial.startLoading()
        assertTrue(loading.loading)
        assertFalse(loading.loaded)
        assertNull(loading.error)
        val failed = loading.fail("boom")
        assertFalse(failed.loading)
        assertTrue(failed.loaded)
        assertEquals("boom", failed.error)
        assertTrue(failed.isEmpty)

        val reloading = failed.startLoading()
        assertTrue(reloading.loading)
        assertNull(reloading.error)
        assertTrue(reloading.isEmpty)
        val loaded = reloading.finishLoading(listOf(cover))
        assertEquals(RedPacketCoversState(loading = false, loaded = true, covers = listOf(cover), error = null), loaded)
        assertFalse(loaded.isEmpty)
        val empty = loaded.finishLoading(emptyList())
        assertTrue(empty.isEmpty)
        assertNull(empty.error)
    }

    @Test
    fun redPacketStoryStateTransitions() {
        val initial = RedPacketStoryState()
        assertFalse(initial.loaded)
        val loading = initial.startLoading()
        assertTrue(loading.loading)
        assertNull(loading.story)
        val failed = loading.fail("bad")
        assertFalse(failed.loading)
        assertTrue(failed.loaded)
        assertEquals("bad", failed.error)
        val reload = failed.startLoading()
        assertTrue(reload.loading)
        assertNull(reload.error)
        val story = RedPacketStory(title = "故事", packetId = "p1", description = "d")
        val done = reload.finishLoading(story)
        assertEquals(story, done.story)
        assertTrue(done.loaded)
        assertFalse(done.loading)
        assertNull(done.error)
        val none = done.finishLoading(null)
        assertTrue(none.loaded)
        assertNull(none.story)
        assertNull(none.error)
    }

    @Test
    fun coverAndStoryDefaultsMatchIosOptionalShape() {
        val c = RedPacketCover(coverId = "id", title = "")
        assertNull(c.thumbUrl)
        assertNull(c.receiveUrl)
        assertEquals(0, c.remain)
        assertNull(c.packetId)
        assertNull(c.buttonText)
        val s = RedPacketStory(title = "t")
        assertNull(s.logoUrl)
        assertEquals("", s.description)
        assertEquals("", s.corpName)
        assertEquals("", s.packetId)
        assertNull(s.actionButtonText)
        assertNull(s.actionUrl)
        assertNull(s.sameReceiveLink)
        assertTrue(s.mediaUrls.isEmpty())
    }

    @Test
    fun invoiceTitleDefaultsAndResultVariants() {
        val item = InvoiceTitle(id = 1, title = "T")
        assertEquals("0", item.titleType)
        assertEquals("", item.taxNumber)
        assertEquals("", item.email)
        val ok: ServicesResult<List<Int>> = ServicesResult.Ok(listOf(1, 2))
        assertTrue(ok is ServicesResult.Ok)
        assertEquals(listOf(1, 2), (ok as ServicesResult.Ok).value)
        val error: ServicesResult<Int> = ServicesResult.Error("x")
        assertEquals("x", (error as ServicesResult.Error).message)
    }
}
