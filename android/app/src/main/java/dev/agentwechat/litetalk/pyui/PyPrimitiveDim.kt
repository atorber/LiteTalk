package dev.agentwechat.litetalk.pyui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * client-ui 原语的几何令牌。
 *
 * [PyDim] 的数值是按 iOS 端对齐定下来的，这一轮不改；client-ui 原语用到的几何
 * （对话框内边距、开关轨道、提示条、进度环……）集中放在这里，避免在组件里散落魔法数字。
 * 只加不改。
 */
internal object PyPrimitiveDim {
    /** 1dp 描边（对话框、卡片、提示条共用）。 */
    val hairline: Dp = 1.dp

    // —— 对话框 ——
    val dialogPadding: Dp = 24.dp
    val dialogCorner: Dp = 16.dp
    val dialogElevation: Dp = 16.dp
    val dialogHeaderGap: Dp = 18.dp
    val dialogActionsGap: Dp = 8.dp
    val dialogVerticalMargin: Dp = 32.dp

    /** client-ui `max-height: min(88dvh, 100dvh - 32px)` 里的 88%。 */
    const val dialogMaxHeightFraction: Float = 0.88f

    // —— 模态标题栏 ——
    val modalHeaderGap: Dp = 12.dp
    val modalHeaderActionsGap: Dp = 6.dp
    val modalHeaderSubtitleGap: Dp = 4.dp

    // —— 开关 ——
    val switchTrackWidth: Dp = 34.dp
    val switchTrackHeight: Dp = 20.dp
    val switchThumb: Dp = 14.dp
    val switchTrackPadding: Dp = 3.dp
    val switchGap: Dp = 8.dp

    // —— 进度环 ——
    val ringSize: Dp = 24.dp
    val ringStroke: Dp = 2.5.dp
    val ringCenterSize: Dp = 12.dp

    // —— 提示条 ——
    val noticePaddingHorizontal: Dp = 14.dp
    val noticePaddingVertical: Dp = 12.dp
    val noticeCorner: Dp = 10.dp
    val noticeGap: Dp = 10.dp
    val noticeRowGap: Dp = 2.dp
    val noticeIcon: Dp = 16.dp
    val noticeActionCorner: Dp = 7.dp
    val noticeActionPaddingHorizontal: Dp = 12.dp
    val noticeActionPaddingVertical: Dp = 7.dp
    val noticeActionNarrowGap: Dp = 8.dp

    /** client-ui `@container (max-width: 420px)`：窄容器里操作按钮换行到正文下方。 */
    val noticeNarrowWidth: Dp = 420.dp

    // —— 错误提示 ——
    val errorNoticePaddingHorizontal: Dp = 12.dp
    val errorNoticePaddingVertical: Dp = 10.dp
    val errorNoticeCorner: Dp = 8.dp
    val errorNoticeIcon: Dp = 15.dp
    val errorNoticeGap: Dp = 8.dp

    // —— 横向滚动条 ——
    /** client-ui `.ui-horizontal-scroller-content { gap: 2px }`。 */
    val scrollerGap: Dp = 2.dp
}
