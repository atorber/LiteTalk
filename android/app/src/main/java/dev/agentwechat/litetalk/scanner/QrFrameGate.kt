package dev.agentwechat.litetalk.scanner

/**
 * 取帧节流 + 同一内容去重（纯逻辑，不依赖 android.*）。
 *
 * - [shouldDecode]：距上次放行不足 [decodeIntervalMillis]（默认 200ms）的帧不解码；
 * - [accept]：同一内容在 [repeatWindowMillis]（默认 2 秒）内只放行一次。
 *
 * 时间由调用方传入（相机线程用 `SystemClock.elapsedRealtime()`），便于宿主单测。
 * 「继续扫描」时不要 [reset]：同一二维码在 2 秒内本来就不该重复回调。
 */
internal class QrFrameGate(
    private val decodeIntervalMillis: Long = DEFAULT_DECODE_INTERVAL_MILLIS,
    private val repeatWindowMillis: Long = DEFAULT_REPEAT_WINDOW_MILLIS,
) {
    private val lock = Any()
    private var lastDecodeAt = NEVER
    private var lastContent: String? = null
    private var lastAcceptedAt = NEVER

    /** 距上次放行不足 [decodeIntervalMillis] 时返回 false（本次帧不解码）。 */
    fun shouldDecode(now: Long): Boolean = synchronized(lock) {
        val elapsed = now - lastDecodeAt
        if (lastDecodeAt != NEVER && elapsed in 0 until decodeIntervalMillis) {
            false
        } else {
            lastDecodeAt = now
            true
        }
    }

    /** [content] 在 [repeatWindowMillis] 内已经回调过则返回 false。 */
    fun accept(content: String, now: Long): Boolean = synchronized(lock) {
        val previous = lastContent
        val elapsed = now - lastAcceptedAt
        if (previous != null && previous == content && lastAcceptedAt != NEVER && elapsed in 0 until repeatWindowMillis) {
            false
        } else {
            lastContent = content
            lastAcceptedAt = now
            true
        }
    }

    /** 清空节流与去重状态（只在重新创建扫码会话时使用）。 */
    fun reset(): Unit = synchronized(lock) {
        lastDecodeAt = NEVER
        lastContent = null
        lastAcceptedAt = NEVER
    }

    companion object {
        /** 两次解码之间的最小间隔（毫秒）。 */
        const val DEFAULT_DECODE_INTERVAL_MILLIS = 200L

        /** 同一内容两次回调之间的最小间隔（毫秒）。 */
        const val DEFAULT_REPEAT_WINDOW_MILLIS = 2_000L

        private const val NEVER = Long.MIN_VALUE
    }
}
