package dev.agentwechat.litetalk.topstory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** topStoryCall 的异常收口与解析透传。 */
class TopStoryCallTest {
    private val request = JSONObject().put("action", "mobile_feature")

    @Test
    fun successPassesRequestAndReturnsParsedValue() = runBlocking {
        var seen: JSONObject? = null
        val outcome = topStoryCall(
            call = { req ->
                seen = req
                JSONObject().put("kind", "mobileFeature")
            },
            request = request,
            parse = { reply -> TopStoryOutcome.Success(reply.optString("kind")) },
        )
        assertEquals("mobile_feature", seen?.optString("action"))
        assertEquals(request, seen)
        assertTrue(outcome is TopStoryOutcome.Success)
        assertEquals("mobileFeature", (outcome as TopStoryOutcome.Success).value)
    }

    @Test
    fun thrownExceptionBecomesCallFailedFailure() = runBlocking {
        val outcome = topStoryCall(
            call = { throw IllegalStateException("未连接微信账号") },
            request = request,
            parse = { TopStoryOutcome.Success(it) },
        )
        val failure = (outcome as TopStoryOutcome.Failure).failure
        assertEquals(TopStoryErrorCodes.CALL_FAILED, failure.code)
        assertEquals("未连接微信账号", failure.message)
        assertEquals("未连接微信账号", failure.display)
    }

    @Test
    fun blankExceptionMessageFallsBackToErrorCode() = runBlocking {
        val outcome = topStoryCall(
            call = { throw IllegalStateException("   ") },
            request = request,
            parse = { TopStoryOutcome.Success(it) },
        )
        val failure = (outcome as TopStoryOutcome.Failure).failure
        assertEquals(TopStoryErrorCodes.CALL_FAILED, failure.code)
        assertNull(failure.message)
        assertEquals(TopStoryErrorCodes.CALL_FAILED, failure.display)
    }

    @Test
    fun parseFailureIsReturnedUnchanged() = runBlocking {
        val parseFailure = TopStoryOutcome.Failure(TopStoryFailure(TopStoryErrorCodes.UNEXPECTED_KIND, null))
        val outcome = topStoryCall(
            call = { JSONObject().put("kind", "somethingElse") },
            request = request,
            parse = { parseFailure },
        )
        assertEquals(parseFailure, outcome)
    }

    @Test
    fun cancellationIsRethrown() = runBlocking {
        var caught: CancellationException? = null
        try {
            topStoryCall<Int>(
                call = { throw CancellationException("stop") },
                request = request,
                parse = { TopStoryOutcome.Success(1) },
            )
        } catch (cancelled: CancellationException) {
            caught = cancelled
        }
        assertEquals("stop", caught?.message)
    }
}
