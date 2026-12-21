package dev.agentwechat.litetalk.radar

import dev.agentwechat.litetalk.contacts.FriendRequestOutcome
import dev.agentwechat.litetalk.contacts.FriendRequests
import dev.agentwechat.litetalk.i18n.tr
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * 雷达加朋友的可变面板状态：附近成员、请求中标记、已发送集合、是否已经成功开始过雷达。
 * 全部是纯数据 + 纯转移函数，便于宿主单测。
 */
internal data class RadarFriendsState(
    val members: List<RadarMember> = emptyList(),
    val searching: Boolean = false,
    val errorMessage: String? = null,
    val statusNotice: String? = null,
    val requestedPeers: Set<String> = emptySet(),
    val didStartRadar: Boolean = false,
) {
    fun scanStarted(): RadarFriendsState = if (searching) this else copy(searching = true)

    /** 成功回执：过滤掉自己（大小写不敏感），记下已经开始雷达以便清理时发 op_code=2。 */
    fun scanSucceeded(reply: RadarSearchReply, account: String): RadarFriendsState {
        if (!reply.ok) {
            return scanFailed(reply.detail?.takeIf { it.isNotBlank() } ?: tr("雷达搜索未返回结果，请稍后重试。"))
        }
        return copy(
            members = reply.members.filter { !it.username.equals(account, ignoreCase = true) },
            searching = false,
            errorMessage = null,
            didStartRadar = true,
        )
    }

    fun scanFailed(message: String): RadarFriendsState =
        copy(searching = false, errorMessage = message)

    /** 取消当前请求（例如退出页面）时把 searching 复位；是否发送停止由 [stopDecision] 决定。 */
    fun scanAborted(): RadarFriendsState = copy(searching = false)

    /**
     * 停止/退出时决定要不要发 op_code=2：只有本次曾成功开始雷达（didStartRadar=true）才发，
     * 发送后清掉标记，重复调用不会重复发送。
     */
    fun stopDecision(): RadarStopDecision {
        val sendStop = didStartRadar
        return RadarStopDecision(
            state = copy(searching = false, didStartRadar = false),
            sendStop = sendStop,
        )
    }

    fun applyAddOutcome(outcome: RadarAddFriendOutcome): RadarFriendsState = when (outcome) {
        is RadarAddFriendOutcome.Requested -> copy(
            requestedPeers = requestedPeers + outcome.targetKey,
            statusNotice = outcome.notice,
        )
        is RadarAddFriendOutcome.Failed -> copy(statusNotice = outcome.notice)
    }
}

internal data class RadarStopDecision(
    val state: RadarFriendsState,
    val sendStop: Boolean,
)

internal sealed interface RadarAddFriendOutcome {
    data class Requested(val targetKey: String, val notice: String) : RadarAddFriendOutcome
    data class Failed(val notice: String) : RadarAddFriendOutcome
}

/** 雷达加朋友的纯业务逻辑；与 iOS RadarSearchFriendsSheet.sendFriendRequest 对齐。 */
internal object RadarFriendsFlow {
    /** Android 没有 ownNickname 注入，沿用 iOS 的默认问候。 */
    fun defaultGreeting(): String = tr("你好，我在雷达加朋友中看到你")

    /**
     * 依次用 username、encodeUsername 做 discover_friend，拿到 reference 后 send_friend_request。
     * 结果 added / accepted / needs_review 都视为已提交，并记下 targetKey 供行内显示「已发送」。
     * [newOperation] 默认 UUID，测试可注入固定值。
     */
    suspend fun addFriend(
        account: String,
        member: RadarMember,
        greeting: String,
        call: suspend (JSONObject) -> JSONObject,
        newOperation: () -> String = { FriendRequests.newOperation() },
    ): RadarAddFriendOutcome {
        FriendRequests.greetingProblem(greeting)?.let { return RadarAddFriendOutcome.Failed(it) }
        val queries = listOf(member.username, member.encodeUsername)
            .map { it.trim() }
            .filter { it.isNotEmpty() && FriendRequests.validQuery(it) }
            .distinct()
        var lastFailure: String? = null
        for (query in queries) {
            val discoveryReply = try {
                call(FriendRequests.discover(query))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastFailure = tr("未能通过账号搜索到该雷达用户（{0}）。", e.message ?: "network_error")
                continue
            }
            val discovery = FriendRequests.parseDiscovery(discoveryReply)
            if (discovery == null) {
                lastFailure = tr("未能通过账号搜索到该雷达用户（{0}）。", FriendRequests.errorText(discoveryReply).trimEnd('。'))
                continue
            }
            val candidate = discovery.candidates.firstOrNull { it.reference != null }
                ?: discovery.candidates.firstOrNull()
            if (candidate == null || candidate.reference.isNullOrBlank()) {
                lastFailure = tr("对方隐私设置暂不支持当前方式直接添加。")
                continue
            }
            val reply = try {
                call(
                    FriendRequests.sendFriendRequest(
                        account = account,
                        peer = candidate.peer,
                        reference = candidate.reference,
                        operation = newOperation(),
                        greeting = greeting,
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastFailure = tr("未能通过账号搜索到该雷达用户（{0}）。", e.message ?: "network_error")
                continue
            }
            val outcome = FriendRequests.parseOutcome(reply)
            if (outcome == null) {
                lastFailure = FriendRequests.errorText(reply)
                continue
            }
            when (outcome.outcome) {
                FriendRequestOutcome.ADDED,
                FriendRequestOutcome.ACCEPTED,
                FriendRequestOutcome.NEEDS_REVIEW -> return RadarAddFriendOutcome.Requested(
                    targetKey = member.targetKey,
                    notice = tr("{0}：{1}", member.displayName, outcome.outcome.title),
                )
                else -> lastFailure = outcome.outcome.title
            }
        }
        return RadarAddFriendOutcome.Failed(
            lastFailure ?: tr("雷达临时票据仅支持服务端直连验证或对方未开启搜索添加。")
        )
    }
}
