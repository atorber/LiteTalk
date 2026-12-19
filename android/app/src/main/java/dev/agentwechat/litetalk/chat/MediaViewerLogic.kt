package dev.agentwechat.litetalk.chat

import org.json.JSONObject

/**
 * 全屏媒体查看器的纯逻辑：页列表、翻页边界与滑动阈值判定。
 *
 * 这里**不依赖 Compose / Android**，只吃 [ChatRow] 与 payload JSON，
 * 便于在 androidTest 里做确定性推理（手势阈值、末页不出界、单张退化）。
 *
 * 阈值语义对齐网页端 `client-ui/src/media-swipe.ts`：只有触摸、未放大
 * （scale ≤ 1.001）、时间 < 800ms、水平位移 ≥ 48 且 ≥ 1.5 × 垂直位移才翻页，
 * 这样双指缩放 / 平移的残余手势不会被误判成翻页。
 */
internal enum class MediaViewerKind { IMAGE, VOICE, VIDEO }

/** 查看器里的一页：消息 id + 媒体种类 + 该行快照。 */
internal data class MediaViewerItem(
    val id: String,
    val kind: MediaViewerKind,
    val row: ChatRow,
)

internal object MediaViewerItems {
    /**
     * 把会话里的行投影成查看器页列表。
     *
     * - 只保留未撤回、且带 `attachedImage` / `attachedVoice` / 可播放 `attachedVideo`
     *   的行，保持传入顺序（调用方按消息时间正序传入，即左滑到更晚的消息）。
     * - 按 id 去重。
     * - [current] 无论是否在 [rows] 里都会出现在列表中，因此旧调用点（空列表）
     *   退化为单张，不会让查看器变成空页。
     */
    fun collect(rows: List<ChatRow>, current: ChatRow): List<MediaViewerItem> {
        val items = ArrayList<MediaViewerItem>(rows.size + 1)
        val seen = HashSet<String>(rows.size + 1)
        for (row in rows) {
            val item = itemOf(row) ?: continue
            if (!seen.add(item.id)) continue
            items += item
        }
        val currentItem = itemOf(current)
        if (currentItem != null && seen.add(currentItem.id)) items += currentItem
        return items
    }

    /** 只投影单行；不可预览的行返回 null。 */
    fun itemOf(row: ChatRow): MediaViewerItem? {
        val payload = runCatching { JSONObject(row.payload) }.getOrNull() ?: return null
        if (payload.optBoolean("recalled")) return null
        val video = payload.optJSONObject("attachedVideo")
        val kind = when {
            payload.optJSONObject("attachedImage") != null -> MediaViewerKind.IMAGE
            payload.optJSONObject("attachedVoice") != null -> MediaViewerKind.VOICE
            video != null && playableVideo(video) -> MediaViewerKind.VIDEO
            else -> return null
        }
        if (row.id.isEmpty()) return null
        return MediaViewerItem(row.id, kind, row)
    }

    /**
     * 视频是否可播放：与 Rust 投影 `videos::project` 的 `playable` 判定同源——
     * 有 `protectedPacket` 且 `copies` 非空、每份 copy 都带正整数字节数。
     * 缺 packet / 空 copies 的行（服务端尚未补全或只有封面）不可进入查看器。
     */
    fun playableVideo(attached: JSONObject): Boolean {
        if (attached.isNull("protectedPacket")) return false
        val copies = attached.optJSONArray("copies") ?: return false
        if (copies.length() < 1) return false
        for (index in 0 until copies.length()) {
            val copy = copies.optJSONObject(index) ?: return false
            val bytes = when (val value = copy.opt("byteCount")) {
                is Int -> value.toLong()
                is Long -> value
                else -> return false
            }
            if (bytes <= 0L) return false
        }
        return true
    }

    /** 找不到时返回 -1；调用方负责回退到 0。 */
    fun indexOf(items: List<MediaViewerItem>, id: String): Int = items.indexOfFirst { it.id == id }

    /**
     * 翻一页的目标下标；已在边界或方向非法时返回 null（不做循环翻页）。
     * [direction]：-1 上一页（右滑），+1 下一页（左滑）。
     */
    fun neighbour(items: List<MediaViewerItem>, index: Int, direction: Int): Int? {
        if (items.isEmpty() || index !in items.indices) return null
        if (direction != -1 && direction != 1) return null
        val target = index + direction
        return if (target in items.indices) target else null
    }

    /** 把任意下标收拢到合法范围；空列表返回 0。 */
    fun clampIndex(items: List<MediaViewerItem>, index: Int): Int =
        if (items.isEmpty()) 0 else index.coerceIn(0, items.lastIndex)
}

/** 指针类型：只有触摸才允许用滑动翻页（鼠标 / 触控笔不翻）。 */
internal enum class MediaViewerPointer { TOUCH, OTHER }

/**
 * 一次完整手势的摘要。坐标与位移单位由调用方决定（这里只比较相对量），
 * 时间单位毫秒，scale 为手势开始 / 结束时的缩放倍率。
 */
internal data class MediaViewerGesture(
    val pointer: MediaViewerPointer,
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float,
    val elapsedMillis: Long,
    val startScale: Float,
    val endScale: Float,
    val cancelled: Boolean = false,
)

internal object MediaViewerSwipe {
    /** 超过这个时长的拖动按慢速平移/浏览处理，不翻页。 */
    const val MAX_ELAPSED_MILLIS = 800L

    /** 水平位移下限（dp 的就近换算由调用方给出像素值）。 */
    const val MIN_DISTANCE = 48f

    /** 放大状态的上限：超过它说明用户在做缩放/平移，手势归图不归翻页。 */
    const val MAX_SCALE = 1.001f

    /** 水平位移至少是垂直位移的这个倍数，否则视为纵向滚动。 */
    const val VERTICAL_RATIO = 1.5f

    /** 缩放上限；与网页端 `maxScale = 4` 一致。 */
    const val MAX_ZOOM = 4f

    /**
     * 判定方向：-1 上一页，+1 下一页，null 不翻页。
     *
     * 与 `mediaSwipeDirection` 完全同源：`endX < startX`（向左划）得到 +1。
     */
    fun direction(gesture: MediaViewerGesture): Int? {
        if (gesture.pointer != MediaViewerPointer.TOUCH) return null
        if (gesture.cancelled) return null
        if (gesture.startScale > MAX_SCALE || gesture.endScale > MAX_SCALE) return null
        if (gesture.elapsedMillis > MAX_ELAPSED_MILLIS) return null
        val horizontal = gesture.endX - gesture.startX
        val vertical = gesture.endY - gesture.startY
        if (kotlin.math.abs(horizontal) < MIN_DISTANCE) return null
        if (kotlin.math.abs(horizontal) < kotlin.math.abs(vertical) * VERTICAL_RATIO) return null
        return if (horizontal < 0f) 1 else -1
    }
}

internal object MediaViewerMotion {
    /** 网页端翻页动画 220ms；系统动画关闭（animator scale = 0）时不做过渡。 */
    const val PAGE_TRANSITION_MILLIS = 220

    fun pageTransitionMillis(animatorScale: Float): Int =
        if (animatorScale <= 0f) 0 else PAGE_TRANSITION_MILLIS
}