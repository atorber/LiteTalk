package dev.agentwechat.litetalk.piliplus

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * 评论区（只读），对应 iOS 视频详情里的评论列表：
 * 根评论分页加载 + 楼中楼懒加载。
 * 不做点赞 / 回复 / 发表评论等写操作。
 */

/** 首屏与每次展开加载的评论页数上限。 */
private const val COMMENT_PAGE_SIZE_HINT = 20

/**
 * 评论区。
 *
 * - [client]：共享客户端；
 * - [oid]：稿件 av 号；
 * - [modifier]：外层修饰。
 */
@Composable
internal fun PiliCommentsSection(
    client: PiliPlusClient,
    oid: Long,
    modifier: Modifier = Modifier,
) {
    var replies by remember(oid) { mutableStateOf<List<PiliReplyItem>>(emptyList()) }
    var page by remember(oid) { mutableIntStateOf(1) }
    var loading by remember(oid) { mutableStateOf(false) }
    var loadingMore by remember(oid) { mutableStateOf(false) }
    var error by remember(oid) { mutableStateOf<String?>(null) }

    LaunchedEffect(oid, page) {
        if (oid <= 0L) return@LaunchedEffect
        if (page == 1) loading = true else loadingMore = true
        error = null
        runCatching { client.fetchRepliesOrdered(oid = oid, page = page) }
            .onSuccess { list ->
                replies = if (page == 1) list else replies + list
            }
            .onFailure { if (page == 1) error = piliErrorMessage(it) }
        loading = false
        loadingMore = false
    }

    Column(modifier.fillMaxWidth()) {
        PySectionHeader(tr("评论 {0}", replies.size))
        when {
            loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                PySpinner()
                Spacer(Modifier.width(8.dp))
                PiliHint(tr("正在加载评论…"))
            }
            error != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                PiliHint(error ?: "", Modifier.weight(1f))
                TextButton(onClick = { page = 1 }) { Text(tr("重试")) }
            }
            replies.isEmpty() -> PiliHint(tr("暂无评论"))
            else -> {
                replies.forEach { reply ->
                    PiliCommentRow(
                        reply = reply,
                        client = client,
                        oid = oid,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (replies.size >= page * COMMENT_PAGE_SIZE_HINT) {
                    TextButton(onClick = { if (!loadingMore) page++ }) {
                        Text(if (loadingMore) tr("正在加载…") else tr("加载更多评论"))
                    }
                }
            }
        }
    }
}

/** 单条根评论；楼中楼按需加载。 */
@Composable
private fun PiliCommentRow(
    reply: PiliReplyItem,
    client: PiliPlusClient,
    oid: Long,
    modifier: Modifier = Modifier,
) {
    var subReplies by remember(reply.rpid) { mutableStateOf(reply.subReplies) }
    var subOpen by remember(reply.rpid) { mutableStateOf(false) }
    var subLoading by remember(reply.rpid) { mutableStateOf(false) }
    var subError by remember(reply.rpid) { mutableStateOf<String?>(null) }

    LaunchedEffect(subOpen, reply.rpid) {
        if (!subOpen || reply.rpid <= 0L) return@LaunchedEffect
        if (subReplies.isNotEmpty()) return@LaunchedEffect
        subLoading = true
        subError = null
        runCatching { client.fetchSubReplies(oid = oid, root = reply.rpid) }
            .onSuccess { subReplies = it }
            .onFailure { subError = piliErrorMessage(it) }
        subLoading = false
    }

    Column(modifier.padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            PyAvatar(id = reply.mid.toString(), label = piliDisplayName(reply.uname), size = 32.dp)
            Spacer(Modifier.width(PyDim.rowSpacing))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = piliDisplayName(reply.uname),
                        style = PyTheme.type.footnote,
                        color = PyTheme.colors.secondaryText,
                    )
                    if (reply.memberLevel > 0) {
                        Spacer(Modifier.width(6.dp))
                        Text(tr("LV{0}", reply.memberLevel), style = PyTheme.type.caption2, color = PyTheme.colors.accent)
                    }
                    if (reply.location.isNotBlank()) {
                        Spacer(Modifier.width(6.dp))
                        Text(reply.location, style = PyTheme.type.caption2, color = PyTheme.colors.tertiaryText)
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(reply.message, style = PyTheme.type.subheadline, color = PyTheme.colors.primaryText)
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = piliRelativeDateText(reply.ctime) + tr(" · ") + tr("{0}点赞", piliCountText(reply.likeCount)),
                        style = PyTheme.type.caption2,
                        color = PyTheme.colors.tertiaryText,
                    )
                    if (reply.subReplyCount > 0 && !subOpen) {
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { subOpen = true }) {
                            Text(tr("展开 {0} 条回复", reply.subReplyCount))
                        }
                    }
                }
                if (subLoading) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PySpinner()
                        Spacer(Modifier.width(8.dp))
                        PiliHint(tr("正在加载回复…"))
                    }
                }
                if (subError != null) PiliHint(subError ?: "")
                subReplies.forEach { sub -> PiliSubCommentRow(sub, Modifier.fillMaxWidth()) }
            }
        }
    }
}

/** 楼中楼单条评论（缩进显示，不再继续展开）。 */
@Composable
private fun PiliSubCommentRow(reply: PiliReplyItem, modifier: Modifier = Modifier) {
    Column(modifier.padding(start = 8.dp, top = 4.dp)) {
        Text(
            text = piliDisplayName(reply.uname),
            style = PyTheme.type.caption,
            color = PyTheme.colors.secondaryText,
        )
        Text(reply.message, style = PyTheme.type.footnote, color = PyTheme.colors.primaryText)
    }
}
