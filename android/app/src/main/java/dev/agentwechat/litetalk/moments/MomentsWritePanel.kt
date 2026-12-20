package dev.agentwechat.litetalk.moments

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyTheme
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * 朋友圈详情里的互动区：点赞 / 取消赞、评论与回复、删除自己的动态。
 *
 * 每个入口都由 [canWrite] 与 MomentsWrites 的本地 problem 判定共同把守；
 * 服务端仍会按 fresh detail 复核，version 来自刚读取的详情。
 * 未确认的写入不会解锁编辑，只给出提示并要求重新读取详情。
 */
@Composable
internal fun MomentsWritePanel(
    account: String,
    post: MomentPost,
    canWrite: Boolean,
    writing: Boolean,
    locked: Boolean,
    message: String?,
    replyTo: MomentComment?,
    onReplyTo: (MomentComment?) -> Unit,
    onSubmit: (operation: String, request: JSONObject, onAccepted: () -> Unit) -> Unit,
    onReload: () -> Unit,
    onDeletePost: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var draft by remember(post.id) { mutableStateOf("") }
    val liked = post.liked == true
    val likeProblem = if (liked) MomentsWrites.unlikeProblem(post) else MomentsWrites.likeProblem(post)
    val commentProblem = MomentsWrites.commentProblem(post, draft, replyTo)
    val deleteProblem = MomentsWrites.deletePostProblem(post, account)
    MomentCard(modifier) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(tr("互动"), style = type.subheadline, color = colors.primaryText)
            if (locked) {
                Text(
                    tr("上一次写入结果未确认，已锁定编辑；请重新读取详情后再操作。"),
                    style = type.footnote,
                    color = colors.destructive,
                )
                MomentActionRow(title = tr("重新读取详情"), onClick = onReload, icon = PyIcons.refresh)
            } else if (!canWrite && !writing) {
                Text(tr("详情读取成功后才能点赞、评论或删除。"), style = type.footnote, color = colors.secondaryText)
            }
            message?.let {
                Text(it, style = type.footnote, color = if (locked) colors.destructive else colors.secondaryText)
            }
            if (writing) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(tr("正在提交…"), style = type.footnote, color = colors.secondaryText)
                }
            }
            MomentActionRow(
                title = if (liked) tr("取消赞") else tr("点赞"),
                onClick = {
                    val operation = MomentsWrites.newOperation()
                    val request = if (liked) {
                        MomentsWrites.unlike(account, operation, post)
                    } else {
                        MomentsWrites.like(account, operation, post)
                    }
                    onSubmit(operation, request) {}
                },
                enabled = canWrite && likeProblem == null,
                chevron = false,
            )
            likeProblem?.let { Text(it, style = type.caption, color = colors.secondaryText) }
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text(if (replyTo == null) tr("评论") else tr("回复 {0}", replyTo.author)) },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                maxLines = 5,
                enabled = canWrite,
            )
            replyTo?.let { target ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        tr("回复 {0}：{1}", target.author, target.content.take(24)),
                        style = type.caption,
                        color = colors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        tr("取消回复"),
                        style = type.caption,
                        color = colors.accent,
                        modifier = Modifier.clickable { onReplyTo(null) },
                    )
                }
            }
            MomentActionRow(
                title = tr("发送评论"),
                onClick = {
                    val operation = MomentsWrites.newOperation()
                    onSubmit(operation, MomentsWrites.comment(account, operation, post, draft, replyTo)) {
                        draft = ""
                        onReplyTo(null)
                    }
                },
                enabled = canWrite && commentProblem == null,
                chevron = false,
            )
            commentProblem?.let { Text(it, style = type.caption, color = colors.secondaryText) }
            MomentActionRow(
                title = tr("删除这条动态"),
                onClick = onDeletePost,
                enabled = canWrite && deleteProblem == null,
                chevron = false,
            )
            deleteProblem?.let { Text(it, style = type.caption, color = colors.secondaryText) }
        }
    }
}
