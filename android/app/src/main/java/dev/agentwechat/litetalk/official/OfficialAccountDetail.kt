package dev.agentwechat.litetalk.official

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyErrorNotice
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 单个公众号 / 服务号的资料页。
 *
 * 结构对齐 iOS OfficialAccountProfileView：顶部资料卡（头像 / 名称 / 认证 / 地区 / 签名 / 关注按钮）、
 * 全部 / 贴图 / 文章 三个页签、按群发分组的文章列表 + 「加载更多文章」。
 *
 * @param account 当前登录账号（仅作状态键，不注入请求）
 * @param call 宿主注入的 Rust 数据入口；generation / account 由宿主自行补齐
 * @param username 公众号的 biz_username（gh_ 开头的账号 id）
 * @param title 打开时已知的显示标题（资料未加载前用作顶栏标题）
 * @param onBack 返回上一级
 * @param onOpenArticle 打开文章：传入 contentUrl 与标题；网页查看器由宿主提供
 */
@Composable
internal fun OfficialAccountDetail(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    username: String,
    title: String,
    onBack: () -> Unit,
    onOpenArticle: (String, String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val latestCall by rememberUpdatedState(call)
    val state = remember(account, username) {
        OfficialDetailState(
            call = { request -> latestCall(request) },
            username = username,
            fallbackTitle = title,
        )
    }
    var confirmingUnfollow by remember(username) { mutableStateOf(false) }
    val colors = PyTheme.colors
    val type = PyTheme.type

    LaunchedEffect(state) { state.load() }
    BackHandler(enabled = !confirmingUnfollow) { onBack() }

    Column(modifier = modifier.fillMaxSize()) {
        PyInlineTopBar(
            title = if (state.isServiceAccount) tr("服务号") else tr("公众号"),
            onBack = onBack,
            actions = {
                PyIconButton(
                    label = tr("刷新"),
                    onClick = {
                        if (!state.busy) scope.launch { state.load() }
                    },
                    icon = PyIcons.refresh,
                    enabled = !state.busy,
                )
            },
        )

        val page = state.page
        if (page == null) {
            if (state.error != null) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PyErrorNotice(
                        text = state.error.orEmpty(),
                        action = PyNoticeAction(text = tr("重试"), onClick = { scope.launch { state.load() } }, enabled = !state.busy),
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 32.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(strokeWidth = 2.dp)
                    Text(tr("正在加载公众号资料…"), style = type.footnote, color = colors.secondaryText)
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "header") { OfficialDetailHeader(state = state) }
                item(key = "tabs") {
                    val tabs = OfficialArticleTab.values().toList()
                    PySegmentedControl(
                        options = tabs.map { it.title() },
                        selectedIndex = tabs.indexOf(state.tab),
                        onSelect = { index -> tabs.getOrNull(index)?.let(state::selectTab) },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                state.error?.let { message ->
                    item(key = "error") {
                        PyErrorNotice(text = message, modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
                state.follow.notice?.let { notice ->
                    item(key = "follow-notice") {
                        PyNotice(
                            content = notice.title(),
                            tone = PyNoticeTone.Success,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
                state.follow.failure?.let { failure ->
                    item(key = "follow-failure") {
                        PyNotice(
                            content = officialFailureText(failure),
                            tone = PyNoticeTone.Error,
                            action = PyNoticeAction(
                                text = tr("知道了"),
                                onClick = { state.dismissFollowMessages() },
                            ),
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
                state.listen.noticeText()?.let { message ->
                    item(key = "listen") {
                        PyNotice(
                            content = message,
                            tone = if (state.listen.phase == OfficialListenPhase.FAILED) PyNoticeTone.Warning else PyNoticeTone.Info,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
                val groups = state.groups
                if (groups.isEmpty()) {
                    item(key = "empty") {
                        PyEmptyState(
                            icon = PyIcons.moments,
                            title = tr("暂无文章"),
                            description = tr("该公众号暂时没有可浏览的文章。"),
                        )
                    }
                } else {
                    items(groups, key = { it.key }) { group ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            articleDateText(group.articles.firstOrNull()?.createTime ?: 0L)?.let { date ->
                                Text(
                                    text = date,
                                    style = type.footnote,
                                    color = colors.secondaryText,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                                )
                            }
                            PyGroupedCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                                group.articles.forEachIndexed { index, article ->
                                    if (index > 0) PyRowDivider()
                                    OfficialProfileArticleRow(
                                        article = article,
                                        onClick = {
                                            OfficialLinks.openableUrl(article.contentUrl)?.let { url ->
                                                onOpenArticle(url, article.title)
                                            }
                                        },
                                        onListen = {
                                            scope.launch { state.requestListen(article.contentUrl) }
                                        },
                                        listenBusy = state.listen.phase == OfficialListenPhase.REQUESTING,
                                    )
                                }
                            }
                        }
                    }
                }
                if (state.canLoadMore) {
                    item(key = "load-more") {
                        PySecondaryButton(
                            text = tr("加载更多文章"),
                            onClick = { scope.launch { state.loadMore() } },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }
                if (state.loadingMore) {
                    item(key = "loading-more") {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(strokeWidth = 2.dp)
                            Text(tr("正在加载更多文章…"), style = type.footnote, color = colors.secondaryText)
                        }
                    }
                }
            }
        }
    }

    if (confirmingUnfollow) {
        PyDialog(
            onDismiss = { confirmingUnfollow = false },
            title = tr("取消关注"),
            size = PyDialogSize.Sm,
            actions = {
                TextButton(onClick = { confirmingUnfollow = false }) { Text(tr("取消")) }
                TextButton(
                    onClick = {
                        confirmingUnfollow = false
                        scope.launch { state.toggleFollow(false) }
                    },
                ) { Text(tr("不再关注")) }
            },
        ) {
            Text(tr("确定不再关注「{0}」吗？", state.title), style = type.body)
        }
    }
}

/** 资料卡：头像 / 名称 / 认证 / 统计 / 地区 / 签名 / 关注按钮。 */
@Composable
private fun OfficialDetailHeader(state: OfficialDetailState) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val profile = state.page?.profile ?: return
    val scope = rememberCoroutineScope()
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            OfficialAccountAvatar(
                id = profile.username,
                url = profile.brandIconUrl,
                size = 64.dp,
                label = state.title,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(text = state.title, style = type.headline, color = colors.primaryText)
                state.verifyInfo?.let {
                    Text(text = it, style = type.caption, color = colors.secondaryText, maxLines = 2)
                }
                state.region?.let {
                    Text(text = it, style = type.caption, color = colors.tertiaryText, maxLines = 1)
                }
            }
            if (state.follow.subscribed) {
                PySecondaryButton(
                    text = followButtonText(state.follow),
                    onClick = { if (!state.follow.pending) scope.launch { state.toggleFollow(false) } },
                    enabled = !state.follow.pending,
                )
            } else {
                PyPrimaryButton(
                    text = followButtonText(state.follow),
                    onClick = { scope.launch { state.toggleFollow(true) } },
                    enabled = !state.follow.pending,
                )
            }
        }
        state.signature?.let {
            Text(text = it, style = type.footnote, color = colors.secondaryText)
        }
        val stats = buildList {
            if (profile.originalArticleCount > 0) add(tr("原创 {0} 篇", profile.originalArticleCount))
            if (profile.friendSubscribeCount > 0) add(tr("{0} 位朋友关注", profile.friendSubscribeCount))
        }
        if (stats.isNotEmpty()) {
            Text(text = stats.joinToString("　"), style = type.caption, color = colors.tertiaryText)
        }
    }
}
