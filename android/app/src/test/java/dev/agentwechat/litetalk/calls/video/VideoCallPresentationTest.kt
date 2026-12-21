package dev.agentwechat.litetalk.calls.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoCallPresentationTest {
    @Test fun observeKeepsStateForSameCall() {
        val initial = VideoCallPresentation().observe("a")
        assertEquals("a", initial.callID)
        val selected = initial.select(VideoCallMode.FULLSCREEN, "a", "a")
        assertEquals(VideoCallMode.FULLSCREEN, selected.layout("a"))
        assertEquals(selected, selected.observe("a"))
    }

    @Test fun observeResetsWhenCallChangesOrEnds() {
        val selected = VideoCallPresentation().observe("a")
            .select(VideoCallMode.FLOATING, "a", "a")
            .move(FloatingAnchor(FloatingSide.LEADING, 0.25f), "a", "a")
        val next = selected.observe("b")
        assertEquals("b", next.callID)
        assertEquals(VideoCallMode.DOCKED, next.mode)
        assertEquals(FloatingAnchor.Initial, next.floatingAnchor)
        val ended = next.observe(null)
        assertEquals(null, ended.callID)
        assertEquals(VideoCallMode.DOCKED, ended.layout(null))
    }

    @Test fun selectRequiresCapturedAndCurrentIdMatch() {
        val state = VideoCallPresentation().observe("a")
        assertEquals(state, state.select(VideoCallMode.FULLSCREEN, "b", "a"))
        assertEquals(VideoCallMode.DOCKED, state.select(VideoCallMode.FULLSCREEN, null, "a").mode)
        assertEquals(VideoCallMode.FULLSCREEN, state.select(VideoCallMode.FULLSCREEN, "a", "a").mode)
    }

    @Test fun layoutAndAnchorIgnoreOtherCalls() {
        val state = VideoCallPresentation().observe("a")
            .select(VideoCallMode.FLOATING, "a", "a")
            .move(FloatingAnchor(FloatingSide.LEADING, 0.2f), "a", "a")
        assertEquals(VideoCallMode.DOCKED, state.layout("b"))
        assertEquals(VideoCallMode.DOCKED, state.layout(null))
        assertEquals(FloatingAnchor.Initial, state.anchor("b"))
        assertEquals(FloatingSide.LEADING, state.anchor("a").side)
    }

    @Test fun moveOnlyAppliesWhileFloatingForCurrentCall() {
        val docked = VideoCallPresentation().observe("a")
        val moved = docked.move(FloatingAnchor(FloatingSide.LEADING, 0.5f), "a", "a")
        assertEquals(docked, moved)
        val floating = docked.select(VideoCallMode.FLOATING, "a", "a")
        val anchor = FloatingAnchor(FloatingSide.LEADING, 0.5f)
        assertEquals(anchor, floating.move(anchor, "a", "a").floatingAnchor)
        assertEquals(floating, floating.move(anchor, "b", "a"))
        assertEquals(floating, floating.move(anchor, "a", "b"))
        val full = floating.select(VideoCallMode.FULLSCREEN, "a", "a")
        assertEquals(floating.floatingAnchor, full.move(anchor, "a", "a").floatingAnchor)
    }

    @Test fun anchorNormalizesVertical() {
        assertEquals(1f, FloatingAnchor(FloatingSide.TRAILING, 9f).normalized.vertical, 0f)
        assertEquals(0f, FloatingAnchor(FloatingSide.TRAILING, -1f).normalized.vertical, 0f)
        assertEquals(1f, FloatingAnchor(FloatingSide.TRAILING, Float.NaN).normalized.vertical, 0f)
        assertEquals(0.3f, FloatingAnchor(FloatingSide.TRAILING, 0.3f).normalized.vertical, 0f)
    }
}

class FloatingCallLayoutTest {
    @Test fun portraitGeometryMatchesIosFormula() {
        val layout = FloatingCallLayout(400f, 800f)
        assertTrue(layout.showsVideo)
        assertTrue(layout.isUsable)
        assertEquals(12f, layout.regionLeft, 0.001f)
        assertEquals(74f, layout.regionTop, 0.001f)
        assertEquals(376f, layout.regionWidth, 0.001f)
        assertEquals(664f, layout.regionHeight, 0.001f)
        assertEquals(176f, layout.cardWidth, 0.001f)
        assertEquals(182f, layout.cardHeight, 0.001f)
    }

    @Test fun centerIsClampedToRegion() {
        val layout = FloatingCallLayout(400f, 800f)
        assertEquals(FloatingPoint(300f, 647f), layout.center(FloatingAnchor.Initial))
        assertEquals(FloatingPoint(100f, 165f), layout.center(FloatingAnchor(FloatingSide.LEADING, 0f)))
        val dragged = layout.center(FloatingAnchor.Initial, FloatingPoint(9999f, 9999f))
        assertEquals(FloatingPoint(300f, 647f), dragged)
        val draggedBack = layout.center(FloatingAnchor.Initial, FloatingPoint(-9999f, -9999f))
        assertEquals(FloatingPoint(100f, 165f), draggedBack)
        val half = layout.center(FloatingAnchor(FloatingSide.LEADING, 0.5f))
        assertEquals(100f, half.x, 0.001f)
        assertEquals(406f, half.y, 0.001f)
    }

    @Test fun snappedPicksNearestEdgeAndNormalizedVertical() {
        val layout = FloatingCallLayout(400f, 800f)
        val left = layout.snapped(FloatingPoint(150f, 400f), FloatingAnchor.Initial)
        assertEquals(FloatingSide.LEADING, left.side)
        assertEquals((400f - 165f) / (647f - 165f), left.vertical, 0.001f)
        val right = layout.snapped(FloatingPoint(250f, 400f), FloatingAnchor(FloatingSide.LEADING, 0f))
        assertEquals(FloatingSide.TRAILING, right.side)
        val top = layout.snapped(FloatingPoint(250f, -100f), FloatingAnchor.Initial)
        assertEquals(0f, top.vertical, 0f)
        val bottom = layout.snapped(FloatingPoint(250f, 5000f), FloatingAnchor.Initial)
        assertEquals(1f, bottom.vertical, 0f)
    }

    @Test fun constrainedViewportFallsBackToCompactStrip() {
        val layout = FloatingCallLayout(320f, 200f)
        assertFalse(layout.showsVideo)
        assertEquals(44f, layout.cardHeight, 0.001f)
        assertEquals(176f, layout.cardWidth, 0.001f)
        assertTrue(layout.isUsable)
        val tiny = FloatingCallLayout(100f, 100f)
        assertFalse(tiny.isUsable)
    }

    @Test fun landscapeMiddleBandStillShowsVideo() {
        val layout = FloatingCallLayout(360f, 300f)
        assertEquals(182f, layout.regionHeight, 0.001f)
        assertTrue(layout.showsVideo)
        assertEquals(182f, layout.cardHeight, 0.001f)
        // bottom == top here: snapping keeps the previous vertical value.
        val anchor = layout.snapped(FloatingPoint(10f, 200f), FloatingAnchor(FloatingSide.TRAILING, 0.4f))
        assertEquals(FloatingSide.LEADING, anchor.side)
        assertEquals(0.4f, anchor.vertical, 0.001f)
    }

    @Test fun nonFiniteViewportDoesNotCrash() {
        val layout = FloatingCallLayout(Float.NaN, Float.POSITIVE_INFINITY)
        assertEquals(0f, layout.regionWidth, 0f)
        assertFalse(layout.isUsable)
        assertNotEquals(-1f, layout.center(FloatingAnchor.Initial).x)
    }
}
