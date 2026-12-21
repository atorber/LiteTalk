package dev.agentwechat.litetalk.calls.video

import kotlin.math.max
import kotlin.math.min

/** 应用内视频的三种布局。`DOCKED` 是默认（贴在对白/通话页顶部的视频区）。 */
internal enum class VideoCallMode { DOCKED, FLOATING, FULLSCREEN }

internal enum class FloatingSide { LEADING, TRAILING }

/** 归一化的悬浮窗锚点：贴左/右边，纵向 0..1。换屏幕方向或键盘弹起时锚点保持不变。 */
internal data class FloatingAnchor(
    val side: FloatingSide = FloatingSide.TRAILING,
    val vertical: Float = 1f,
) {
    /** iOS 的 init 会把 vertical 夹到 0..1；非有限值回落到 1。 */
    val normalized: FloatingAnchor
        get() {
            val v = if (vertical.isFinite()) vertical.coerceIn(0f, 1f) else 1f
            return if (v == vertical) this else copy(vertical = v)
        }

    companion object {
        val Initial = FloatingAnchor()
    }
}

/**
 * 只跟随「当前那一路视频通话」的布局状态，不拥有任何媒体资源，也不能起停通话。
 * 语义逐条对齐 iOS `VideoCallPresentation`：换一通电话就回到 docked + 初始锚点；
 * 所有带 capturedID 的写入都要求 capturedID == currentID，避免旧界面的延迟回调改到新通话。
 */
internal data class VideoCallPresentation(
    val callID: String? = null,
    val mode: VideoCallMode = VideoCallMode.DOCKED,
    val floatingAnchor: FloatingAnchor = FloatingAnchor.Initial,
) {
    fun observe(currentID: String?): VideoCallPresentation {
        if (callID == currentID) return this
        return if (currentID == null) VideoCallPresentation() else VideoCallPresentation(callID = currentID)
    }

    fun layout(currentID: String?): VideoCallMode =
        if (currentID != null && callID == currentID) mode else VideoCallMode.DOCKED

    fun select(newMode: VideoCallMode, capturedID: String?, currentID: String?): VideoCallPresentation {
        if (capturedID == null || capturedID != currentID) return this
        return observe(currentID).copy(mode = newMode)
    }

    fun anchor(currentID: String?): FloatingAnchor =
        if (currentID != null && callID == currentID) floatingAnchor else FloatingAnchor.Initial

    /** 只有真的处于 FLOATING 时才记拖动结果；否则返回原状态。 */
    fun move(anchor: FloatingAnchor, capturedID: String?, currentID: String?): VideoCallPresentation {
        if (capturedID == null || capturedID != currentID || callID != capturedID) return this
        if (mode != VideoCallMode.FLOATING) return this
        return copy(floatingAnchor = anchor.normalized)
    }
}

internal data class FloatingPoint(val x: Float, val y: Float)

/**
 * 悬浮小窗的几何（单位与视图一致，一般就是 px）。算法逐项照搬 iOS `FloatingCallLayout`：
 * 四周留 12 / 上下留 10，再给顶部呼叫条与底部 tab 留出位置；被键盘或横屏压缩时按比例收缩，
 * 最后用中心点夹在可移动区域里。
 */
internal data class FloatingCallLayout(
    val viewportWidth: Float,
    val viewportHeight: Float,
) {
    private val safeWidth: Float = if (viewportWidth.isFinite()) max(0f, viewportWidth) else 0f
    private val safeHeight: Float = if (viewportHeight.isFinite()) max(0f, viewportHeight) else 0f
    private val horizontal: Float = min(12f, safeWidth / 2f)
    private val vertical: Float = min(10f, safeHeight / 2f)

    /** 可移动区域（中心点的取值范围由此推出）。 */
    val regionLeft: Float = horizontal
    val regionTop: Float
    val regionWidth: Float = max(0f, safeWidth - 2f * horizontal)
    val regionHeight: Float
    val showsVideo: Boolean
    val cardWidth: Float
    val cardHeight: Float
    private val left: Float
    private val right: Float
    private val top: Float
    private val bottom: Float

    init {
        val spareHeight = max(0f, safeHeight - 182f - 2f * vertical)
        val topInset = vertical + min(64f, spareHeight * 0.55f)
        val bottomInset = vertical + min(52f, spareHeight * 0.45f)
        regionTop = topInset
        regionHeight = max(0f, safeHeight - topInset - bottomInset)
        showsVideo = regionHeight >= 182f && regionWidth >= 140f
        cardWidth = min(176f, regionWidth)
        cardHeight = min(if (showsVideo) 182f else 44f, regionHeight)
        left = regionLeft + cardWidth / 2f
        right = regionLeft + regionWidth - cardWidth / 2f
        top = regionTop + cardHeight / 2f
        bottom = regionTop + regionHeight - cardHeight / 2f
    }

    /** 卡片是否足够大，值得显示（iOS 的门槛：宽 ≥ 132、高 ≥ 44）。 */
    val isUsable: Boolean get() = cardWidth >= 132f && cardHeight >= 44f

    fun center(anchor: FloatingAnchor, drag: FloatingPoint = FloatingPoint(0f, 0f)): FloatingPoint {
        val normalized = anchor.normalized
        val dx = if (drag.x.isFinite()) drag.x else 0f
        val dy = if (drag.y.isFinite()) drag.y else 0f
        val baseX = if (normalized.side == FloatingSide.LEADING) left else right
        val baseY = top + (bottom - top) * normalized.vertical
        return FloatingPoint(
            x = min(right, max(left, baseX + dx)),
            y = min(bottom, max(top, baseY + dy)),
        )
    }

    fun snapped(position: FloatingPoint, from: FloatingAnchor): FloatingAnchor {
        val side = if (right > left && position.x.isFinite()) {
            if (position.x < (left + right) / 2f) FloatingSide.LEADING else FloatingSide.TRAILING
        } else {
            from.side
        }
        val vertical = if (bottom > top && position.y.isFinite()) {
            (position.y - top) / (bottom - top)
        } else {
            from.vertical
        }
        return FloatingAnchor(side, vertical).normalized
    }
}
