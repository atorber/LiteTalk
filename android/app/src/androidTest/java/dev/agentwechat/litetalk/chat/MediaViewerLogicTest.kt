package dev.agentwechat.litetalk.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

/** 查看器纯逻辑：页列表/边界、滑动阈值、系统动画开关。 */
class MediaViewerLogicTest {
    private fun row(id: String, payload: String = """{"attachedImage":{"variants":["standard"],"protectedPacket":"p"}}""") =
        ChatRow(id = id, body = "", outgoing = false, timestamp = 0L, payload = payload)

    @Test
    fun emptySiblingsDegradesToSingleCurrentRow() {
        val current = row("m1")
        val items = MediaViewerItems.collect(emptyList(), current)
        assertEquals(1, items.size)
        assertEquals("m1", items[0].id)
        assertEquals(MediaViewerKind.IMAGE, items[0].kind)
        assertEquals(0, MediaViewerItems.indexOf(items, "m1"))
    }

    @Test
    fun collectKeepsOrderDropsDuplicatesAndNonMedia() {
        val rows = listOf(
            row("a"),
            row("b", """{"attachedVoice":{"durationMS":1000,"protectedPacket":"p"}}"""),
            row("a"),
            row("t", """{"text":"hello"}"""),
            row("r", """{"recalled":true,"attachedImage":{}}"""),
            row("c"),
        )
        val items = MediaViewerItems.collect(rows, rows.getOrNull(4) ?: rows[0])
        assertEquals(listOf("a", "b", "c"), items.map { it.id })
        assertEquals(listOf(MediaViewerKind.IMAGE, MediaViewerKind.VOICE, MediaViewerKind.IMAGE), items.map { it.kind })
    }

    @Test
    fun currentAlwaysPresentEvenIfNotInSiblings() {
        val current = row("late")
        val items = MediaViewerItems.collect(listOf(row("a"), row("b")), current)
        assertEquals(listOf("a", "b", "late"), items.map { it.id })
    }

    @Test
    fun neighbourStopsAtBoundaries() {
        val items = MediaViewerItems.collect(listOf(row("a"), row("b"), row("c")), row("b"))
        assertEquals(0, MediaViewerItems.neighbour(items, 1, -1))
        assertEquals(2, MediaViewerItems.neighbour(items, 1, 1))
        assertNull(MediaViewerItems.neighbour(items, 0, -1))
        assertNull(MediaViewerItems.neighbour(items, 2, 1))
        assertNull(MediaViewerItems.neighbour(items, 0, 0))
        assertNull(MediaViewerItems.neighbour(emptyList(), 0, 1))
    }

    @Test
    fun clampIndexCoversEmptyAndOutOfRange() {
        val items = MediaViewerItems.collect(listOf(row("a"), row("b")), row("a"))
        assertEquals(0, MediaViewerItems.clampIndex(emptyList(), 50))
        assertEquals(0, MediaViewerItems.clampIndex(items, -3))
        assertEquals(1, MediaViewerItems.clampIndex(items, 9))
        assertEquals(1, MediaViewerItems.clampIndex(items, 1))
    }

    private fun videoRow(
        id: String,
        packet: String? = "p",
        copies: String = """[{"kind":"standard","byteCount":2048}]""",
        seconds: String = "5",
    ) = ChatRow(
        id = id,
        body = "",
        outgoing = false,
        timestamp = 0L,
        payload = """{"attachedVideo":{"seconds":$seconds,"copies":$copies,""" +
            """"protectedPacket":${if (packet == null) "null" else "\"$packet\""}}}""",
    )

    @Test
    fun videoRowsEnterCollectWithVideoKind() {
        val current = videoRow("v1")
        assertEquals(MediaViewerKind.VIDEO, MediaViewerItems.itemOf(current)?.kind)
        val items = MediaViewerItems.collect(listOf(row("a"), current, videoRow("v2")), current)
        assertEquals(listOf("a", "v1", "v2"), items.map { it.id })
        assertEquals(
            listOf(MediaViewerKind.IMAGE, MediaViewerKind.VIDEO, MediaViewerKind.VIDEO),
            items.map { it.kind },
        )
        assertEquals(1, MediaViewerItems.indexOf(items, "v1"))
        // 与 Rust `videos::project` 的 playable 判定同源：packet + 非空 copies。
        assertTrue(MediaViewerItems.playableVideo(JSONObject(current.payload).getJSONObject("attachedVideo")))
    }

    @Test
    fun videoRowsNeedPlayableCopyAndProtectedPacket() {
        assertNull(MediaViewerItems.itemOf(videoRow("v", copies = "[]")))
        assertNull(MediaViewerItems.itemOf(videoRow("v", packet = null)))
        assertNull(MediaViewerItems.itemOf(videoRow("v", copies = """[{"kind":"standard","byteCount":0}]""")))
        assertNull(MediaViewerItems.itemOf(videoRow("v", copies = """[{"kind":"standard"}]""")))
        assertNull(MediaViewerItems.itemOf(ChatRow(id = "t", body = "", outgoing = false, timestamp = 0L)))
        assertEquals(MediaViewerKind.VIDEO, MediaViewerItems.itemOf(videoRow("v"))?.kind)
    }

