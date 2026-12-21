package dev.agentwechat.litetalk.topstory

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyErrorNotice
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIconButtonSize
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 看一看评论面板（对应 iOS TopStoryCommentSheet）。
 *
 * 打开后先显示 item.comments + 朋友引用伪评论，再拉 comment_list 合并；
 * 发表评论走 comment，点赞/取消赞/删除走 set_comment。
 * 评论数变化通过 [onCommentCountChanged] 回传主列表做局部 +N / -N。
 */
@Composable
internal fun TopStoryCommentSheet(
    item: TopStoryItem,
    call: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
    onCommentCountChanged: (Int) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val scope = rememberCoroutineScope()
    val docId = item.docKey
    var comments by remember(item.id) { mutableStateOf(TopStoryCommentLogic.seed(item)) }
    var loading by remember(item.id) { mutableStateOf(false) }
    var draft by remember(item.id) { mutableStateOf("") }
    var replyTarget by remember(item.id) { mutableStateOf<TopStoryComment?>(null) }
    var posting by remember(item.id) { mutableStateOf(false) }
    var errorNotice by remember(item.id) { mutableStateOf<String?>(null) }

    suspend fun fetchComments() {
        if (loading) return
        loading = true
        errorNotice = null
        val outcome = topStoryCall(call, TopStoryRequests.commentList(docId, item.url)) {
            TopStoryResponses.topStoryReply(it)
        }
        when (outcome) {
            is TopStoryOutcome.Success -> comments = TopStoryCommentLogic.merge(comments, outcome.value.comments)
            is TopStoryOutcome.Failure -> errorNotice = outcome.failure.display
        }
        loading = false
    }

    LaunchedEffect(item.id) { fetchComments() }

    fun submitComment() {
        val text = draft.trim()
        if (text.isEmpty() || posting) return
        val target = replyTarget
        posting = true
        errorNotice = null
        scope.launch {
            val request = TopStoryRequests.comment(
                docId = docId,
                docUrl = item.url,
                title = item.title,
                content = text,
                replyId = target?.commentId?.takeIf { it.isNotBlank() },
            )
            val outcome = topStoryCall(call, request) { TopStoryResponses.topStoryReply(it) }
            when (outcome) {
                is TopStoryOutcome.Success -> {
                    val now = System.currentTimeMillis() / 1000L
                    val newId = TopStoryCommentLogic.newCommentId(outcome.value.message, now)
                    comments = listOf(
                        TopStoryCommentLogic.localComment(newId, text, target?.nickname, now),
                    ) + comments
                    draft = ""
                    replyTarget = null
                    onCommentCountChanged(1)
                }
                is TopStoryOutcome.Failure -> errorNotice = outcome.failure.display
            }
            posting = false
        }
    }

    fun toggleCommentLike(comment: TopStoryComment) {
        val willLike = !comment.isLiked
        comments = TopStoryCommentLogic.toggleLike(comments, comment.id)
        scope.launch {
            val opType = if (willLike) {
                TopStoryRequests.COMMENT_OP_LIKE
            } else {
                TopStoryRequests.COMMENT_OP_UNLIKE
            }
            val outcome = topStoryCall(
                call,
                TopStoryRequests.setComment(docId, comment.commentId, opType),
            ) { TopStoryResponses.topStoryReply(it) }
            if (outcome is TopStoryOutcome.Failure) {
                comments = TopStoryCommentLogic.toggleLike(comments, comment.id)
                errorNotice = outcome.failure.display
            }
        }
    }

    fun deleteComment(comment: TopStoryComment) {
        comments = TopStoryCommentLogic.remove(comments, comment.id)
        onCommentCountChanged(-1)
        scope.launch {
            val outcome = topStoryCall(
                call,
                TopStoryRequests.setComment(docId, comment.commentId, TopStoryRequests.COMMENT_OP_DELETE),
            ) { TopStoryResponses.topStoryReply(it) }
            if (outcome is TopStoryOutcome.Failure) errorNotice = outcome.failure.display
        }
    }

    PyDialog(
        onDismiss = { if (!posting) onDismiss() },
        title = tr("评论"),
        closeDisabled = posting,
        size = PyDialogSize.Lg,
        body = {
            if (item.title.isNotBlank()) {
                Text(
                    text = item.title,
                    style = type.headline,
                    color = colors.primaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (item.source.isNotBlank()) {
                Text(
                    text = item.source,
                    style = type.caption,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Spacer(Modifier.height(8.dp))
            errorNotice?.let { message ->
                PyErrorNotice(
                    text = message,
                    modifier = Modifier.padding(vertical = 6.dp),
                    action = PyNoticeAction(text = tr("重试"), onClick = { scope.launch { fetchComments() } }),
                )
                Spacer(Modifier.height(8.dp))
            }
            when {
                loading && comments.isEmpty() -> {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        PySpinner(label = tr("正在加载评论…"))
                    }
                }
                comments.isEmpty() -> {
                    PyEmptyState(
                        icon = PyIcons.reply,
                        title = tr("暂无评论"),
                        description = tr("抢先发表对这篇文章或朋友在看的看法。"),
                    )
                }
                else -> {
                    comments.forEachIndexed { index, comment ->
                        TopStoryCommentRow(
                            comment = comment,
                            onReply = { replyTarget = comment },
                            onLike = { toggleCommentLike(comment) },
                            onDelete = { deleteComment(comment) },
                        )
                        if (index != comments.lastIndex) PyRowDivider()
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            replyTarget?.let { target ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.groupedBackground)
                        .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = TopStoryText.replyToLabel(target.nickname),
                        style = type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.weight(1f),
                    )
                    PyIconButton(
                        label = tr("取消回复"),
                        onClick = { replyTarget = null },
                        icon = PyIcons.close,
                        size = PyIconButtonSize.Xs,
                    )
                }
                Spacer(Modifier.height(6.dp))
            }
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = {
                    Text(
                        text = if (replyTarget != null) tr("写下回复…") else tr("写下我的评论…"),
                        style = type.body,
                        color = colors.tertiaryText,
                    )
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = !posting,
                maxLines = 4,
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                PyPrimaryButton(
                    text = tr("发送"),
                    onClick = { submitComment() },
                    enabled = !posting && draft.isNotBlank(),
                )
            }
        },
    )
}

@Composable
private fun TopStoryCommentRow(
    comment: TopStoryComment,
    onReply: () -> Unit,
    onLike: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        TopStoryAvatar(
            id = comment.id,
            url = comment.avatarUrl,
            size = 24.dp,
            label = comment.nickname.ifBlank { tr("朋友") },
        )
        Column(modifier = Modifier.weight(1f).padding(start = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = comment.nickname.ifBlank { tr("朋友") },
                    style = type.footnote,
                    color = colors.secondaryText,
                )
                comment.replyTo?.takeIf { it.isNotBlank() }?.let { replyTo ->
                    Text(
                        text = " · " + TopStoryText.replyToLabel(replyTo),
                        style = type.caption2,
                        color = colors.tertiaryText,
                    )
                }
            }
            Text(
                text = comment.content,
                style = type.body,
                color = colors.primaryText,
                modifier = Modifier.padding(top = 2.dp),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = if (comment.likeCount > 0) comment.likeCount.toString() else tr("赞"),
                    style = type.caption,
                    color = if (comment.isLiked) colors.tintOrange else colors.secondaryText,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onLike)
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                )
                Text(
                    text = tr("回复"),
                    style = type.caption,
                    color = colors.secondaryText,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onReply)
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                )
                if (comment.isMine) {
                    Text(
                        text = tr("删除"),
                        style = type.caption,
                        color = colors.destructive,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(onClick = onDelete)
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}
