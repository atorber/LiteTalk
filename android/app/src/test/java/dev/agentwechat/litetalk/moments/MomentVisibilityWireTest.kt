package dev.agentwechat.litetalk.moments

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锁住发布可见性的 wire 值：Rust `moments::accepts_publish` 只接受
 * `friends | only_me | visible_to | hidden_from`，任何偏离都会让整条
 * 朋友圈发布在入站校验处被 `invalid_visibility` 拒绝。
 */
class MomentVisibilityWireTest {
    private val accepted = setOf("friends", "only_me", "visible_to", "hidden_from")

    @Test
    fun wireValuesAreInsideTheRustAcceptedSet() {
        for (visibility in MomentVisibility.entries) {
            assertTrue(
                "${visibility.name} 的 wire=${visibility.wire} 不在 Rust 接受的集合里",
                visibility.wire in accepted,
            )
        }
    }

    @Test
    fun labelsArePresentAndDistinct() {
        assertEquals(
            MomentVisibility.entries.size,
            MomentVisibility.entries.map { it.label }.distinct().size,
        )
        MomentVisibility.entries.forEach { assertTrue(it.label.isNotBlank()) }
    }
}