    @Test
    fun recalledVideoIsSkippedLikeOtherMedia() {
        val recalled = ChatRow(
            id = "r",
            body = "",
            outgoing = false,
            timestamp = 0L,
            payload = """{"recalled":true,"attachedVideo":{"copies":[{"kind":"standard","byteCount":1}],""" +
                """"protectedPacket":"p"}}""",
        )
        assertNull(MediaViewerItems.itemOf(recalled))
        val items = MediaViewerItems.collect(listOf(row("a"), recalled, videoRow("v")), videoRow("v"))
        assertEquals(listOf("a", "v"), items.map { it.id })
    }

    @Test
    fun mixedKindsKeepExistingBoundaryBehaviour() {
        val items = MediaViewerItems.collect(
            listOf(row("a"), videoRow("v"), row("b", """{"attachedVoice":{"durationMS":1000,"protectedPacket":"p"}}""")),
            videoRow("v"),
        )
        assertEquals(
            listOf(MediaViewerKind.IMAGE, MediaViewerKind.VIDEO, MediaViewerKind.VOICE),
            items.map { it.kind },
        )
        assertEquals(0, MediaViewerItems.neighbour(items, 1, -1))
        assertEquals(2, MediaViewerItems.neighbour(items, 1, 1))
        assertNull(MediaViewerItems.neighbour(items, 2, 1))
        assertEquals(2, MediaViewerItems.clampIndex(items, 99))
        assertEquals(0, MediaViewerItems.clampIndex(items, -1))
        // 既有图片/语音识别保持不变。
        assertEquals(MediaViewerKind.IMAGE, MediaViewerItems.itemOf(row("a"))?.kind)
    }

    private fun gesture(
        startX: Float = 100f,
        endX: Float = 40f,
        startY: Float = 100f,
        endY: Float = 100f,
        elapsed: Long = 300L,
        startScale: Float = 1f,
        endScale: Float = 1f,
        pointer: MediaViewerPointer = MediaViewerPointer.TOUCH,
        cancelled: Boolean = false,
    ) = MediaViewerGesture(pointer, startX, startY, endX, endY, elapsed, startScale, endScale, cancelled)

    @Test
    fun touchSwipeLeftIsNextAndRightIsPrevious() {
        assertEquals(1, MediaViewerSwipe.direction(gesture(endX = 40f)))
        assertEquals(-1, MediaViewerSwipe.direction(gesture(startX = 40f, endX = 100f)))
    }

    @Test
    fun swipeRequiresTouchAndUnscaledWithin800Millis() {
        assertNull(MediaViewerSwipe.direction(gesture(pointer = MediaViewerPointer.OTHER)))
        assertNull(MediaViewerSwipe.direction(gesture(startScale = 1.002f)))
        assertNull(MediaViewerSwipe.direction(gesture(endScale = 1.002f)))
        // 阈值是闭区间：scale 恰为 1.001 仍按未缩放处理，可以翻页。
        assertEquals(1, MediaViewerSwipe.direction(gesture(startScale = 1.001f, endScale = 1.001f)))
        assertNull(MediaViewerSwipe.direction(gesture(elapsed = 801L)))
        assertEquals(1, MediaViewerSwipe.direction(gesture(elapsed = 800L)))
        assertNull(MediaViewerSwipe.direction(gesture(cancelled = true)))
    }

    @Test
    fun swipeRequires48PixelsAndOnePointFiveToVerticalRatio() {
        assertNull(MediaViewerSwipe.direction(gesture(startX = 100f, endX = 52.1f)))
        assertEquals(1, MediaViewerSwipe.direction(gesture(startX = 100f, endX = 52f)))
        // |dx| = 60, |dy| = 40 → 60 >= 60：恰好等于 1.5× 仍按横向处理，翻页。
        assertEquals(1, MediaViewerSwipe.direction(gesture(startX = 100f, endX = 40f, startY = 100f, endY = 140f)))
        // |dx| = 60, |dy| = 41 → 60 < 61.5：纵向占优，不翻页。
        assertNull(MediaViewerSwipe.direction(gesture(startX = 100f, endX = 40f, startY = 100f, endY = 141f)))
    }

    @Test
    fun reducedMotionDisablesPageTransition() {
        assertEquals(0, MediaViewerMotion.pageTransitionMillis(0f))
        assertEquals(0, MediaViewerMotion.pageTransitionMillis(-1f))
        assertEquals(MediaViewerMotion.PAGE_TRANSITION_MILLIS, MediaViewerMotion.pageTransitionMillis(1f))
        assertEquals(220, MediaViewerMotion.PAGE_TRANSITION_MILLIS)
    }

    @Test
    fun swipeThresholdsMatchReferenceConstants() {
        assertEquals(800L, MediaViewerSwipe.MAX_ELAPSED_MILLIS)
        assertEquals(48f, MediaViewerSwipe.MIN_DISTANCE, 0f)
        assertEquals(1.001f, MediaViewerSwipe.MAX_SCALE, 0f)
        assertEquals(1.5f, MediaViewerSwipe.VERTICAL_RATIO, 0f)
        assertTrue(MediaViewerSwipe.MAX_ZOOM == 4f)
    }
}
