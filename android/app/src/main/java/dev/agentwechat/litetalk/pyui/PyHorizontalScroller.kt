package dev.agentwechat.litetalk.pyui

import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** 点一次箭头滚动的比例（client-ui 没有固定值，这里取一屏的 80%）。 */
private const val PyScrollerPageFraction = 0.8f

/**
 * 横向溢出滚动条（client-ui `HorizontalScroller`）。
 *
 * - 用 [LazyRow] + [rememberLazyListState]，溢出判定走 `derivedStateOf { state.canScrollForward }`；
 * - 箭头只在「该方向还有内容」时渲染（client-ui 是 `visibility: hidden`）；
 * - 安卓恒为触屏，client-ui 在 `@media (pointer: coarse)` 下把箭头整条隐藏，所以 [showArrows]
 *   默认 false，只保留可滑动；需要键盘/鼠标场景时显式打开；
 * - client-ui 的左右边缘渐隐（`mask-image`）在 Compose 里没有零成本等价物，这里不做。
 */
@Composable
internal fun PyHorizontalScroller(
    scrollLeftLabel: String,
    scrollRightLabel: String,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    showArrows: Boolean = false,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.spacedBy(PyPrimitiveDim.scrollerGap),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    content: LazyListScope.() -> Unit,
) {
    val canScrollBackward by remember(state) { derivedStateOf { state.canScrollBackward } }
    val canScrollForward by remember(state) { derivedStateOf { state.canScrollForward } }
    val scope = rememberCoroutineScope()
    val animationsEnabled = rememberPyAnimationsEnabled()
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        if (showArrows && canScrollBackward) {
            PyIconButton(
                label = scrollLeftLabel,
                onClick = {
                    scope.launch {
                        val distance = state.layoutInfo.viewportSize.width * PyScrollerPageFraction
                        if (animationsEnabled) state.animateScrollBy(-distance) else state.scrollBy(-distance)
                    }
                },
                icon = PyIconRegistry.get("chevronLeft") ?: PyIconRegistry.fallback,
                size = PyIconButtonSize.Sm,
            )
        }
        LazyRow(
            state = state,
            modifier = Modifier.weight(1f),
            horizontalArrangement = horizontalArrangement,
            contentPadding = contentPadding,
            content = content,
        )
        if (showArrows && canScrollForward) {
            PyIconButton(
                label = scrollRightLabel,
                onClick = {
                    scope.launch {
                        val distance = state.layoutInfo.viewportSize.width * PyScrollerPageFraction
                        if (animationsEnabled) state.animateScrollBy(distance) else state.scrollBy(distance)
                    }
                },
                icon = PyIconRegistry.get("chevronRight") ?: PyIconRegistry.fallback,
                size = PyIconButtonSize.Sm,
            )
        }
    }
}

/** 单个内容的便捷包装：把 [content] 作为一个 LazyRow item 塞进 [PyHorizontalScroller]。 */
@Composable
internal fun PyHorizontalScrollerRow(
    scrollLeftLabel: String,
    scrollRightLabel: String,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    showArrows: Boolean = false,
    content: @Composable () -> Unit,
) {
    PyHorizontalScroller(
        scrollLeftLabel = scrollLeftLabel,
        scrollRightLabel = scrollRightLabel,
        modifier = modifier,
        state = state,
        showArrows = showArrows,
    ) {
        item { content() }
    }
}
