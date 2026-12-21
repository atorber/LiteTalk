package dev.agentwechat.litetalk.official

/** 朗读请求的状态（不含播放）。 */
enum class OfficialListenPhase { IDLE, REQUESTING, READY, FALLBACK_TTS, FAILED }

/** 朗读状态。 */
data class OfficialListenState(
    val phase: OfficialListenPhase = OfficialListenPhase.IDLE,
    val audioUrl: String? = null,
    val title: String? = null,
    val failure: OfficialFailure? = null,
)

/** 朗读状态机（纯函数）。 */
object OfficialListenReducer {
    fun start(): OfficialListenState = OfficialListenState(phase = OfficialListenPhase.REQUESTING)

    /**
     * 请求结束：拿到可播放音频地址时为 [OfficialListenPhase.READY]；
     * 回执要求回退到系统朗读时为 [OfficialListenPhase.FALLBACK_TTS]；其余为失败。
     */
    fun finish(outcome: OfficialOutcome<OfficialListenArticle>): OfficialListenState = when (outcome) {
        is OfficialOutcome.Success -> {
            val payload = outcome.value
            when {
                payload.playable -> OfficialListenState(
                    phase = OfficialListenPhase.READY,
                    audioUrl = OfficialLinks.openableUrl(payload.audioUrl),
                    title = payload.title,
                )
                payload.fallbackTts -> OfficialListenState(phase = OfficialListenPhase.FALLBACK_TTS)
                else -> OfficialListenState(
                    phase = OfficialListenPhase.FAILED,
                    failure = OfficialFailure(OfficialOutcome.CODE_LISTEN_UNAVAILABLE),
                )
            }
        }
        is OfficialOutcome.Failure -> OfficialListenState(phase = OfficialListenPhase.FAILED, failure = outcome.failure)
    }
}
