package dev.agentwechat.litetalk.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.accentContentColor
import dev.agentwechat.litetalk.i18n.tr

/**
 * 统一的媒体下载按钮（图片 / 语音 / 文件共用一套状态）。
 *
 * 纯展示：状态完全由 [MediaDownloadState] 决定，点击 / 取消由调用方接线。
 * 视觉沿用 pyui 令牌（accent 底、12dp 圆角、≥44dp 触摸高、深色模式自动适配），
 * 不引入新的设计原语。
 */
@Composable
internal fun MediaDownloadButton(
    state: MediaDownloadState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onCancel: (() -> Unit)? = null,
    cancelLabel: String = tr("取消"),
    enabled: Boolean = true,
    label: String? = null,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val content = colors.accentContentColor()
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onClick,
                modifier = Modifier.heightIn(min = PyDim.minTouch),
                enabled = enabled && state.canStart,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = content,
                    disabledContainerColor = colors.accent.copy(alpha = 0.35f),
                    disabledContentColor = content.copy(alpha = 0.70f),
                ),
            ) {
                if (state.busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = content,
                        strokeWidth = 2.dp,
                    )
                } else if (state.phase == MediaDownloadPhase.FAILED) {
                    Icon(PyIcons.refresh, contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
                } else if (state.phase == MediaDownloadPhase.UNAVAILABLE) {
                    Icon(PyIcons.warning, contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
                } else {
                    Icon(PyIcons.download, contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
                }
                Text(
                    text = label ?: state.label,
                    style = type.headline,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            if (onCancel != null && state.canCancel) {
                TextButton(onClick = onCancel, enabled = enabled) {
                    Text(cancelLabel, style = type.body, color = colors.accent)
                }
            }
        }
        if (state.phase == MediaDownloadPhase.DOWNLOADING) {
            val progress = state.progress
            if (progress == null) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = tr("下载进度（未知）")
                    },
                    color = colors.accent,
                    trackColor = colors.separator,
                )
            } else {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = tr("下载进度 {0}%", (progress * 100).toInt())
                    },
                    color = colors.accent,
                    trackColor = colors.separator,
                )
            }
        }
        state.error?.let {
            Text(it, style = type.footnote, color = colors.destructive)
        }
        state.unavailableReason?.let {
            Text(it, style = type.footnote, color = colors.secondaryText)
        }
    }
}