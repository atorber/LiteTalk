package dev.agentwechat.litetalk.topstory

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * 统一包一层调用：把宿主 [call] 抛出的异常（未连接、连接切换、传输错误…）
 * 转成 [TopStoryOutcome.Failure]，协程取消仍然原样上抛。
 */
internal suspend fun <T> topStoryCall(
    call: suspend (JSONObject) -> JSONObject,
    request: JSONObject,
    parse: (JSONObject) -> TopStoryOutcome<T>,
): TopStoryOutcome<T> = try {
    parse(call(request))
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    TopStoryOutcome.Failure(
        TopStoryFailure(TopStoryErrorCodes.CALL_FAILED, error.message?.takeIf { it.isNotBlank() }),
    )
}
