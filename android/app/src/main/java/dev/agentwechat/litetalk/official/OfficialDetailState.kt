package dev.agentwechat.litetalk.official

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.agentwechat.litetalk.i18n.tr
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * 单个公众号资料页的状态与请求编排。
 *
 * 三件事：biz_profile_v2 首页 + 翻页合并、biz_follow 关注切换、biz_listen_article 朗读请求
 * （只到「拿到音频地址」为止，播放交给后续实现）。
 */
internal class OfficialDetailState(
    private val call: suspend (JSONObject) -> JSONObject,
    private val username: String,
    private val fallbackTitle: String,
) {
    /** 已加载的资料与文章（首页之前为 null）。 */
    var page by mutableStateOf<OfficialProfilePage?>(null)
        private set

    var busy by mutableStateOf(false)
        private set

    var loadingMore by mutableStateOf(false)
        private set

    var error by mutableStateOf<String?>(null)
        private set

    var tab by mutableStateOf(OfficialArticleTab.ALL)
        private set

    var follow by mutableStateOf(OfficialFollowState(subscribed = false))
        private set

    var listen by mutableStateOf(OfficialListenState())
        private set

    /** 标题：资料昵称优先，未加载完时用调用方给的标题。 */
    val title: String
        get() = OfficialProfileDisplay.title(page?.profile?.nickname, fallbackTitle)

    /** 资料页右上角归类：服务号 / 公众号。 */
    val isServiceAccount: Boolean get() = page?.profile?.isServiceAccount == true

    /** 地区（目前只有资料自带字段；通讯录省份 Android 侧未取）。 */
    val region: String? get() = page?.profile?.let { OfficialProfileDisplay.region(it.region, null, null) }

    /** 签名（过滤疑似 base64 的脏数据）。 */
    val signature: String? get() = page?.profile?.let { OfficialProfileDisplay.signature(it.signature) }

    /** 认证信息（同样过滤 base64）。 */
    val verifyInfo: String? get() = page?.profile?.let { OfficialProfileDisplay.signature(it.verifyInfo) }

    /** 当前页签下的文章（未分组，UI 自行按 [OfficialArticleGroup] 渲染）。 */
    val articles: List<OfficialArticle>
        get() = page?.let { OfficialProfilePager.visible(it.articles, tab) }.orEmpty()

    /** 当前页签下的文章分组。 */
    val groups: List<OfficialArticleGroup> get() = OfficialProfilePager.group(articles)

    /** 贴图页签没有内容时是否显示空态。 */
    val canLoadMore: Boolean get() = page?.canLoadMore == true && !busy && !loadingMore

    fun selectTab(next: OfficialArticleTab) {
        tab = next
    }

    fun dismissFollowMessages() {
        follow = OfficialFollowReducer.dismiss(follow)
    }

    /** 首页（或下拉刷新）：整页替换。 */
    suspend fun load() {
        if (busy) return
        busy = true
        error = null
        try {
            when (val outcome = profileOf(call(OfficialRequests.profile(username)))) {
                is OfficialOutcome.Failure -> error = officialFailureText(outcome.failure)
                is OfficialOutcome.Success -> applyFirst(outcome.value)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = tr("加载公众号资料失败，请稍后重试。")
        } finally {
            busy = false
        }
    }

    /** 下一页：游标来自上一次回执，没有游标就不请求。 */
    suspend fun loadMore() {
        val current = page ?: return
        if (!current.canLoadMore || busy || loadingMore) return
        val cursor = current.nextOffsetBase64 ?: return
        loadingMore = true
        error = null
        try {
            when (val outcome = profileOf(call(OfficialRequests.profile(username, offsetBase64 = cursor)))) {
                is OfficialOutcome.Failure -> error = officialFailureText(outcome.failure)
                is OfficialOutcome.Success -> page = OfficialProfilePager.append(current, outcome.value)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = tr("加载更多文章失败，请稍后重试。")
        } finally {
            loadingMore = false
        }
    }

    /** 关注 / 取消关注。成功时以回执为准，并重新拉首页让文章列表带上最新状态。 */
    suspend fun toggleFollow(requested: Boolean) {
        if (follow.pending) return
        follow = OfficialFollowReducer.start(follow)
        try {
            when (val outcome = followOf(call(OfficialRequests.follow(username, requested)))) {
                is OfficialOutcome.Failure -> follow = OfficialFollowReducer.finish(follow, requested, outcome)
                is OfficialOutcome.Success -> {
                    follow = OfficialFollowReducer.finish(follow, requested, outcome)
                    error = null
                    when (val refresh = profileOf(call(OfficialRequests.profile(username, pageSize = 1)))) {
                        is OfficialOutcome.Success -> applyFirst(refresh.value)
                        is OfficialOutcome.Failure -> Unit
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            follow = follow.copy(pending = false)
            error = tr("关注操作失败，请稍后重试。")
        }
    }

    /** 朗读：只构造请求并记录状态，音频播放不在本批范围内。 */
    suspend fun requestListen(url: String) {
        if (listen.phase == OfficialListenPhase.REQUESTING) return
        listen = OfficialListenReducer.start()
        try {
            listen = OfficialListenReducer.finish(listenOf(call(OfficialRequests.listenArticle(url))))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            listen = OfficialListenState(phase = OfficialListenPhase.FAILED, failure = OfficialFailure(OfficialOutcome.CODE_CALL_FAILED))
        }
    }

    private fun applyFirst(profile: OfficialProfile) {
        val merged = OfficialProfilePager.first(profile)
        page = merged
        if (!follow.pending) {
            follow = follow.copy(subscribed = profile.isSubscribed, failure = null)
        }
        // 底部固定展示的一页文章即可停止翻页；游标由 OfficialProfilePager 维护。
    }

    private fun profileOf(reply: JSONObject): OfficialOutcome<OfficialProfile> =
        when (val envelope = OfficialResponses.envelope(reply)) {
            is OfficialOutcome.Failure -> envelope
            is OfficialOutcome.Success -> OfficialResponses.profile(envelope.value)
        }

    private fun followOf(reply: JSONObject): OfficialOutcome<OfficialFollowResult> =
        when (val envelope = OfficialResponses.envelope(reply)) {
            is OfficialOutcome.Failure -> envelope
            is OfficialOutcome.Success -> OfficialResponses.follow(envelope.value)
        }

    private fun listenOf(reply: JSONObject): OfficialOutcome<OfficialListenArticle> =
        when (val envelope = OfficialResponses.envelope(reply)) {
            is OfficialOutcome.Failure -> envelope
            is OfficialOutcome.Success -> OfficialResponses.listenArticle(envelope.value)
        }
}
